package de.moritzf.opencodewebpanel.server

internal const val SANDBOX_RECREATION_WARNING =
    "Recreating the sandbox deletes installed packages, sandbox-specific secrets and other VM-only data."

internal enum class SbxApplyEffect {
    NONE,
    LIVE,
    RESTART,
    RECREATE,
}

internal data class SbxApplyChange(val summary: String, val effect: SbxApplyEffect)

internal data class SbxApplyPreview(
    val directory: String,
    val runtimeLabel: String,
    val changes: List<SbxApplyChange>,
    val historyNote: String,
) {
    val effect: SbxApplyEffect
        get() = changes.maxByOrNull { it.effect.ordinal }?.effect ?: SbxApplyEffect.NONE

    fun message(starting: Boolean = false): String {
        val lines = ArrayList<String>()
        lines += "Directory: $directory"
        lines += "Runtime: $runtimeLabel"
        if (changes.isEmpty()) {
            lines += "Nothing restarts."
        } else {
            lines += "Changes:"
            changes.forEach { change ->
                val label =
                    if (starting && change.effect == SbxApplyEffect.RESTART) "starts OpenCode"
                    else effectLabel(change.effect)
                lines += "• ${change.summary}" + label?.let { " — $it" }.orEmpty()
            }
        }
        // The retention note describes removing a VM, never a server restart or a live edit.
        if (effect == SbxApplyEffect.RECREATE) {
            lines += SANDBOX_RECREATION_WARNING
            if (historyNote.isNotBlank()) lines += historyNote
            lines += "Cancel leaves settings and the VM unchanged."
        }
        return lines.joinToString("\n")
    }

    companion object {
        /**
         * [oldSpec] is the destination's stored spec, or the defaults the runtime currently uses
         * when none exists yet. [hasVm] says whether this directory owns a sandbox VM: create-time
         * options only need a recreate once one exists.
         */
        fun build(
            directory: String,
            oldSpec: SbxLaunchSpec,
            newSpec: SbxLaunchSpec,
            directoryChanged: Boolean,
            portChanged: Boolean,
            historyNote: String,
            hasVm: Boolean = true,
        ): SbxApplyPreview {
            val changes = ArrayList<SbxApplyChange>()
            if (directoryChanged)
                changes += SbxApplyChange("OpenCode directory", SbxApplyEffect.RESTART)
            if (oldSpec.useSandbox != newSpec.useSandbox) {
                changes +=
                    SbxApplyChange(
                        if (newSpec.useSandbox) "Switch to Docker Sandbox"
                        else "Switch to Host CLI",
                        SbxApplyEffect.RESTART,
                    )
            }
            if (portChanged) {
                changes +=
                    SbxApplyChange(
                        "Server port",
                        if (newSpec.useSandbox && oldSpec.useSandbox) SbxApplyEffect.LIVE
                        else SbxApplyEffect.RESTART,
                    )
            }
            // Sandbox-only options do not affect the Host CLI; they apply once the sandbox is used.
            if (!newSpec.useSandbox)
                return SbxApplyPreview(directory, runtimeLabel(newSpec), changes, historyNote)
            if (oldSpec.enableIntellijMcp != newSpec.enableIntellijMcp) {
                changes +=
                    SbxApplyChange(
                        if (newSpec.enableIntellijMcp) "Enable IntelliJ MCP access"
                        else "Disable IntelliJ MCP access",
                        SbxApplyEffect.RESTART,
                    )
            }
            if (oldSpec.workingDirectory != newSpec.workingDirectory) {
                changes += SbxApplyChange("OpenCode working directory", SbxApplyEffect.RESTART)
            }
            val recreate = if (hasVm) SbxApplyEffect.RECREATE else SbxApplyEffect.NONE
            val atCreate = if (hasVm) "" else " (applies when the sandbox is created)"
            if (oldSpec.shareHostOpencodeConfig != newSpec.shareHostOpencodeConfig) {
                changes += SbxApplyChange("Host OpenCode config sharing$atCreate", recreate)
            }
            // Each version is its own Docker kit image.
            if (oldSpec.openCodeVersion != newSpec.openCodeVersion) {
                changes +=
                    SbxApplyChange(
                        "OpenCode ${newSpec.openCodeVersion.yamlValue()} " +
                            "(${SbxCli.kitLabel(newSpec.openCodeVersion, newSpec.openCodeImage)})" +
                            atCreate,
                        recreate,
                    )
            } else if (oldSpec.openCodeImage != newSpec.openCodeImage) {
                changes +=
                    SbxApplyChange(
                        "Docker image ${SbxCli.openCodeImageLabel(oldSpec.openCodeImage)} → " +
                            "${SbxCli.openCodeImageLabel(newSpec.openCodeImage)}$atCreate",
                        recreate,
                    )
            }
            if (
                newSpec.kits.size < oldSpec.kits.size ||
                    newSpec.kits.take(oldSpec.kits.size) != oldSpec.kits
            ) {
                changes += SbxApplyChange("Kits removed or reordered$atCreate", recreate)
            } else if (newSpec.kits.size > oldSpec.kits.size) {
                changes +=
                    SbxApplyChange(
                        "Append sandbox kit$atCreate",
                        if (hasVm) SbxApplyEffect.LIVE else SbxApplyEffect.NONE,
                    )
            }
            // These are portable spec paths, possibly relative or variable-based. Resolving
            // them in the IDE process directory can merge unrelated entries.
            val oldMounts = oldSpec.extraMounts.groupBy { SbxCli.posixPath(it.hostPath) }
            val newMounts = newSpec.extraMounts.groupBy { SbxCli.posixPath(it.hostPath) }
            if (newMounts.keys.any { it !in oldMounts }) {
                changes += SbxApplyChange("New extra mount$atCreate", recreate)
            }
            if (oldMounts.keys.any { it !in newMounts }) {
                changes += SbxApplyChange("Extra mount removed$atCreate", recreate)
            }
            fun <T> changed(value: (SbxExtraMount) -> T) = newMounts.any { (host, mounts) ->
                val old = oldMounts[host] ?: return@any false
                old.map(value).toSet() != mounts.map(value).toSet()
            }
            if (changed(SbxExtraMount::readOnly)) {
                changes += SbxApplyChange("Extra mount read-only setting$atCreate", recreate)
            }
            if (changed(SbxExtraMount::sandboxPath)) {
                changes += SbxApplyChange("Extra mount sandbox path", SbxApplyEffect.RESTART)
            }
            val atReset =
                if (hasVm) " (applies at Reset)" else " (applies when the sandbox is created)"
            if (oldSpec.memory != newSpec.memory) {
                changes +=
                    SbxApplyChange(
                        "Memory ${oldSpec.memory} → ${newSpec.memory}$atReset",
                        SbxApplyEffect.NONE,
                    )
            }
            if (oldSpec.cpus != newSpec.cpus) {
                changes +=
                    SbxApplyChange(
                        "CPUs ${oldSpec.cpus} → ${newSpec.cpus}$atReset",
                        SbxApplyEffect.NONE,
                    )
            }
            if (oldSpec.protectSandboxFiles != newSpec.protectSandboxFiles) {
                changes += SbxApplyChange("Protect sandbox files$atReset", SbxApplyEffect.NONE)
            }
            if (oldSpec.persistSandboxSessions != newSpec.persistSandboxSessions) {
                changes += SbxApplyChange("Persist sandbox sessions$atReset", SbxApplyEffect.NONE)
            }
            return SbxApplyPreview(directory, runtimeLabel(newSpec), changes, historyNote)
        }

        fun runtimeLabel(spec: SbxLaunchSpec): String {
            return if (spec.useSandbox) "Docker Sandbox" else "Host CLI"
        }

        /** Null for changes that are only saved; their summary says when they take effect. */
        fun effectLabel(effect: SbxApplyEffect): String? =
            when (effect) {
                SbxApplyEffect.LIVE -> "applies now"
                SbxApplyEffect.RESTART -> "restarts OpenCode"
                SbxApplyEffect.RECREATE -> "recreates the sandbox"
                SbxApplyEffect.NONE -> null
            }
    }
}
