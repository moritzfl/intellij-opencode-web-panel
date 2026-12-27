package de.moritzf.opencodewebpanel.server

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** The next VM follows the project spec. A running VM keeps its original bind until Reset. */
internal object SbxSessionStore {
    fun requested(spec: SbxLaunchSpec): SbxExtraMount? =
        if (spec.persistSandboxSessions) SbxCli.persistSandboxMount(spec.name) else null

    /**
     * Discover the store to protect, never authority to replace a guest directory. Legacy records
     * can lack a create snapshot, and a failed setup can leave an attached but unlinked store. Only
     * return the generated path. Inventory and ownership XML can identify it or rule it out.
     */
    fun installed(
        record: SbxSandboxRecord,
        workspaces: List<String> = emptyList(),
    ): SbxExtraMount? {
        val created = SbxCli.parseCreateSnapshot(record.createSnapshot)?.extraCreateArgs.orEmpty()
        return find(record.name, created + workspaces, record.sessionStoreLinked)
    }

    private fun find(name: String, binds: List<String>, linked: Boolean = false): SbxExtraMount? {
        val mount = SbxCli.persistSandboxMount(name)
        val path = Path.of(mount.hostPath)
        val exists by lazy { Files.exists(path, NOFOLLOW_LINKS) }
        var found = linked
        for (arg in binds) {
            val bind =
                requireNotNull(SbxWorkspaceBind.parse(arg)) { "Invalid sandbox workspace: $arg" }
            val host = bind.source.trimEnd('/')
            if (!host.endsWith("/sbx/$name") && !bind.guest.trimEnd('/').endsWith("/sbx/$name")) {
                // Do not mistake an alias for an absent store, even on a legacy VM.
                val other = Path.of(host)
                require(
                    other.normalize() != path &&
                        !(exists &&
                            runCatching { Files.isSameFile(other, path) }.getOrDefault(false)),
                ) {
                    "Sandbox conversation storage uses a different path. Check the mounts in This Project."
                }
                continue
            }
            require(
                bind.guest.trimEnd('/') == SbxCli.guestBindPath(mount.hostPath) &&
                    (host == mount.hostPath ||
                        host == SbxCli.posixPath(SbxCli.resolvedMountPath(path).toString())),
            ) {
                "The sandbox data directory changed. Restore the original data directory before starting or resetting this sandbox."
            }
            found = true
        }
        return mount.takeIf { found }
    }

    /** Inventory can reveal a store missing from a legacy record or an explicitly confirmed VM. */
    fun checkReplacement(
        spec: SbxLaunchSpec,
        record: SbxSandboxRecord?,
        vm: SbxSandboxListEntry?,
    ): SbxExtraMount? {
        val bound = vm?.let { find(it.name, it.workspaces) }
        if (vm != null && bound != null) {
            require(SbxCli.persistMountIsAttached(vm.workspaces, bound)) {
                "Could not verify separate writable conversation storage. Check sbx ls --json. The VM was kept."
            }
        }
        val previous = record?.let { installed(it) }
        for (mount in listOfNotNull(previous, bound, requested(spec)).distinct()) {
            checkDirectory(mount, mustExist = mount == previous || mount == bound)
        }
        return bound ?: previous
    }

    fun prepare(mount: SbxExtraMount, existing: Boolean) {
        val folder = checkDirectory(mount, mustExist = existing)
        if (!existing) {
            Files.createDirectories(folder)
            checkDirectory(mount, mustExist = true)
        }
    }

    fun matches(
        record: SbxSandboxRecord,
        workspaces: List<String>,
        expected: SbxExtraMount?,
    ): Boolean {
        if (installed(record, workspaces) != expected) return false
        if (expected == null) return true
        if (!SbxCli.persistMountIsAttached(workspaces, expected)) return false
        checkDirectory(expected, mustExist = true)
        return true
    }

    fun verify(record: SbxSandboxRecord, workspaces: List<String>, expected: SbxExtraMount?) {
        require(matches(record, workspaces, expected)) {
            "Sandbox conversation storage changed. Check the mounts in This Project."
        }
    }

    /** A missing folder is valid only when provisioning a new store. */
    fun checkDirectory(mount: SbxExtraMount, mustExist: Boolean): Path {
        val store = Path.of(mount.hostPath)
        require(
            store.isAbsolute &&
                !Files.isSymbolicLink(store.parent) &&
                !Files.isSymbolicLink(store) &&
                ((!mustExist && Files.notExists(store, NOFOLLOW_LINKS)) ||
                    Files.isDirectory(store, NOFOLLOW_LINKS) && Files.isWritable(store)),
        ) {
            "Sandbox conversation storage needs a writable folder without symbolic links: $store"
        }
        require(Files.notExists(store.resolve(".ocwp-copy-pending"), NOFOLLOW_LINKS)) {
            "An earlier copy did not finish. Check $store and the VM's conversations before removing .ocwp-copy-pending."
        }
        return store
    }
}
