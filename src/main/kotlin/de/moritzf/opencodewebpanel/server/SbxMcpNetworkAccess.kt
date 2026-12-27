package de.moritzf.opencodewebpanel.server

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.google.gson.Strictness

/**
 * Confined to the sandbox lifecycle worker. A local policy outlives both `sbx exec` and `sbx stop`.
 * Only an explicit creation receipt can establish ownership; even an identical rule can be someone
 * else's. Keep the receipt before checking the exit code: a timeout can follow a successful write.
 */
internal class SbxMcpNetworkAccess(
    private val runner: SbxCommandRunner,
    private val currentRecord: () -> SbxSandboxRecord?,
    private val warn: (String) -> Unit,
) {
    private data class Rule(
        val sbx: String,
        val name: String,
        val sandboxId: String,
        val target: String,
        val id: String,
        val original: JsonObject? = null,
    )

    private var created: Rule? = null
    var pendingCleanup: String? = null
        private set

    fun allow(
        sbx: String,
        name: String,
        sandboxId: String,
        port: Int,
        grant: (List<String>) -> SbxCommandResult,
    ) {
        check(created == null)
        require(SbxCli.isValidSandboxName(name) && port in 1..65535)
        val target = "localhost:$port"
        val result = grant(SbxCli.buildPolicyAllowCommand(sbx, name, target))
        val receipt = result.stdout.trim()
        val scope = "policy local (scope: sandbox:$name): $target [tcp]"
        val id = receipt.removePrefix("Added rule ").removeSuffix(" to $scope")
        val rule =
            when {
                id.matches(RULE_ID) && receipt == "Added rule $id to $scope" ->
                    Rule(sbx, name, sandboxId, target, id)
                receipt.startsWith("Already covered in $scope (by rule ") &&
                    receipt.lines().size == 1 -> null
                result.exitCode <= 0 -> {
                    warn(review(name, target))
                    if (result.exitCode == 0) unverified()
                    null
                }
                else -> null
            }
        created = rule
        if (result.exitCode != 0)
            throw SbxCommandFailure("Allow IntelliJ MCP connection", result.exitCode, result.output)
        if (rule != null) {
            val row = readRule(rule) ?: ownershipLost()
            created = rule.copy(original = row)
        }
        verifyIdentity(sbx, name, sandboxId)
    }

    /**
     * A command failure says nothing about whether Docker applied the change. Keep the receipt
     * through a transient failure and recheck it on the next Stop or before reusing the VM.
     * Contradictory ownership evidence permanently ends our right to remove the rule.
     */
    fun release() {
        val rule = created ?: return
        try {
            checkRecord(rule.name, rule.sandboxId)
            // A removed VM might no longer have a readable policy at all.
            if (pendingCleanup != null) verifyIdentity(rule.sbx, rule.name, rule.sandboxId)
            val row = readRule(rule)
            if (row != null) {
                // A failed grant may only have given us the receipt. Pin the first verified row.
                val verified = if (rule.original == null) rule.copy(original = row) else rule
                created = verified
                // Policy commands accept a local name, not a VM UUID. Recheck after the policy
                // read.
                verifyIdentity(rule.sbx, rule.name, rule.sandboxId)
                run(SbxCli.buildPolicyRemoveCommand(rule.sbx, rule.name, rule.id))
                if (readRule(verified) != null) unverified()
            }
            created = null
            pendingCleanup = null
        } catch (e: Exception) {
            // Never replace a launch error with command output from best-effort cleanup.
            if (e is InterruptedException) Thread.currentThread().interrupt()
            if (created != null && pendingCleanup == null) {
                val message = review(rule.name, rule.target)
                pendingCleanup = message
                warn(message)
            }
        }
    }

    private fun run(command: List<String>) = runner.run(command, emptyMap(), 15_000L)

    private fun checkRecord(name: String, sandboxId: String): SbxSandboxRecord =
        currentRecord()?.takeIf { it.sandboxId == sandboxId && it.name == name } ?: ownershipLost()

    private fun verifyIdentity(sbx: String, name: String, sandboxId: String) {
        val inventory = run(SbxCli.buildLsCommand(sbx))
        if (inventory.exitCode != 0) unverified()
        val entries =
            SbxCli.parseLsJsonOrNull(inventory.stdout, requireUniqueIdentities = true)
                ?: run {
                    // A truncated response carries no identity evidence. A readable list with
                    // ambiguous names or IDs, on the other hand, ends our removal authority.
                    if (SbxCli.parseLsJsonOrNull(inventory.stdout) == null) unverified()
                    ownershipLost()
                }
        val record = checkRecord(name, sandboxId)
        val entry =
            entries.singleOrNull { it.id == sandboxId && it.name == name } ?: ownershipLost()
        // A partial inventory can omit the agent or mounts. Keep the receipt until Docker
        // confirms the destination, but never transfer it to a different VM.
        if (!record.canAddress(entry)) unverified()
    }

    private fun readRule(rule: Rule): JsonObject? {
        val result = run(SbxCli.buildPolicyLsCommand(rule.sbx, rule.name))
        if (result.exitCode != 0) unverified()
        val rules =
            runCatching { JSON.fromJson(result.stdout, JsonObject::class.java) }
                .getOrNull()
                ?.get("rules")
                ?.takeIf { it.isJsonArray }
                ?.asJsonArray
                // Retry unreadable output only with an already verified policy snapshot. Never
                // infer initial ownership from a later inspection of an ambiguous grant.
                ?: if (rule.original != null) unverified() else ownershipLost()
        val matches = rules.filter {
            val id =
                it.takeIf { it.isJsonObject }?.asJsonObject?.stringMember("id") ?: ownershipLost()
            id == rule.id
        }
        if (matches.isEmpty()) return null
        val row = matches.singleOrNull()?.asJsonObject ?: ownershipLost()
        if (rule.original != null && row != rule.original) ownershipLost()
        fun single(key: String) =
            row.get(key)?.takeIf { it.isJsonArray }?.asJsonArray?.singleOrNull()
        if (
            row.stringMember("scope") != "sandbox:${rule.name}" ||
                row.stringMember("applies_to") != "sandbox:${rule.name}" ||
                row.stringMember("sandbox_id") != rule.name ||
                row.stringMember("origin") != "scoped" ||
                row.stringMember("layer") != "local" ||
                row.stringMember("status") != "active" ||
                row.booleanMember("editable") != true ||
                row.objectMember("provenance")?.stringMember("created_via") != "added" ||
                row.stringMember("resource_type") != "network" ||
                row.stringMember("decision") != "allow" ||
                single("resources") != JsonPrimitive(rule.target) ||
                single("actions") != JsonPrimitive("net:connect:tcp")
        )
            ownershipLost()
        return row
    }

    private fun ownershipLost(): Nothing {
        val rule = created
        created = null
        if (rule != null && pendingCleanup == null) warn(review(rule.name, rule.target))
        pendingCleanup = null
        unverified()
    }

    private fun unverified(): Nothing =
        throw SbxCommandFailure(
            "Verify IntelliJ MCP access",
            -1,
            "Docker Sandboxes did not confirm the sandbox and its network rule. Check the sandbox policy before retrying.",
            fromSbx = false,
        )

    private fun review(name: String, target: String) =
        "The sandbox $name may still have access to $target. Review its network rules with sbx policy ls $name --wide."

    private companion object {
        val RULE_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val JSON = GsonBuilder().setStrictness(Strictness.STRICT).create()
    }
}
