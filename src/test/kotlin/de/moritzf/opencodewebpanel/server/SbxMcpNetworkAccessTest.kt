package de.moritzf.opencodewebpanel.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SbxMcpNetworkAccessTest {
    private val id = "045a44d7-aafd-42b9-bc4e-e1439bb0426e"
    private val target = "localhost:62001"
    private val name = "agent-test"
    private val receipt = "Added rule $id to policy local (scope: sandbox:$name): $target [tcp]"
    private val row = mcpPolicyRow(name, id, target)
    private val inventory =
        """{"name":"$name","id":"vm-id","agent":"opencode","workspaces":["/workspace"]}"""
    private var current = "vm-id"
    private var listed = SbxCommandResult(0, "[$inventory]")
    private var rules = SbxCommandResult(0, """{"rules":[$row]}""")
    private val removals = mutableListOf<List<String>>()
    private val warnings = mutableListOf<String>()
    private var afterList = {}
    private var removeExit = 0
    private var removeApplied = true
    private var lookupError: Exception? = null
    private val access =
        SbxMcpNetworkAccess(
            SbxCommandRunner { command, _, _, _ ->
                when (command.drop(1).take(2)) {
                    listOf("ls", "--json") -> listed.also { afterList() }
                    listOf("policy", "ls") -> {
                        assertEquals(listOf("sbx", "policy", "ls", name, "--json"), command)
                        lookupError?.let { throw it }
                        rules
                    }
                    listOf("policy", "rm") -> {
                        removals += command
                        if (removeApplied && removeExit <= 0)
                            rules = SbxCommandResult(0, """{"rules":[]}""")
                        SbxCommandResult(removeExit, "private diagnostic")
                    }
                    else -> error("Unexpected command $command")
                }
            },
            { SbxSandboxRecord(current, name, SbxCli.AGENT, "/workspace") },
            { warnings += it },
        )

    private fun grant(stdout: String = receipt, exit: Int = 0) {
        access.allow("sbx", name, "vm-id", 62001) { command ->
            assertEquals(
                listOf("sbx", "policy", "allow", "network", "--sandbox", name, target),
                command,
            )
            SbxCommandResult(exit, receipt, stdout)
        }
    }

    @Test
    fun aSingleMatchingCreationReceiptAndUnchangedPolicyPermitExactlyOneRemoval() {
        grant("$receipt\r\n")
        val other = row.replace(id, "not-ours")
        rules = SbxCommandResult(0, """{"rules":[$other,$row]}""")
        access.release()
        access.release()
        assertEquals(
            listOf("sbx", "policy", "rm", "network", "--sandbox", name, "--id", id, "--force"),
            removals.single(),
        )
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun removalNeverUsesStderrAmbiguousOrUnrelatedReceipts() {
        for (invalid in
            listOf(
                "",
                "$receipt\n$receipt",
                "note: $receipt",
                receipt.replace(id, "--force"),
                receipt.replace("local (", "remote ("),
                receipt.replace("sandbox:$name", "global"),
                receipt.replace(name, "another"),
                receipt.replace(target, "localhost:61444"),
                receipt.replace("[tcp]", "[udp]"),
            )) {
            assertThrows(SbxCommandFailure::class.java) { grant(invalid) }
            access.release()
            assertTrue(removals.isEmpty())
            assertTrue(warnings.single().contains(target))
            warnings.clear()
        }
        assertThrows(SbxCommandFailure::class.java) { grant("", -1) }
        access.release()
        assertTrue(removals.isEmpty())
        assertTrue(warnings.single().contains(name))
    }

    @Test
    fun policyMustAgreeWithTheReceiptBeforeRunningOrRemoving() {
        for (invalid in
            listOf(
                row.replace("network", "http"),
                row.replace("allow", "deny"),
                row.replace(target, "localhost:62002"),
                row.replace(target, "$target\",\"other"),
                row.replace("net:connect:tcp", "net:connect:udp"),
                row.replace("net:connect:tcp", "net:connect:tcp\",\"net:connect:udp"),
                row.replace("\"sandbox_id\":\"$name\"", "\"sandbox_id\":\"other\""),
                row.replaceFirst("sandbox:$name", "global"),
                row.replace("\"applies_to\":\"sandbox:$name\"", "\"applies_to\":\"all\""),
                row.replace("added", "approval"),
                row.replace("scoped", "global"),
                row.replace("local", "remote"),
                row.replace("active", "inactive"),
                row.replace("true", "false"),
                row.replace("true", "\"true\""),
                "$row,$row",
                "$row,{}",
                "$row,null",
                "$row,",
                "malformed",
            )) {
            rules = SbxCommandResult(0, """{"rules":[$invalid]}""")
            assertThrows(invalid, SbxCommandFailure::class.java) { grant() }
            access.release()
            assertTrue(invalid, removals.isEmpty())
            assertEquals(invalid, 1, warnings.size)
            warnings.clear()
        }
    }

    @Test
    fun editedPolicyAndAmbiguousInventoryLeaveRulesAlone() {
        val originalRules = rules
        val originalList = listed
        val edits: List<() -> Unit> =
            listOf(
                {
                    rules =
                        rules.copy(
                            stdout = """{"rules":[${row.replace("584c11cd", "12345678")}]}""",
                        )
                },
                { rules = rules.copy(stdout = """{"rules":[$row,$row]}""") },
                { listed = listed.copy(stdout = "[$inventory,{}]") },
                { listed = listed.copy(stdout = "[$inventory,$inventory]") },
                { listed = listed.copy(stdout = "[${inventory.replace(name, "renamed")}]") },
                { listed = listed.copy(stdout = "[${inventory.replace("vm-id", "replacement")}]") },
                { current = "other" },
                { afterList = { current = "other" } },
            )
        for (edit in edits) {
            grant()
            edit()
            access.release()
            assertTrue(removals.isEmpty())
            assertEquals(1, warnings.size)
            warnings.clear()
            current = "vm-id"
            rules = originalRules
            listed = originalList
            afterList = {}
        }
    }

    @Test
    fun externalRemovalAndReplacementAtTheSameAddressNeedNoCleanup() {
        grant()
        rules = rules.copy(stdout = """{"rules":[${row.replace(id, "external")}]}""")
        access.release()
        assertTrue(removals.isEmpty())
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun removalFailureNamesTheSandboxAndPortWithoutCommandOutput() {
        grant()
        removeExit = 1
        access.release()
        assertEquals(1, removals.size)
        val message = warnings.single()
        assertTrue(name in message && target in message && "private" !in message)
    }

    @Test
    fun temporaryPolicyFailureKeepsTheReceiptUntilTheNextVerifiedCleanup() {
        grant()
        rules = rules.copy(exitCode = -1)
        access.release()
        access.release()
        assertTrue(removals.isEmpty())
        assertTrue(warnings.single().contains(target))
        assertEquals(warnings.single(), access.pendingCleanup)
        rules = rules.copy(exitCode = 0)
        access.release()
        access.release()
        assertNull(access.pendingCleanup)
        assertEquals(1, removals.size)
        assertEquals(1, warnings.size)
    }

    @Test
    fun incompleteCommandOutputCannotDiscardAVerifiedReceipt() {
        grant()
        val validRules = rules
        val validInventory = listed
        rules = SbxCommandResult(0, """{"rules":[""")
        access.release()
        assertEquals(warnings.single(), access.pendingCleanup)
        rules = validRules
        listed = SbxCommandResult(0, "[$inventory")
        access.release()
        assertEquals(warnings.single(), access.pendingCleanup)
        assertTrue(removals.isEmpty())
        listed = validInventory
        access.release()
        assertNull(access.pendingCleanup)
        assertEquals(1, removals.size)
        assertEquals(1, warnings.size)
    }

    @Test
    fun incompleteMountEvidenceKeepsTheReceiptUntilTheDestinationIsVerified() {
        grant()
        val original = listed
        for (invalid in
            listOf(
                """{"name":"$name","id":"vm-id"}""",
                inventory.replace("opencode", "other"),
                inventory.replace("/workspace", "/elsewhere"),
                inventory.replace("/workspace", "/workspace:ro"),
            )) {
            listed = SbxCommandResult(0, "[$invalid]")
            access.release()
            assertEquals(warnings.single(), access.pendingCleanup)
            assertTrue(removals.isEmpty())
        }
        listed = original
        access.release()
        assertNull(access.pendingCleanup)
        assertEquals(1, removals.size)
    }

    @Test
    fun incompleteCleanupEvidenceNeverOverridesALaterOwnershipChange() {
        grant()
        val validRules = rules
        rules = SbxCommandResult(0, "")
        access.release()
        assertEquals(warnings.single(), access.pendingCleanup)
        rules = validRules
        listed = SbxCommandResult(0, "[${inventory.replace("vm-id", "replacement")}]")
        access.release()
        assertNull(access.pendingCleanup)
        listed = SbxCommandResult(0, "[$inventory]")
        access.release()
        assertTrue(removals.isEmpty())
    }

    @Test
    fun aFailedInventoryLookupDoesNotTransferTheRuleToAReplacementVm() {
        grant()
        listed = listed.copy(exitCode = 1)
        access.release()
        assertTrue(removals.isEmpty())
        listed = SbxCommandResult(0, "[${inventory.replace("vm-id", "replacement")}]")
        access.release()
        assertTrue(removals.isEmpty())
        listed = SbxCommandResult(0, "[$inventory]")
        access.release()
        assertTrue(removals.isEmpty())
    }

    @Test
    fun aTimedOutRemovalThatActuallySucceededNeedsNoRetryOrWarning() {
        grant()
        removeExit = -1
        access.release()
        access.release()
        assertEquals(1, removals.size)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun failedRemovalIsRecheckedBeforeRetryAndAnEditedRuleStaysAlone() {
        grant()
        removeExit = 1
        access.release()
        removeExit = 0
        rules = rules.copy(stdout = """{"rules":[${row.replace("584c11cd", "12345678")}]}""")
        access.release()
        assertEquals(1, removals.size)
        rules = rules.copy(stdout = """{"rules":[$row]}""")
        access.release()
        assertEquals("Never reclaim an edited rule", 1, removals.size)
    }

    @Test
    fun successWithoutRemovalCannotDiscardTheReceipt() {
        grant()
        removeApplied = false
        access.release()
        assertTrue(warnings.single().contains(target))
        removeApplied = true
        access.release()
        assertEquals(2, removals.size)
    }

    @Test
    fun anAmbiguousGrantCannotBecomeRemovableWhenItsPolicyLaterLooksValid() {
        rules = SbxCommandResult(0, """{"rules":[$row,$row]}""")
        assertThrows(SbxCommandFailure::class.java) { grant() }
        rules = SbxCommandResult(0, """{"rules":[$row]}""")
        access.release()
        assertTrue(removals.isEmpty())
        assertTrue(warnings.single().contains(target))
        assertNull(access.pendingCleanup)
    }

    @Test
    fun aFailedGrantPinsTheFirstVerifiedPolicyBeforeRetryingCleanup() {
        assertThrows(SbxCommandFailure::class.java) { grant(exit = -1) }
        removeExit = 1
        access.release()
        removeExit = 0
        rules = SbxCommandResult(0, """{"rules":[${row.replace("584c11cd", "12345678")}]}""")
        access.release()
        assertEquals(1, removals.size)
        assertEquals(1, warnings.size)
        assertNull(access.pendingCleanup)
    }

    @Test
    fun runnerExceptionCannotHideTheOriginalFailureOrLoseTheReceipt() {
        grant()
        lookupError = java.io.IOException("private diagnostic")
        access.release()
        val message = warnings.single()
        assertTrue(name in message && target in message && "private" !in message)
        lookupError = null
        access.release()
        assertEquals(1, removals.size)
    }
}

internal fun mcpPolicyRow(name: String, id: String, target: String): String =
    """
    {
      "id":"$id","name":"$id","policy_id":"584c11cd-7b08-49c5-b19f-68c3733f02c3",
      "scope":"sandbox:$name","applies_to":"sandbox:$name","sandbox_id":"$name",
      "resource_type":"network","decision":"allow","resources":["$target"],
      "origin":"scoped","layer":"local","status":"active","editable":true,
      "provenance":{"created_via":"added"},"actions":["net:connect:tcp"]
    }
    """
        .trimIndent()
