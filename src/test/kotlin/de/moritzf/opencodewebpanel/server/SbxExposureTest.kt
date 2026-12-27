package de.moritzf.opencodewebpanel.server

import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SbxExposureTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun projectLocalMountsAreNotExposure() {
        val project = temp.newFolder("project").toPath().toRealPath().toString()
        val spec =
            base(project).copy(extraMounts = listOf(SbxExtraMount("./docs", "/home/agent/docs")))
        val exposure =
            SbxExposure.of(spec, project, hostHome = "/home/user", hostConfigDir = Path.of("/cfg"))
        assertTrue(exposure.isEmpty)
        assertEquals("", exposure.fingerprint)
    }

    @Test
    fun conflictingGuestPathsAndAccessModesAreRejectedBeforeReset() {
        val project = temp.newFolder("repo").toPath().toRealPath()
        val first = temp.newFolder("first").canonicalPath
        val second = temp.newFolder("second").canonicalPath
        val guest = "/home/agent/docs"
        val spec = base(project.toString())
        val docs = SbxExtraMount(first, guest, readOnly = true)
        fun review(vararg mounts: SbxExtraMount) =
            SbxExposure.of(spec.copy(extraMounts = mounts.toList()), project.toString())
        review(docs, docs.copy(sandboxPath = "/home/agent/more"))
        for (conflict in
            listOf(
                SbxExtraMount(second, guest),
                SbxExtraMount(second, "/home/agent/./docs/"),
                SbxExtraMount(second, SbxCli.guestBindPath(first)),
                SbxExtraMount(second, SbxCli.guestBindPath(project.toString())),
                SbxExtraMount(first, "/home/agent/writable"),
                SbxExtraMount("./", "/home/agent/repo", readOnly = true),
            )) {
            for (mounts in listOf(listOf(docs, conflict), listOf(conflict, docs))) {
                val error =
                    org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                        review(*mounts.toTypedArray())
                    }
                assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("mount"))
            }
        }
    }

    @Test
    fun anAliasRetargetedBetweenInventoryReadsCannotDuplicateAWorkspace() {
        val workspace = temp.newFolder("repo").toPath().toRealPath()
        val other = temp.newFolder("other").toPath().toRealPath()
        val link = workspace.resolveSibling("alias")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(link, other) }.isSuccess,
        )
        val binds = listOf(workspace.toString(), "$link:ro")
        fun matches() = SbxCli.hasExactWorkspace(binds, workspace.toString(), readOnly = false)
        assertTrue(matches())
        assertFalse(
            OpenCodeServerProtocol.isSameFilesystemPath(link.toString(), workspace.toString()),
        )
        Files.delete(link)
        Files.createSymbolicLink(link, workspace)
        assertFalse(matches())
        val mount = SbxExtraMount(link.toString(), "/home/agent/project", readOnly = true)
        val spec = base(workspace.toString()).copy(extraMounts = listOf(mount))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SbxExposure.of(spec, workspace.toString())
        }
        Files.delete(link)
        Files.createSymbolicLink(link, other)
        assertTrue(matches())
        SbxExposure.of(spec, workspace.toString())
    }

    @Test
    fun provisioningUsesTheCurrentHostEvenIfTheAliasOncePointedAtTheProject() {
        val workspace = temp.newFolder("repo").toPath().toRealPath()
        val other = temp.newFolder("other").toPath().toRealPath()
        val link = workspace.resolveSibling("alias")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(link, workspace) }.isSuccess,
        )
        val root = workspace.toString()
        val alias = SbxCli.posixPath(link.toString())
        val mount = SbxExtraMount(alias, "/home/agent/docs")
        val record = SbxSandboxRecord("id", "example", "opencode", root)
        assertTrue(OpenCodeServerProtocol.isSameFilesystemPath(alias, root))
        Files.delete(link)
        Files.createSymbolicLink(link, other)
        val source = SbxCli.posixPath(other.toString())
        assertEquals(listOf(source), SbxCli.extraMountCreateArgs(listOf(mount), root))
        fun reasons(listed: List<String>, mounts: List<SbxExtraMount>) =
            SbxCli.recreateReasons(record, listed, root, "", false, mounts, emptyList(), null)
        assertEquals(listOf("new mount $source"), reasons(listOf(root), listOf(mount)))
        assertTrue(reasons(listOf(root, alias), emptyList()).single().contains("removed"))
        // A bare alias in the inventory cannot prove which host folder Docker originally bound.
        assertTrue(reasons(listOf(root, alias), listOf(mount)).isNotEmpty())
        assertTrue(reasons(listOf(root, source), listOf(mount)).isEmpty())
        assertTrue(reasons(listOf(root, source, "$alias:ro"), listOf(mount)).isNotEmpty())
        Files.delete(link)
        Files.createSymbolicLink(link, temp.newFolder("changed").toPath().toRealPath())
        assertTrue(reasons(listOf(root, source), listOf(mount)).isNotEmpty())
    }

    @Test
    fun resolvedBindCannotBeCoveredByAnotherGuestLink() {
        val workspace = temp.newFolder("repo").toPath().toRealPath()
        val original = temp.newFolder("docs").toPath().toRealPath()
        val alias = workspace.resolve("linked-docs")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(alias, original) }.isSuccess,
        )
        val root = workspace.toString()
        val other = temp.newFolder("other").toPath().toRealPath()
        val mounts =
            listOf(
                SbxExtraMount("./linked-docs", "/home/agent/docs"),
                SbxExtraMount(other.toString(), SbxCli.guestBindPath(original.toString())),
            )
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SbxExposure.of(base(root).copy(extraMounts = mounts), root)
        }
    }

    @Test
    fun protectedKitsUseOneReadOnlyBindPerResolvedFolder() {
        val project = temp.newFolder("repo").toPath().toRealPath()
        val root = project.toString()
        val control = Files.createDirectories(project.resolve("opencode-sbx"))
        val kit = temp.newFolder("kit").toPath().toRealPath()
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(project.resolve("kit"), kit) }.isSuccess,
        )
        Files.createSymbolicLink(control.resolve("external"), kit)
        Files.createSymbolicLink(project.resolve("control"), control)
        val refs = listOf("./kit", kit.toString(), "./control")
        val expected = listOf(control, kit).map { SbxCli.posixPath(it.toString()) + ":ro" }
        for (kits in listOf(refs, listOf("./opencode-sbx/external"))) {
            val protected = SbxCli.sandboxProtectMounts(root, kits)
            assertEquals(expected, SbxCli.extraMountCreateArgs(protected, root))
        }
    }

    @Test
    fun movingAProtectedKitChangesTheReviewedFolderEvenWithIdenticalContents() {
        val project = temp.newFolder("repo").toPath().toRealPath()
        val first = temp.newFolder("first").toPath().toRealPath()
        val second = temp.newFolder("second").toPath().toRealPath()
        for (kit in listOf(first, second)) Files.writeString(
            kit.resolve("spec.yml"),
            "kind: mixin\n",
        )
        val link = project.resolve("kit")
        org.junit.Assume.assumeTrue(runCatching { Files.createSymbolicLink(link, first) }.isSuccess)
        val spec = base(project.toString()).copy(kits = listOf("./kit"), protectSandboxFiles = true)
        fun exposure() = SbxExposure.of(spec, project.toString())
        val initial = exposure()
        assertTrue(initial.reviewMessage().contains(SbxCli.posixPath(first.toString())))
        Files.delete(link)
        Files.createSymbolicLink(link, second)
        assertNotEquals(initial.fingerprint, exposure().fingerprint)
        assertTrue(exposure().reviewMessage().contains(SbxCli.posixPath(second.toString())))
    }

    @Test
    fun aLegacySpecCannotReplaceAVmWithALinkedLauncherDirectory() {
        val project = temp.newFolder("repo").toPath().toRealPath()
        val other = temp.newFolder("external").toPath().toRealPath()
        val control = SbxLaunchSpec.projectControlDir(project.toString())
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(control, other) }.isSuccess,
        )
        for (protect in listOf(false, true)) {
            val spec = base(project.toString()).copy(protectSandboxFiles = protect)
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                SbxExposure.of(spec, project.toString())
            }
        }
    }

    @Test
    fun invalidProtectedKitBindIsRejectedEvenWithoutOtherMounts() {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar == '/')
        val project = temp.newFolder("repo").toPath().toRealPath()
        val kit = Files.createDirectory(project.resolve("kit:dir"))
        Files.writeString(kit.resolve("spec.yaml"), "kind: mixin\n")
        val spec =
            base(project.toString())
                .copy(
                    kits = listOf("./kit:dir"),
                    persistSandboxSessions = false,
                    protectSandboxFiles = true,
                )
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SbxExposure.of(spec, project.toString())
        }
    }

    @Test
    fun aGuestLinkCannotHideTheWorkspaceOrAnotherMount() {
        val project = temp.newFolder("repo").toPath().toRealPath()
        val first = temp.newFolder("first").canonicalPath
        val second = temp.newFolder("second").canonicalPath
        val working = Files.createDirectories(project.resolve("src/main"))
        val spec =
            base(project.toString())
                .copy(
                    workingDirectory = "./src/main",
                    persistSandboxSessions = false,
                )
        val docs = SbxExtraMount(first, "/home/agent/docs")
        for (path in
            listOf(
                "/",
                SbxCli.guestBindPath(project.parent.toString()),
                SbxCli.guestBindPath(working.toString()),
                SbxCli.guestBindPath(working.parent.toString()),
                "/home/agent/docs/nested",
                "/home/agent",
            )) {
            val link = SbxExtraMount(second, path)
            for (mounts in listOf(listOf(link, docs), listOf(docs, link))) {
                org.junit.Assert.assertThrows(path, IllegalArgumentException::class.java) {
                    SbxExposure.of(spec.copy(extraMounts = mounts), project.toString())
                }
            }
        }
        val sibling =
            SbxExtraMount(second, SbxCli.guestBindPath(project.resolve("docs").toString()))
        SbxExposure.of(spec.copy(extraMounts = listOf(docs, sibling)), project.toString())
    }

    @Test
    fun mcpReviewCoversOnlyTheUsableIdePortAndIncludesTheScopeOfAccess() {
        val project = temp.root.toPath().toRealPath().toString()
        val spec = base(project).copy(useSandbox = true, enableIntellijMcp = true)
        val stream =
            IntellijMcpServerStartupStatus.running(streamUrl = "http://localhost:62001/stream")
        val sse = IntellijMcpServerStartupStatus.running(sseUrl = "http://127.0.0.1:62002/sse")
        val invalid =
            IntellijMcpServerStartupStatus.running(streamUrl = "http://example.org:62001/stream")
        val disabled =
            IntellijMcpServerStartupStatus(
                IntellijMcpServerStartupState.NOT_CONFIGURED_OR_DISABLED,
                "Disabled",
            )
        val legacy = SbxExposure.of(spec, project) { sse }
        val current = SbxExposure.of(spec, project) { stream }
        assertTrue(current.items.single().contains("localhost:62001"))
        assertTrue(current.reviewMessage().contains("Any process"))
        assertTrue(current.reviewMessage().contains("run commands"))
        assertTrue(current.reviewMessage().contains("after OpenCode stops"))
        assertTrue("Kits" !in current.reviewMessage())
        assertNotEquals(current.fingerprint, legacy.fingerprint)
        assertTrue(
            SbxExposure.of(spec.copy(enableIntellijMcp = false), project) { error("Disabled") }
                .isEmpty,
        )
        assertTrue(
            SbxExposure.of(spec.copy(openCodeVersion = SbxOpenCodeVersion.V2), project) { sse }
                .isEmpty,
        )
        assertTrue(SbxExposure.of(spec, project) { invalid }.isEmpty)
        assertTrue(SbxExposure.of(spec, project) { disabled }.isEmpty)
    }

    @Test
    fun outsideMountsSharedConfigAndKitsAreListed() {
        val project = temp.newFolder("project").toPath().toRealPath().toString()
        val home = temp.newFolder("home").toPath().toRealPath().toString()
        val spec =
            base(project)
                .copy(
                    extraMounts =
                        listOf(
                            SbxExtraMount("~/data", "/home/agent/data"),
                            SbxExtraMount("../other", "../other", readOnly = true),
                        ),
                    shareHostOpencodeConfig = true,
                    kits = listOf("git+https://example.com/kits.git#ref=v1"),
                )
        val items =
            SbxExposure.of(spec, project, hostHome = home, hostConfigDir = Path.of("/cfg/opencode"))
                .items
        assertEquals(
            listOf(
                "Host path mounted read-write: ${SbxCli.posixPath(Path.of(home).resolve("data").toString())}",
                "Host path mounted read-only: ${SbxCli.posixPath(Path.of(project).resolve("../other").normalize().toString())}",
                "Host OpenCode config shared read-only: /cfg/opencode",
                "Kit: git+https://example.com/kits.git#ref=v1",
            ),
            items,
        )
    }

    @Test
    fun sharingRejectsConflictingHostAndGuestPathsBeforeConfirmingAReset() {
        val project = temp.newFolder("project").toPath().toRealPath().toString()
        val shared = temp.newFolder("config", "opencode").toPath().toRealPath()
        val commands = Files.createDirectory(shared.resolve("commands"))
        val other = temp.newFolder("other").toPath().toRealPath().toString()
        val spec = base(project).copy(shareHostOpencodeConfig = true)
        val guest = SbxCli.guestBindPath(shared.toString())
        for (mount in
            listOf(
                SbxExtraMount(other, guest),
                SbxExtraMount(other, guest.substringBeforeLast("/")),
                SbxExtraMount(other, "$guest/commands"),
                SbxExtraMount(other, "$guest/../opencode/opencode.json"),
                SbxExtraMount(commands.toString(), "/elsewhere"),
                SbxExtraMount(shared.parent.toString(), "/elsewhere"),
            )) {
            val error =
                org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                    SbxExposure.of(
                        spec.copy(extraMounts = listOf(mount)),
                        project,
                        hostConfigDir = shared,
                    )
                }
            assertTrue(error.message.orEmpty(), error.message.orEmpty().contains("overlap"))
        }
        val sibling = SbxExtraMount(other, "$guest-backup")
        val duplicate = SbxExtraMount(shared.toString(), shared.toString())
        val exposure =
            SbxExposure.of(
                spec.copy(extraMounts = listOf(duplicate, sibling)),
                project,
                hostConfigDir = shared,
            )
        assertEquals(2, exposure.items.size)
        assertEquals(1, exposure.items.count { "read-write" in it })
        assertTrue(exposure.reviewMessage().contains("credentials"))
    }

    @Test
    fun extraMountsCannotCoverTheSessionBindOrTheGuestDirectoryDuringReset() {
        val project = temp.newFolder("project").toPath().toRealPath().toString()
        val spec = base(project)
        val store = SbxCli.sandboxPersistDataHome(spec.name)
        val guest = SbxCli.persistSandboxGuestPath()
        for (mount in
            listOf(
                SbxExtraMount("./docs", guest),
                SbxExtraMount("./docs", "$guest/child"),
                SbxExtraMount("./docs", "$guest/../opencode"),
                SbxExtraMount("./docs", "/home/agent/.local"),
                SbxExtraMount("./docs", store),
                SbxExtraMount(store, "/elsewhere", readOnly = true),
            )) {
            val configured = spec.copy(extraMounts = listOf(mount))
            val error =
                org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                    SbxExposure.of(configured, project)
                }
            assertTrue(
                error.message.orEmpty(),
                error.message.orEmpty().contains("conversation storage"),
            )
            val disabled = configured.copy(persistSandboxSessions = false)
            SbxExposure.of(disabled, project)
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                SbxExposure.of(
                    disabled,
                    project,
                    activeStore = SbxCli.persistSandboxMount(spec.name),
                )
            }
        }
        SbxExposure.of(
            spec.copy(extraMounts = listOf(SbxExtraMount("./docs", "$guest-backup"))),
            project,
        )
    }

    @Test
    fun namedStoresRequireReviewAndCannotBeOverlappedByProjectMounts() {
        val project = temp.newFolder("named").toPath().toRealPath().toString()
        val spec = base(project).copy(name = "legacy-name")
        val path = SbxCli.sandboxPersistDataHome(spec.name)
        val exposure = SbxExposure.of(spec, project)
        assertTrue(exposure.reviewMessage().contains(path))
        assertNotEquals(
            exposure.fingerprint,
            SbxExposure.of(spec.copy(name = "other-name"), project).fingerprint,
        )
        assertTrue(SbxExposure.of(spec.copy(persistSandboxSessions = false), project).isEmpty)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            SbxExposure.of(spec.copy(extraMounts = listOf(SbxExtraMount("./docs", path))), project)
        }
    }

    @Test
    fun incompleteStoreOrInvalidDestinationBlocksRecreation() {
        val project = temp.newFolder("project").toPath().toRealPath().toString()
        val store = temp.newFolder("store").toPath().toRealPath()
        val active = SbxExtraMount(store.toString(), SbxCli.persistSandboxGuestPath())
        val spec = base(project)
        fun checkStore() = SbxExposure.of(spec, project, activeStore = active)
        checkStore()
        val marker = Files.createDirectory(store.resolve(".ocwp-copy-pending"))
        val error =
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { checkStore() }
        assertTrue(error.message.orEmpty().contains(".ocwp-copy-pending"))
        Files.delete(marker)
        Files.delete(store)
        Files.writeString(store, "not a directory")
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { checkStore() }
    }

    @Test
    fun inventoryRechecksTheRealPathOfOtherBindsIncludingMissingDescendants() {
        val shared = temp.newFolder("config").toPath().toRealPath()
        val other = temp.newFolder("other").toPath().toRealPath()
        val alias = other.resolveSibling("link")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(alias, other) }.isSuccess,
        )
        val binds = listOf("$shared:ro", "$alias/commands")
        assertTrue(SbxCli.hasReadOnlyWorkspace(binds, shared.toString()))
        Files.delete(alias)
        Files.createSymbolicLink(alias, shared)
        assertFalse(SbxCli.hasReadOnlyWorkspace(binds, shared.toString()))
        Files.delete(alias)
    }

    @Test
    fun retargetingAnAliasChangesTheGrantEvenWithAnUnchangedMountList() {
        val project = temp.newFolder("project").toPath().toRealPath()
        val inside = Files.createDirectory(project.resolve("inside"))
        val first = temp.newFolder("first").toPath().toRealPath()
        val second = temp.newFolder("second").toPath().toRealPath()
        val alias = project.resolve("link")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(alias, inside) }.isSuccess,
        )
        val spec =
            base(project.toString()).copy(extraMounts = listOf(SbxExtraMount("./link", "/work")))
        fun exposure() = SbxExposure.of(spec, project.toString())
        try {
            assertTrue(exposure().isEmpty)
            Files.delete(alias)
            Files.createSymbolicLink(alias, first)
            val granted = exposure()
            assertTrue(granted.items.single().contains(SbxCli.posixPath(first.toString())))
            val nested = spec.copy(extraMounts = listOf(SbxExtraMount("./link/optional", "/work")))
            assertTrue(
                SbxExposure.of(nested, project.toString())
                    .items
                    .single()
                    .contains(SbxCli.posixPath(first.resolve("optional").toString())),
            )
            Files.delete(alias)
            Files.createSymbolicLink(alias, second)
            assertNotEquals(granted.fingerprint, exposure().fingerprint)
            val shared = spec.copy(extraMounts = emptyList(), shareHostOpencodeConfig = true)
            // Even when it resolves outside, a config bind in the writable project is ambiguous.
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                SbxExposure.of(shared, project.toString(), hostConfigDir = alias)
            }
            val config = temp.root.toPath().toRealPath().resolve("opencode")
            Files.createSymbolicLink(config, second)
            fun configGrant() = SbxExposure.of(shared, project.toString(), hostConfigDir = config)
            val before = configGrant()
            Files.delete(config)
            Files.createSymbolicLink(config, first)
            assertNotEquals(before.fingerprint, configGrant().fingerprint)
            Files.delete(config)
            Files.delete(second)
            org.junit.Assert.assertThrows(java.io.IOException::class.java) { exposure() }
        } finally {
            Files.deleteIfExists(alias)
        }
    }

    @Test
    fun editingALocalKitChangesTheFingerprint() {
        val project = temp.newFolder("project").toPath().toRealPath()
        val kit = Files.createDirectories(project.resolve("kit"))
        Files.writeString(kit.resolve("spec.yaml"), "kind: mixin\n")
        val spec = base(project.toString()).copy(kits = listOf("./kit"))
        val before = SbxExposure.of(spec, project.toString()).fingerprint
        Files.writeString(
            kit.resolve("spec.yaml"),
            "kind: mixin\npermissions:\n  network:\n    allow: [\"*\"]\n",
        )
        assertNotEquals(before, SbxExposure.of(spec, project.toString()).fingerprint)
    }

    private fun base(project: String) =
        SbxLaunchSpec.defaults(project, hostPort = OpenCodeSettingsState().hostPortOrNull())

    @Test
    fun deepAndLateFilesAreIncluded() {
        val project = temp.newFolder("deep").toPath()
        val kit = Files.createDirectories(project.resolve("kit/a/b/c/d/e"))
        Files.writeString(project.resolve("kit/spec.yaml"), "kind: mixin\n")
        repeat(260) { Files.writeString(kit.resolve("file$it"), "initial") }
        val spec = base(project.toString()).copy(kits = listOf("./kit"))
        val before = SbxExposure.of(spec, project.toString()).fingerprint
        Files.writeString(kit.resolve("zz-last"), "new grant")
        assertNotEquals(before, SbxExposure.of(spec, project.toString()).fingerprint)
    }

    @Test
    fun missingInputsAndExceededBudgetsFailInsteadOfProducingConsent() {
        val project = temp.newFolder("limits").toPath()
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            SbxExposure.localKitDigest("./missing", project.toString(), "")
        }
        val kit = Files.createDirectories(project.resolve("kit"))
        Files.writeString(kit.resolve("spec.yaml"), "12345")
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            SbxExposure.localKitDigest("./kit", project.toString(), "", maxEntries = 1)
        }
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            SbxExposure.localKitDigest("./kit", project.toString(), "", maxBytes = 4)
        }
    }

    @Test
    fun linkedDirectoryContentsAreIncludedAndBrokenLinksFail() {
        val project = temp.newFolder("links").toPath()
        val kit = Files.createDirectories(project.resolve("kit"))
        Files.writeString(kit.resolve("spec.yaml"), "kind: mixin\n")
        val target = temp.newFolder("target").toPath()
        val file = Files.writeString(target.resolve("setup.sh"), "before")
        try {
            Files.createSymbolicLink(kit.resolve("linked"), target)
        } catch (error: Exception) {
            org.junit.Assume.assumeNoException("Symlinks unavailable", error)
        }
        val spec = base(project.toString()).copy(kits = listOf("./kit"))
        val before = SbxExposure.of(spec, project.toString()).fingerprint
        Files.writeString(file, "after")
        assertNotEquals(before, SbxExposure.of(spec, project.toString()).fingerprint)
        Files.delete(file)
        Files.delete(target)
        org.junit.Assert.assertThrows(java.io.IOException::class.java) {
            SbxExposure.of(spec, project.toString())
        }
    }
}
