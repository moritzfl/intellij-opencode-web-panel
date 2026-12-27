package de.moritzf.opencodewebpanel.server

import java.nio.file.Files
import java.nio.file.Path

/** One serve's bindings. Only publish these after guest setup and a fresh inventory check. */
internal class SbxMountedPaths(
    spec: SbxLaunchSpec,
    record: SbxSandboxRecord,
    extras: List<SbxExtraMount>,
    val sharedConfig: Path?,
    private val store: SbxExtraMount?,
) {
    // Disabling persistence applies at Reset. Never replace an adopted VM's own data directory.
    val linkStore = store?.takeIf {
        !record.adopted && (record.sessionStoreLinked || spec.persistSandboxSessions)
    }
    // Keep checking the original paths even when Docker binds the resolved source directly.
    private val targets =
        (extras + listOfNotNull(store)).associate { mount ->
            SbxCli.posixPath(mount.hostPath) to SbxCli.resolvedMountPath(Path.of(mount.hostPath))
        }
    val sharedConfigSource = sharedConfig?.let { targets.getValue(SbxCli.posixPath(it.toString())) }
    val mountedExtras = extras.map { mount ->
        if (Path.of(mount.hostPath) == sharedConfig) mount
        else
            mount.atSource(
                SbxCli.posixPath(targets.getValue(SbxCli.posixPath(mount.hostPath)).toString()),
            )
    }
    val mounts =
        SbxCli.guestToHostPathMappings(
                spec.canonicalDirectory,
                mountedExtras,
                linkStore?.hostPath,
                includeIdentity = true,
            )
            .map { (guest, host) ->
                guest to (targets[host]?.let { SbxCli.posixPath(it.toString()) } ?: host)
            }
    val shadowedRoots = OpenCodeHostPaths.shadowedRoots(mounts)
    val hostDirectory =
        requireNotNull(
                OpenCodeHostPaths.workingDirectory(
                    Path.of(spec.canonicalDirectory),
                    spec.workingDirectory,
                    shadowedRoots,
                ),
            ) {
                "The working directory must be inside the workspace and visible in the sandbox."
            }
            .toString()

    fun problems(record: SbxSandboxRecord, workspaces: List<String>): List<String> = buildList {
        for ((path, target) in targets) {
            if (runCatching { Path.of(path).toRealPath() }.getOrNull() != target)
                add("The sandbox mount at $path changed. Check the host path before starting.")
        }
        if (
            sharedConfig != null &&
                (mountedExtras.none { Path.of(it.hostPath) == sharedConfig && it.readOnly } ||
                    !Files.isDirectory(sharedConfig) ||
                    !SbxCli.hasReadOnlyWorkspace(workspaces, sharedConfig.toString()))
        )
            add(SbxCli.SHARED_CONFIG_REQUIRED)
        if (!SbxSessionStore.matches(record, workspaces, store)) add(SbxCli.SESSION_STORE_REQUIRED)
        for (mount in mountedExtras) {
            val host = Path.of(mount.hostPath)
            if (host == sharedConfig) continue
            if (!SbxCli.hasExactWorkspace(workspaces, mount.hostPath, mount.readOnly))
                add("Could not verify the sandbox mount for ${mount.hostPath}")
        }
    }

    fun verify(record: SbxSandboxRecord, workspaces: List<String>) {
        val issues = problems(record, workspaces)
        require(issues.isEmpty()) { issues.joinToString("\n") }
    }
}
