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
