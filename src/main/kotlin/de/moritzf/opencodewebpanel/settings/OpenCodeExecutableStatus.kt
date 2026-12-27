package de.moritzf.opencodewebpanel.settings

import de.moritzf.opencodewebpanel.server.OpenCodeExecutableProbe
import de.moritzf.opencodewebpanel.server.SbxCli

/** Status under an executable choice; [problem] renders it as an error. */
/** [found] is false for a missing executable that is not a problem, so it gets no green dot. */
internal data class ExecutableStatus(
    val text: String,
    val problem: Boolean,
    val found: Boolean = !problem,
)

internal fun openCodeExecutableStatus(
    probe: OpenCodeExecutableProbe,
    custom: Boolean,
    entered: String,
): ExecutableStatus {
    val path = probe.path
    return when {
        path != null && probe.desktopApp ->
            ExecutableStatus(
                "$path is the Desktop launcher. Choose Auto detect or its bundled opencode-cli executable.",
                true,
            )
        path != null && probe.failed ->
            ExecutableStatus("$path did not answer opencode --version.", true)
        path != null ->
            ExecutableStatus(
                probe.version?.let { "OpenCode $it · $path" } ?: path,
                false,
            )
        custom && entered.isEmpty() ->
            ExecutableStatus("Enter the path to opencode, or choose Auto detect.", true)
        custom -> ExecutableStatus("Not found or not executable: $entered", true)
        else ->
            ExecutableStatus(
                "opencode was not found on PATH or in common install locations. " +
                    "Install the OpenCode CLI or Desktop, or choose its executable path.",
                true,
            )
    }
}

/**
 * What a sandbox start needs from this computer, in one line under the runtime choice. Docker
 * sign-in cannot be read without starting the daemon, so it is not part of the line.
 */
internal fun sandboxPrerequisitesText(
    probe: OpenCodeExecutableProbe,
    policy: SbxPolicyStatus?,
): ExecutableStatus {
    val sbx =
        when {
            probe.path == null -> "sbx not found"
            probe.failed -> "sbx does not run"
            probe.tooOld -> "sbx ${probe.version} is too old (needs ${SbxCli.MINIMUM_SBX_VERSION})"
            else -> probe.version?.let { "sbx $it" } ?: "sbx found"
        }
    val network =
        when (policy) {
            SbxPolicyStatus.PRESENT -> "network policy set up"
            SbxPolicyStatus.ABSENT -> "no network policy yet"
            null -> null // A missing or incompatible sbx cannot report a policy.
            else -> "could not check network policy"
        }
    val ready =
        probe.path != null && !probe.failed && !probe.tooOld && policy == SbxPolicyStatus.PRESENT
    return ExecutableStatus("This computer: $sbx" + network?.let { " · $it" }.orEmpty(), !ready)
}

/** sbx is optional: missing is only a problem when the user pointed at a path. */
internal fun sbxExecutableStatus(
    probe: OpenCodeExecutableProbe,
    custom: Boolean,
    entered: String,
): ExecutableStatus {
    val path = probe.path
    return when {
        path != null && probe.failed -> ExecutableStatus("$path did not answer sbx version.", true)
        path != null && probe.tooOld ->
            ExecutableStatus(
                "Uses $path (sbx ${probe.version}). Docker Sandboxes need sbx " +
                    "${SbxCli.MINIMUM_SBX_VERSION} or later; update sbx.",
                true,
            )
        path != null -> ExecutableStatus(probe.version?.let { "sbx $it · $path" } ?: path, false)
        custom && entered.isEmpty() ->
            ExecutableStatus("Enter the path to sbx, or choose Auto detect.", true)
        custom -> ExecutableStatus("Not found or not executable: $entered", true)
        else ->
            ExecutableStatus(
                "sbx was not found. Only Docker Sandbox projects need it.",
                false,
                found = false,
            )
    }
}
