package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.diagnostic.thisLogger

/**
 * The CLI addresses local ports by name. Verify the name still belongs to this VM after each read.
 */
internal class SbxServePorts(
    private val runner: SbxCommandRunner,
    private val sbx: String,
    private val record: SbxSandboxRecord,
) {
    private val name = record.name

    private fun run(command: List<String>) = runner.run(command, emptyMap(), 15_000L)

    /** Null while the VM is stopped. Publishing a port would start it. */
    fun read(verify: (SbxSandboxListEntry) -> Unit = {}): List<SbxPortMapping>? {
        val ports = run(SbxCli.buildPortsCommand(sbx, name))
        val inventory = run(SbxCli.buildLsCommand(sbx))
        val owned =
            inventory
                .takeIf { it.exitCode == 0 }
                ?.let { SbxCli.parseLsJsonOrNull(it.stdout, requireUniqueIdentities = true) }
                ?.singleOrNull(record::canAddress)
                ?: throw SbxCommandFailure(
                    "Verify sandbox ports",
                    -1,
                    "Could not verify the sandbox identity. Check the sandbox in This Project.",
                    fromSbx = false,
                )
        if (owned.status != "running") return null
        verify(owned)
        if (!owned.portsComplete || ports.exitCode != 0) unverifiedPorts()
        val listed = SbxCli.parseCompletePorts(ports.stdout) ?: unverifiedPorts()
        val inventoryBindings = verifiedBindings(owned.ports)
        if (listed.isEmpty()) return inventoryBindings
        val bindings = verifiedBindings(listed)
        // A delayed response may refer to a mapping that has already been replaced.
        if (owned.ports.isNotEmpty() && bindings.toSet() != inventoryBindings.toSet())
            unverifiedPorts()
        return bindings
    }

    /** A host TCP port must point to a single guest port. UDP has its own port space. */
    private fun verifiedBindings(ports: List<SbxPortMapping>): List<SbxPortMapping> {
        val bindings = SbxCli.loopbackPortMappings(ports)
        val hosts = bindings.mapTo(mutableSetOf()) { it.hostPort }
        val matching = ports.count {
            it.hostPort in hosts &&
                it.acceptsIpv4Tcp &&
                (it.hostIp == "127.0.0.1" || it.hostIp == "0.0.0.0")
        }
        if (matching != hosts.size) unverifiedPorts()
        return bindings
    }

    private fun unverifiedPorts(): Nothing =
        throw SbxCommandFailure(
            "Verify sandbox ports",
            -1,
            "Docker Sandboxes did not confirm the port mappings. Check the sandbox ports and try again.",
            fromSbx = false,
        )

    data class PublishResult(val published: Boolean, val error: String? = null)

    /**
     * A failed bind must leave the previous mapping intact. Only startup may reset a stale binding.
     */
    fun publishIfMissing(
        ports: List<SbxPortMapping>,
        desired: Int?,
        force: Boolean = false,
        canChange: () -> Boolean = { true },
    ): PublishResult {
        val present = ports.filter { desired == null || it.hostPort == desired }
        if (present.isNotEmpty() && !force) return PublishResult(false)
        val spec = SbxCli.publishSpec(desired)
        // Only repair a single, unchanged IPv4 mapping. Dual-stack bindings may be in use.
        if (desired != null && present.isNotEmpty()) {
            val stale =
                present.singleOrNull()?.takeIf { it.protocol == "tcp4" }
                    ?: return PublishResult(
                        false,
                        "Cannot safely replace the mapping on port $desired.",
                    )
            if (read()?.singleOrNull { it.hostPort == desired } != stale || !canChange())
                return PublishResult(false)
            if (!remove(stale))
                return PublishResult(false, "Could not remove the stale mapping on port $desired.")
            if (read()?.none { it.hostPort == desired } != true) return PublishResult(false)
        }
        if (!canChange()) return PublishResult(false)
        val result = run(SbxCli.buildPortsPublishCommand(sbx, name, spec))
        if (result.exitCode == 0) return PublishResult(true)
        return PublishResult(
            false,
            "Could not publish sandbox port $spec (exit ${result.exitCode}).\n${result.output}"
                .trim(),
        )
    }

    /**
     * A failed Apply can withdraw only the binding it added, even if Stop has since been queued.
     */
    fun rollback(port: Int, stillOwned: () -> Boolean): String? {
        if (!stillOwned()) return null
        val added =
            try {
                read()?.singleOrNull { it.hostPort == port && it.protocol == "tcp4" }
            } catch (_: SbxCommandFailure) {
                return "Could not verify whether port $port is still published. Check the sandbox ports."
            }
        if (added == null || !stillOwned() || remove(added)) return null
        return "Docker Sandboxes could not remove port $port. Check the sandbox ports."
    }

    /** A synchronous RUNNING listener can stop or replace serve before cleanup starts. */
    fun retirePrevious(
        ports: List<SbxPortMapping>,
        previousUrl: String?,
        confirmedPort: Int,
        stillCurrent: () -> Boolean,
    ): String? {
        if (previousUrl == null) return null
        val previous =
            ports.singleOrNull {
                it.protocol == "tcp4" &&
                    it.hostPort != confirmedPort &&
                    OpenCodeServerProtocol.publishedSandboxUrl(it.hostPort) == previousUrl
            } ?: return null
        try {
            if (!stillCurrent()) return null
            val live = read() ?: return null
            if (previous !in live || live.none { it.hostPort == confirmedPort } || !stillCurrent())
                return null
            if (remove(previous)) return null
        } catch (_: SbxCommandFailure) {
            return "OpenCode switched to port $confirmedPort. Check whether port ${previous.hostPort} is still published."
        }
        return "OpenCode is using port $confirmedPort. Docker Sandboxes could not remove the previous mapping on port ${previous.hostPort}."
    }

    private fun remove(mapping: SbxPortMapping): Boolean {
        val spec = SbxCli.unpublishSpec(mapping)
        val result = run(SbxCli.buildPortsUnpublishCommand(sbx, name, spec))
        if (result.exitCode == 0) return true
        thisLogger().warn("Could not unpublish sandbox port $spec (exit ${result.exitCode})")
        return false
    }
}
