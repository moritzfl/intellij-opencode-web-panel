package de.moritzf.opencodewebpanel.server

import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun writeStampedSpec(directory: String, option: String): Path {
    val path = SbxLaunchSpec.projectSpecPath(directory)
    Files.createDirectories(path.parent)
    Files.writeString(path, "canonicalDirectory: ./\n$option\n")
    return Files.setLastModifiedTime(path, FileTime.fromMillis(1_700_000_000_000))
}

/** An external editor or checkout can preserve both attributes used by a metadata cache. */
internal fun Path.editPreservingStamp(before: String, after: String) {
    val modified = Files.getLastModifiedTime(this)
    val size = Files.size(this)
    val original = Files.readString(this)
    check(before in original && before != after)
    Files.writeString(this, original.replaceFirst(before, after))
    Files.setLastModifiedTime(this, modified)
    assertEquals(size, Files.size(this))
    assertEquals(modified, Files.getLastModifiedTime(this))
}

class SbxLaunchSpecTest {

    @Test
    fun yamlRoundTripPreservesMountsKitsAndFlags() {
        val spec =
            SbxLaunchSpec(
                canonicalDirectory = "/tmp/project",
                name = SbxCli.sandboxName("/tmp/project"),
                memory = "8g",
                cpus = "4",
                kits = listOf("./my-kit", "docker.io/sbx/playwright-kit:latest"),
                extraMounts = listOf(SbxExtraMount("~/docs", "/home/agent/docs")),
                shareHostOpencodeConfig = true,
                openCodeVersion = SbxOpenCodeVersion.V2,
                enableIntellijMcp = false,
                useSandbox = true,
                hostPort = 4096,
                workingDirectory = "./app",
            )
        val parsed = SbxLaunchSpec.parseYaml(spec.toYaml())
        assertEquals(spec, parsed)
        assertEquals(
            java.nio.file.Path.of("/tmp/project").resolve("app").toString(),
            parsed!!.workingDirectoryPath().normalize().toString(),
        )
        val ignoredLegacy =
            SbxLaunchSpec.parseYaml(
                """
                schemaVersion: 1
                canonicalDirectory: /tmp/project
                name: ide-ocwp-test
                setupCommands:
                  - apt-get install -y jq
                networkAllows:
                  - api.example.com:443
                """
                    .trimIndent(),
            )
        assertNotNull(ignoredLegacy)
        assertEquals("/tmp/project", ignoredLegacy!!.canonicalDirectory)
        assertTrue(ignoredLegacy.kits.isEmpty())
    }

    @Test
    fun sandboxIdentityAndQuotedPathsKeepSignificantWhitespace() {
        org.junit.Assume.assumeFalse(com.intellij.openapi.util.SystemInfo.isWindows)
        val directory = "/example/work "
        val spec =
            SbxLaunchSpec.defaults(directory)
                .copy(
                    workingDirectory = "./app ",
                    extraMounts = listOf(SbxExtraMount("./docs ", "/home/agent/docs ")),
                )
        assertEquals(directory, spec.canonicalDirectory)
        assertEquals(SbxCli.sandboxName(directory), spec.name)
        assertEquals(spec, SbxLaunchSpec.parseYaml(spec.toYaml()))
        assertEquals(directory, SbxCli.guestBindPath(directory))
        val store = SbxSandboxRecordStore()
        store.records[directory] =
            SbxSandboxRecordBean().apply {
                sandboxId = "fixture"
                name = spec.name
                workspace = directory
            }
        val restored = SbxSandboxRecordStore().apply { loadState(store.getState()) }
        assertEquals("fixture", restored.recordFor(directory)?.sandboxId)
        assertNull(restored.recordFor(directory.trimEnd()))
    }

    @Test
    fun fromSettingsUsesSandboxNameAndIgnoresHiddenLegacyAppDefaults() {
        val settings =
            OpenCodeSettingsState().apply {
                sbxMemory = "8g"
                sbxCpus = "4"
                sbxExtraKits = "./kit\n# skip"
                sbxExtraWorkspaces = "~/docs | /home/agent/docs"
                sbxShareHostOpencodeConfig = true
                sbxEnableIntellijMcp = true
                runtimeMode =
                    de.moritzf.opencodewebpanel.configuration.OpenCodeRuntimeMode.DOCKER_SANDBOX
                        .name
            }
        val spec = SbxLaunchSpec.defaults("/tmp/project", hostPort = settings.hostPortOrNull())
        assertEquals(SbxCli.sandboxName("/tmp/project"), spec.name)
        assertEquals(SbxCli.DEFAULT_MEMORY, spec.memory)
        assertEquals(emptyList<String>(), spec.kits)
        assertEquals(emptyList<SbxExtraMount>(), spec.extraMounts)
        assertFalse(spec.enableIntellijMcp)
        assertFalse(spec.shareHostOpencodeConfig)
        assertFalse("A project without a spec runs the Host CLI", spec.useSandbox)
        assertEquals(SbxOpenCodeVersion.V1, spec.openCodeVersion)
        assertEquals(
            SbxOpenCodeVersion.V1,
            SbxLaunchSpec.parseYaml("schemaVersion: 1\ncanonicalDirectory: /tmp/p\n")!!
                .openCodeVersion,
        )
        assertEquals(
            SbxOpenCodeVersion.V2,
            SbxLaunchSpec.parseYaml(
                    "schemaVersion: 1\ncanonicalDirectory: /tmp/p\ninstallOpenCodeV2: true\n",
                )!!
                .openCodeVersion,
        )
        assertEquals(
            SbxOpenCodeVersion.V2,
            SbxLaunchSpec.parseYaml(
                    "schemaVersion: 1\ncanonicalDirectory: /tmp/p\nopenCodeVersion: 2.x\n",
                )!!
                .openCodeVersion,
        )
        assertEquals(
            SbxOpenCodeVersion.V1,
            SbxLaunchSpec.parseYaml(
                    "schemaVersion: 1\ncanonicalDirectory: /tmp/p\nopenCodeVersion: 1.x\ninstallOpenCodeV2: true\n",
                )!!
                .openCodeVersion,
        )
        assertTrue(spec.protectSandboxFiles)
        assertTrue(spec.persistSandboxSessions)
        assertTrue(
            SbxLaunchSpec.parseYaml("schemaVersion: 1\ncanonicalDirectory: /tmp/p\n")!!
                .protectSandboxFiles,
        )
        assertFalse(
            SbxLaunchSpec.parseYaml(
                    "schemaVersion: 1\ncanonicalDirectory: /tmp/p\nprotectSandboxFiles: false\n",
                )!!
                .protectSandboxFiles,
        )
    }

    @Test
    fun persistWritesProjectSpecAndSingleLauncherAndRemovesOldHelpers() {
        val root = Files.createTempDirectory("opencode-sbx-spec")
        val control = Files.createDirectories(SbxLaunchSpec.projectControlDir(root.toString()))
        val obsolete =
            listOf(
                "opencode-sbx-install-v2.sh",
                "opencode-sbx-version-v2.sh",
                "opencode-sbx-config-v2.json",
                SbxLaunchSpec.PROJECT_LAUNCHER_WINDOWS,
            )
        obsolete.forEach { Files.writeString(control.resolve(it), "old generated helper") }
        val settings = OpenCodeSettingsState().apply { sbxMemory = "8g" }
        val path =
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(root.toRealPath().toString(), settings.hostPortOrNull()),
            )
        assertNotNull(path)
        assertTrue(Files.isSameFile(SbxLaunchSpec.projectSpecPath(root.toString()), path!!))
        val text = Files.readString(path)
        assertTrue("Hidden legacy app defaults no longer seed specs", text.contains("memory: 4g"))
        assertEquals("*.sh text eol=lf\n", Files.readString(control.resolve(".gitattributes")))
        assertTrue(text.contains("canonicalDirectory: ./\n"))
        assertTrue(Files.isRegularFile(control.resolve(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX)))
        Files.list(control).use { files ->
            assertEquals(
                listOf(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX),
                files.map { it.fileName.toString() }.filter { it.endsWith(".sh") }.toList(),
            )
        }
        obsolete.forEach { assertFalse(Files.exists(control.resolve(it))) }
        val launcher = Files.readString(control.resolve(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX))
        assertFalse("Docker's kits supply OpenCode", launcher.contains("opencode.ai/v2/install"))
        assertTrue(launcher.contains("V1_KIT=\"${SbxCli.V1_KIT}\""))
        assertTrue(launcher.contains("V2_AGENT=\"${SbxCli.AGENT}\""))
        assertTrue(
            launcher.contains("MINIMUM_SBX_VERSION=\"${SbxCli.MINIMUM_SBX_VERSION}\""),
        )
        assertTrue(launcher.contains("--cli"))
        assertTrue(launcher.contains("--web"))
        assertTrue(launcher.contains("--acp"))
        val parsed = SbxLaunchSpec.parseYaml(text)
        assertEquals("4g", parsed?.memory)
        assertEquals(SbxCli.sandboxName(root.toRealPath().toString()), parsed?.name)
    }

    @Test
    fun startupPreservesEveryProjectSetting() {
        val root = Files.createTempDirectory("opencode-project-settings").toRealPath()
        try {
            val settings = OpenCodeSettingsState()
            val expected =
                SbxLaunchSpec.defaults(root.toString(), hostPort = settings.hostPortOrNull())
                    .copy(
                        useSandbox = true,
                        memory = "8g",
                        cpus = "4",
                        kits = listOf("./opencode-network-kit", "docker.io/example/kit:v1"),
                        extraMounts = listOf(SbxExtraMount("~/docs", "/home/agent/docs")),
                        shareHostOpencodeConfig = true,
                        enableIntellijMcp = false,
                        hostPort = 49123,
                    )
            assertNotNull(SbxLaunchSpec.persist(expected))
            assertEquals(expected, SbxLaunchSpec.load(root.toString()))
            repeat(2) {
                assertNotNull(SbxLaunchSpec.refreshLaunchers(expected))
                assertEquals(expected, SbxLaunchSpec.load(root.toString()))
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun copiedProjectSpecResolvesAgainstNewCheckout() {
        val root = Files.createTempDirectory("opencode-clones")
        try {
            val first = Files.createDirectory(root.resolve("first")).toRealPath()
            val second = Files.createDirectory(root.resolve("second")).toRealPath()
            val settings = OpenCodeSettingsState()
            val expected =
                SbxLaunchSpec.defaults(first.toString(), hostPort = settings.hostPortOrNull())
                    .copy(useSandbox = false)
            val path = SbxLaunchSpec.persist(expected)!!
            Files.createDirectories(SbxLaunchSpec.projectControlDir(second.toString()))
            Files.copy(path, SbxLaunchSpec.projectSpecPath(second.toString()))
            val loaded = SbxLaunchSpec.load(second.toString())!!
            assertEquals(second.toString(), loaded.canonicalDirectory)
            assertEquals(SbxCli.sandboxName(second.toString()), loaded.name)
            assertNotNull(SbxLaunchSpec.refreshLaunchers(loaded))
            assertEquals(loaded, SbxLaunchSpec.load(second.toString()))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun startupDoesNotOverwriteUnsupportedOrMalformedProjectSpec() {
        val root = Files.createTempDirectory("opencode-invalid-spec")
        try {
            for (yaml in listOf("not a spec", "schemaVersion: 999\ncanonicalDirectory: ./\n")) {
                val path = SbxLaunchSpec.projectSpecPath(root.toString())
                Files.createDirectories(path.parent)
                Files.writeString(path, yaml)
                assertNull(SbxLaunchSpec.refreshLaunchers(SbxLaunchSpec.defaults(root.toString())))
                assertEquals(yaml, Files.readString(path))
                val inspection = SbxLaunchSpec.inspect(root.toString())
                assertTrue(inspection is SbxLaunchSpecInspection.Invalid)
                assertTrue(
                    "Invalid spec must not fall back to Host CLI",
                    SbxLaunchSpec.usesSandbox(root.toString()),
                )
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun unsafeSandboxNamesMakeTheSpecInvalid() {
        for (name in listOf("../../../../x", "a/b", "default", ".hidden", "ünicode")) {
            val yaml = "schemaVersion: 1\ncanonicalDirectory: /tmp/project\nname: \"$name\"\n"
            assertNull(name, SbxLaunchSpec.parseYaml(yaml))
        }
        assertEquals(
            "ide-ocwp-test",
            SbxLaunchSpec.parseYaml("canonicalDirectory: /tmp/p\nname: ide-ocwp-test\n")?.name,
        )
        assertThrows(IllegalArgumentException::class.java) { SbxLaunchSpec.specPath("../x") }
        assertThrows(IllegalArgumentException::class.java) { SbxCli.sandboxPersistDataHome("../x") }
        assertThrows(IllegalArgumentException::class.java) {
            SbxCli.legacyGuestOpenCodeDataHome("../x")
        }
    }

    @Test
    fun strictParserRejectsInputOutsideTheWrittenSubset() {
        val base = "canonicalDirectory: ./\n"
        val invalid =
            listOf(
                "<<<<<<< HEAD\n$base",
                "$base\tmemory: 4g\n",
                "$base  memory: 4g\n",
                "${base}memory: 4gb\n",
                "${base}cpus: 64\n",
                "${base}protectSandboxFiles: yes\n",
                "${base}openCodeVersion: 3.x\n",
                "${base}hostPort: 70000\n",
                "${base}memory: 4g\nmemory: 8g\n",
                "${base}extraMounts: [{host: /x}]\n",
                "${base}extraMounts:\n  - sandbox: /home/agent/x\n",
                "${base}extraMounts:\n  - host: /x\n    mode: rw\n",
                "${base}kits: ./a\n",
                "${base}name: |\n  multi\n",
                "memory: 4g\n",
            )
        for (yaml in invalid) {
            val result = SbxLaunchSpec.parseYamlResult(yaml)
            assertNull(yaml, result.spec)
            assertNotNull(yaml, result.error)
        }
        val legacy =
            SbxLaunchSpec.parseYaml(
                "${base}unknownFutureKey: 1\nsetupCommands:\n  - apt-get install -y jq\n",
            )
        assertNotNull("Unknown scalar keys and legacy lists stay readable", legacy)
        assertEquals(
            "8g",
            SbxLaunchSpec.parseYaml("${base}memory: 8G\nprotectSandboxFiles: False\n")!!.memory,
        )
    }

    @Test
    fun openCodeImagePinsDockersOpenCode2Image() {
        val base = "canonicalDirectory: ./\nopenCodeVersion: 2.x\n"
        val digest = "sha256:" + "a".repeat(64)
        assertNull(SbxLaunchSpec.parseYaml(base)!!.openCodeImage)
        assertNull(
            "latest is the default, not a pin",
            SbxLaunchSpec.parseYaml("${base}openCodeImage: latest\n")!!.openCodeImage,
        )
        assertEquals(
            "2.2.7",
            SbxLaunchSpec.parseYaml("${base}openCodeImage: '2.2.7'\n")!!.openCodeImage,
        )
        assertEquals(
            digest,
            SbxLaunchSpec.parseYaml("${base}openCodeImage: $digest\n")!!.openCodeImage,
        )
        val pinned = SbxLaunchSpec.parseYaml("${base}openCodeImage: 2.2.7\n")!!
        assertEquals(pinned, SbxLaunchSpec.parseYaml(pinned.toYaml()))
        assertFalse(
            "An unpinned spec writes no key",
            pinned.copy(openCodeImage = null).toYaml().contains("openCodeImage"),
        )
        for ((yaml, reason) in
            listOf(
                "canonicalDirectory: ./\nopenCodeImage: 2.2.7\n" to "only to openCodeVersion 2.x",
                "${base}openCodeImage: 1.18.31\n" to "not an OpenCode 2 image",
                "${base}openCodeImage: 3.0.0\n" to "not an OpenCode 2 image",
                "${base}openCodeImage: two words\n" to "Docker tag",
                "${base}openCodeImage: sha256:abc\n" to "Docker tag",
                "${base}openCodeImage:\n  - 2.2.7\n" to "plain value",
            )) {
            val result = SbxLaunchSpec.parseYamlResult(yaml)
            assertNull(yaml, result.spec)
            assertTrue("$yaml -> ${result.error}", result.error!!.contains(reason))
        }
    }

    @Test
    fun applyAddsAndRemovesTheImagePin() {
        val root = Files.createTempDirectory("opencode-sbx-image")
        try {
            val path = SbxLaunchSpec.projectSpecPath(root.toString())
            Files.createDirectories(path.parent)
            Files.writeString(path, "# keep\ncanonicalDirectory: ./\nopenCodeVersion: 2.x\n")
            val loaded = SbxLaunchSpec.load(root.toString())!!
            assertNotNull(SbxLaunchSpec.persist(loaded.copy(openCodeImage = "2.2.7")))
            assertTrue(Files.readString(path).contains("openCodeImage: 2.2.7\n"))
            assertNotNull(SbxLaunchSpec.persist(loaded))
            val unpinned = Files.readString(path)
            assertFalse(unpinned, unpinned.contains("openCodeImage"))
            assertTrue(unpinned.startsWith("# keep\n"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun readOnlyMountsRoundTripAndAcceptTheSbxSuffix() {
        val spec =
            SbxLaunchSpec.defaults(
                    "/tmp/project",
                    hostPort = OpenCodeSettingsState().hostPortOrNull(),
                )
                .copy(
                    extraMounts =
                        listOf(
                            SbxExtraMount("/data", "/data", readOnly = true),
                            SbxExtraMount("/rw", "/home/agent/rw"),
                        ),
                )
        assertEquals(spec, SbxLaunchSpec.parseYaml(spec.toYaml()))
        val suffix =
            SbxLaunchSpec.parseYaml(
                "canonicalDirectory: ./\nextraMounts:\n  - sandbox: /home/agent/d\n    host: /data:ro\n",
            )
        assertEquals(
            listOf(SbxExtraMount("/data", "/home/agent/d", readOnly = true)),
            suffix!!.extraMounts,
        )
    }

    @Test
    fun applyKeepsCommentsUnknownKeysAndUnchangedValues() {
        val root = Files.createTempDirectory("opencode-sbx-merge")
        try {
            val path = SbxLaunchSpec.projectSpecPath(root.toString())
            Files.createDirectories(path.parent)
            Files.writeString(
                path,
                """
                # Team sandbox. Ask #infra before adding mounts.
                schemaVersion: 1
                canonicalDirectory: ./
                memory: '8g' # builds need it
                cpus: "2"
                # Kits we rely on:
                kits:
                  - ./opencode-sbx/opencode-network-kit # network allowances
                futureOption: keep-me
                openCodeVersion: 2.x
                """
                    .trimIndent() + "\n",
            )
            val loaded = SbxLaunchSpec.load(root.toString())!!
            assertNotNull(SbxLaunchSpec.persist(loaded.copy(cpus = "4", hostPort = 49200)))
            val text = Files.readString(path)
            assertTrue(text.contains("openCodeVersion: 2.x\n"))
            assertFalse(text.contains("openCodeVersion: 1.x"))
            assertTrue(text.startsWith("# Team sandbox. Ask #infra before adding mounts.\n"))
            assertTrue(text.contains("memory: '8g' # builds need it\n"))
            assertTrue(text, text.contains("cpus: 4\n"))
            assertTrue(
                text.contains(
                    "# Kits we rely on:\nkits:\n  - ./opencode-sbx/opencode-network-kit # network allowances\n",
                ),
            )
            assertTrue(text.contains("futureOption: keep-me\n"))
            assertTrue(text.contains("hostPort: 49200\n"))
            assertEquals(
                loaded.copy(cpus = "4", hostPort = 49200),
                SbxLaunchSpec.load(root.toString()),
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun unquoteHandlesSingleQuotedApostrophes() {
        assertEquals("./O'Brien", SbxLaunchSpec.unquote("'./O''Brien'"))
        assertEquals("./O''Brien", SbxLaunchSpec.unquote("\"./O''Brien\""))
    }

    @Test
    fun yamlPreservesHashesInKitRefsAndMountPaths() {
        val expected =
            SbxLaunchSpec.defaults(
                    "/tmp/project",
                    hostPort = OpenCodeSettingsState().hostPortOrNull(),
                )
                .copy(
                    kits =
                        listOf(
                            "git+https://github.com/team/kits.git#ref=v1&dir=network",
                            "./kit #1",
                        ),
                    extraMounts = listOf(SbxExtraMount("~/docs #1", "/home/agent/docs #1")),
                )
        assertEquals(expected, SbxLaunchSpec.parseYaml(expected.toYaml()))
    }

    @Test
    fun onlyAnExplicitProjectFlagEnablesIntellijMcp() {
        val yaml = "schemaVersion: 1\ncanonicalDirectory: /tmp/p\nuseSandbox: true\n"
        assertFalse(checkNotNull(SbxLaunchSpec.parseYaml(yaml)).enableIntellijMcp)
        for (enabled in listOf(false, true)) {
            val spec = checkNotNull(SbxLaunchSpec.parseYaml(yaml + "enableIntellijMcp: $enabled\n"))
            assertEquals(enabled, spec.enableIntellijMcp)
            assertEquals(spec, SbxLaunchSpec.parseYaml(spec.toYaml()))
        }
    }

    @Test
    fun loadReadsLegacyProjectSpecName() {
        val root = Files.createTempDirectory("opencode-sbx-spec")
        val yaml =
            """
            schemaVersion: 1
            canonicalDirectory: ${root.toRealPath()}
            name: ide-ocwp-test
            memory: 4g
            cpus: "2"
            kits: []
            extraMounts: []
            shareHostOpencodeConfig: false
            enableIntellijMcp: true
            protectSandboxFiles: true
            persistSandboxSessions: true
            useSandbox: true
        """
                .trimIndent()
        Files.writeString(root.resolve(SbxLaunchSpec.LEGACY_PROJECT_SPEC_NAME), yaml)
        val loaded = SbxLaunchSpec.load(root.toString())
        assertNotNull(loaded)
        assertEquals("ide-ocwp-test", loaded!!.name)
        assertTrue(loaded.useSandbox)
        assertTrue(loaded.enableIntellijMcp)
        val migrated = checkNotNull(SbxLaunchSpec.refreshLaunchers(loaded))
        assertEquals(loaded, SbxLaunchSpec.load(root.toString()))
        assertFalse(Files.exists(root.resolve(SbxLaunchSpec.LEGACY_PROJECT_SPEC_NAME)))
        assertEquals(migrated, SbxLaunchSpec.refreshLaunchers(loaded))
        val edited = loaded.copy(hostPort = 49123)
        assertEquals(migrated, SbxLaunchSpec.persist(edited))
        assertEquals(edited, SbxLaunchSpec.load(root.toString()))
    }

    @Test
    fun unnamedAbsoluteSpecDerivesItsIdentityFromTheResolvedWorkspace() {
        val root = Files.createTempDirectory("opencode-sbx-absolute").toRealPath()
        try {
            val path = root.resolve(SbxLaunchSpec.PROJECT_SPEC_NAME)
            for (name in listOf("", "name: ''\n")) {
                Files.writeString(path, "canonicalDirectory: '$root/.'\n$name")
                val loaded = SbxLaunchSpec.load(root.toString())!!
                assertEquals(SbxCli.sandboxName(root.toString()), loaded.name)
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun nestedSpecDotSlashResolvesToProjectNotControlDir() {
        val root = Files.createTempDirectory("opencode-sbx-nested").toRealPath()
        try {
            val path = SbxLaunchSpec.projectSpecPath(root.toString())
            Files.createDirectories(path.parent)
            Files.writeString(
                path,
                """
                schemaVersion: 1
                canonicalDirectory: ./
                name: stale-clone-name
                """
                    .trimIndent() + "\n",
            )
            val loaded = SbxLaunchSpec.load(root.toString())!!
            assertEquals(root.toString(), loaded.canonicalDirectory)
            assertEquals(SbxCli.sandboxName(root.toString()), loaded.name)
            assertEquals(root, SbxLaunchSpec.workspaceBaseForSpec(path))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun nestedOpenCodeDirectoryLoadsWithinTheMountedWorkspace() {
        val root = Files.createTempDirectory("opencode-sbx-working-dir").toRealPath()
        try {
            val workdir = Files.createDirectory(root.resolve("app")).toRealPath()
            val spec =
                SbxLaunchSpec.defaults(
                        root.toString(),
                        hostPort = OpenCodeSettingsState().hostPortOrNull(),
                    )
                    .copy(
                        useSandbox = true,
                        workingDirectory = "./app",
                    )
            assertNotNull(SbxLaunchSpec.persist(spec))
            val loaded = SbxLaunchSpec.load(root.toString())!!
            assertEquals(root.toString(), loaded.canonicalDirectory)
            assertEquals(workdir, loaded.workingDirectoryPath().normalize())
            val projectSettings =
                de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState()
            assertEquals(
                workdir,
                OpenCodeHostPaths.configuredWorkspace(
                        projectSettings.effectiveProjectDirectory(root.toString()),
                    )
                    ?.directory,
            )
            assertEquals(
                root.toString(),
                projectSettings.effectiveProjectDirectory(root.toString()),
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun guestCodePathAndQualifiedClassResolveInsideHostIdeSubdirectory() {
        val root = Files.createTempDirectory("ocwp-sample-repo").toRealPath()
        try {
            val source = "package org.example;\nclass SampleWidget {\n    void render() {}\n}\n"
            val file =
                Files.writeString(
                        Files.createDirectories(root.resolve("app/src/org/example"))
                            .resolve("SampleWidget.java"),
                        source,
                    )
                    .toRealPath()
            val spec =
                SbxLaunchSpec.defaults(
                        root.toString(),
                        hostPort = OpenCodeSettingsState().hostPortOrNull(),
                    )
                    .copy(
                        useSandbox = true,
                        workingDirectory = "./app",
                    )
            assertNotNull(SbxLaunchSpec.persist(spec))
            val workdir = root.resolve("app")
            val prefixes = SbxCli.guestToHostPathMappings(root.toString())
            val guestPath = SbxCli.guestBindPath(file.toString())
            val fileRef = OpenCodeServerProtocol.parseCodeReference("$guestPath:3")!!
            assertEquals(guestPath, fileRef.path)
            assertEquals(2, fileRef.line)
            val target =
                OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "$guestPath:3",
                    listOf(workdir.toString()),
                    guestToHostPrefixes = prefixes,
                )
            assertEquals(file, target?.path)
            assertEquals(2, target?.line)

            val member =
                OpenCodeServerProtocol.parseCodeReference("org.example.SampleWidget.render()")!!
            assertEquals("SampleWidget", member.fileName)
            assertEquals("render", member.memberName)
            assertEquals(
                file.toString(),
                OpenCodeServerProtocol.pickDistinctPath(listOf(file.toString()), member.path),
            )
            assertEquals(2, OpenCodeServerProtocol.findMemberLineIndex(source, member.memberName!!))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun workspaceReadsTheCurrentDirectoryAndRejectsAnInvalidEditWithTheSameStamp() {
        val root = Files.createTempDirectory("opencode-sbx-edit").toRealPath()
        try {
            val app = Files.createDirectory(root.resolve("app"))
            val lib = Files.createDirectory(root.resolve("lib"))
            val directory = root.toString()
            val path = writeStampedSpec(directory, "workingDirectory: ./app")
            fun current() = OpenCodeHostPaths.configuredWorkspace(directory)
            assertEquals(app, current()?.directory)
            val original = checkNotNull(SbxLaunchSpec.load(directory))
            path.editPreservingStamp("./app", "./lib")
            assertEquals(lib, current()?.directory)
            assertNull(SbxLaunchSpec.refreshLaunchers(original))
            path.editPreservingStamp("./lib", "../xx")
            assertNull(current())
            assertNull(SbxLaunchSpec.refreshLaunchers(original))
            Files.delete(path)
            assertNull(SbxLaunchSpec.refreshLaunchers(original))
            assertFalse(Files.exists(path))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun anUnreadableProjectSpecCannotFallThroughToALegacySpecOrTheHost() {
        val root = Files.createTempDirectory("opencode-sbx-unreadable").toRealPath()
        try {
            val directory = root.toString()
            val path = Files.createDirectories(SbxLaunchSpec.projectSpecPath(directory))
            Files.writeString(
                root.resolve(SbxLaunchSpec.PROJECT_SPEC_NAME),
                "canonicalDirectory: ./\nuseSandbox: false\n",
            )
            val error = SbxLaunchSpec.inspect(directory) as SbxLaunchSpecInspection.Invalid
            assertEquals(path, error.path)
            assertTrue(SbxLaunchSpec.usesSandbox(directory))
            assertNull(OpenCodeHostPaths.configuredWorkspace(directory))
            assertNull(SbxLaunchSpec.refreshLaunchers(SbxLaunchSpec.defaults(directory)))
            assertNull(SbxLaunchSpec.hostPortArgument(directory, "49123"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun oversizedSpecsCannotSwitchRuntimesOrBeReplacedByApply() {
        val root = Files.createTempDirectory("opencode-sbx-large").toRealPath()
        try {
            val directory = root.toString()
            val path = SbxLaunchSpec.projectSpecPath(directory)
            Files.createDirectories(path.parent)
            val text = "canonicalDirectory: ./\nuseSandbox: false\n#".padEnd(1024 * 1024, 'x')
            Files.writeString(path, text)
            val spec = checkNotNull(SbxLaunchSpec.load(directory))
            assertFalse(spec.useSandbox)
            // Keeping the existing comments and adding the new keys would exceed the limit.
            assertNull(SbxLaunchSpec.persist(spec.copy(hostPort = 49123)))
            assertEquals(text, Files.readString(path))
            assertFalse(Files.exists(path.resolveSibling(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX)))

            val oversized = text.dropLast(1) + "ü"
            Files.writeString(path, oversized)
            val invalid = SbxLaunchSpec.inspect(directory) as SbxLaunchSpecInspection.Invalid
            assertTrue(invalid.reason.contains("1 MiB"))
            assertNull(invalid.revision)
            assertNull(SbxLaunchSpec.hostPortArgument(directory, "49123"))
            assertNull(SbxLaunchSpec.persist(spec, invalid))
            assertEquals(oversized, Files.readString(path))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun aFolderReplacingAnAliasHasItsOwnSettingsAndWorkingDirectory() {
        val parent = Files.createTempDirectory("ocwp-reused-directory").toRealPath()
        try {
            val old = Files.createDirectory(parent.resolve("old"))
            val selected = parent.resolve("selected")
            org.junit.Assume.assumeTrue(
                runCatching { Files.createSymbolicLink(selected, old) }.isSuccess,
            )
            val path = selected.toString()
            writeStampedSpec(old.toString(), "useSandbox: true\nhostPort: 42001")
            assertEquals(old.toString(), OpenCodeServerProtocol.canonicalOpenCodeDirectory(path))
            assertEquals(42001, SbxLaunchSpec.load(path)?.hostPort)
            Files.delete(selected)
            Files.createDirectory(selected)
            writeStampedSpec(path, "useSandbox: false\nhostPort: 42002")
            val actual = checkNotNull(SbxLaunchSpecSnapshot.read(path))
            assertEquals(path, actual.directory)
            assertEquals(path, actual.spec?.canonicalDirectory)
            assertEquals(42002, actual.spec?.hostPort)
            val workspace = checkNotNull(OpenCodeHostPaths.configuredWorkspace(path))
            assertEquals(selected, workspace.directory)
            assertNull(workspace.sandbox)
            assertEquals(path, OpenCodeServerProtocol.canonicalOpenCodeDirectory(path))
            assertEquals(42002, SbxLaunchSpec.load(path)?.hostPort)
        } finally {
            Files.walk(parent).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
            }
        }
    }

    @Test
    fun aPreviouslyEmptyWorkspaceCannotWriteItsFirstSpecThroughAReplacementLink() {
        val parent = Files.createTempDirectory("ocwp-replaced-workspace").toRealPath()
        try {
            val root = Files.createDirectory(parent.resolve("original"))
            val other = Files.createDirectory(parent.resolve("other"))
            val saved = checkNotNull(SbxLaunchSpecSnapshot.read(root.toString()))
            val proposed = SbxLaunchSpec.defaults(saved.directory)
            Files.delete(root)
            org.junit.Assume.assumeTrue(
                runCatching { Files.createSymbolicLink(root, other) }.isSuccess,
            )
            assertNull(SbxLaunchSpec.persist(proposed, saved.inspection))
            assertFalse(Files.exists(SbxLaunchSpec.projectControlDir(other.toString())))
        } finally {
            Files.walk(parent).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
            }
        }
    }

    @Test
    fun changingAnAliasInTheSpecCannotRedirectTheProjectOrItsLaunchers() {
        val parent = Files.createTempDirectory("opencode-sbx-alias").toRealPath()
        try {
            val root = Files.createDirectory(parent.resolve("workspace"))
            val other = Files.createDirectory(parent.resolve("other"))
            val alias = parent.resolve("active")
            org.junit.Assume.assumeTrue(
                "Symbolic links are required",
                runCatching { Files.createSymbolicLink(alias, root) }.isSuccess,
            )
            val path = SbxLaunchSpec.projectSpecPath(root.toString())
            Files.createDirectories(path.parent)
            Files.writeString(path, "canonicalDirectory: ../active\n")
            assertEquals(root, OpenCodeHostPaths.configuredWorkspace(root.toString())?.directory)
            val original = checkNotNull(SbxLaunchSpec.load(root.toString()))
            Files.delete(alias)
            Files.createSymbolicLink(alias, other)
            assertNull(OpenCodeHostPaths.configuredWorkspace(root.toString()))
            assertNull(SbxLaunchSpec.refreshLaunchers(original))
            assertFalse(Files.exists(SbxLaunchSpec.projectControlDir(other.toString())))
        } finally {
            Files.walk(parent).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
            }
        }
    }

    @Test
    fun serveRechecksAnAliasedWorkingDirectoryEvenWhenTheSpecIsUnchanged() {
        val parent = Files.createTempDirectory("opencode-working-alias").toRealPath()
        try {
            val root = Files.createDirectory(parent.resolve("workspace"))
            val app = Files.createDirectory(root.resolve("app"))
            val selected = root.resolve("current")
            org.junit.Assume.assumeTrue(
                "Symbolic links are required",
                runCatching { Files.createSymbolicLink(selected, app) }.isSuccess,
            )
            val spec =
                SbxLaunchSpec.defaults(root.toString())
                    .copy(useSandbox = true, workingDirectory = "./current")
            assertNotNull(SbxLaunchSpec.persist(spec))
            val cwd = checkNotNull(SbxLaunchSpec.load(root.toString())).workingDirectory
            assertEquals(app, OpenCodeHostPaths.workingDirectory(root, cwd))
            assertNull(OpenCodeHostPaths.workingDirectory(root, cwd, listOf(selected)))
            assertNull(OpenCodeHostPaths.workingDirectory(root, cwd, listOf(app)))
            Files.delete(selected)
            Files.createSymbolicLink(selected, parent)
            assertNull(OpenCodeHostPaths.workingDirectory(root, cwd))
        } finally {
            Files.walk(parent).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
            }
        }
    }

    @Test
    fun workingDirectoryCannotEscapeTheMountedWorkspaceOrBeMissing() {
        val root = Files.createTempDirectory("opencode-sbx-working-dir-check").toRealPath()
        try {
            val path = SbxLaunchSpec.projectSpecPath(root.toString())
            Files.createDirectories(path.parent)
            for (value in listOf("", "../other", "/tmp", "C:/outside", "C:relative", "~/other")) {
                assertNull(
                    value,
                    SbxLaunchSpec.parseYaml("canonicalDirectory: ./\nworkingDirectory: '$value'\n"),
                )
            }
            Files.writeString(path, "canonicalDirectory: ./\nworkingDirectory: ./missing\n")
            assertTrue(SbxLaunchSpec.inspect(root.toString()) is SbxLaunchSpecInspection.Invalid)
            val outside = Files.createTempDirectory("opencode-sbx-working-outside")
            try {
                if (
                    runCatching { Files.createSymbolicLink(root.resolve("escape"), outside) }
                        .isSuccess
                ) {
                    Files.writeString(path, "canonicalDirectory: ./\nworkingDirectory: ./escape\n")
                    assertTrue(
                        SbxLaunchSpec.inspect(root.toString()) is SbxLaunchSpecInspection.Invalid,
                    )
                }
            } finally {
                outside.toFile().deleteRecursively()
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun savingRequiresTheExactReviewedFileIncludingCommentsAndInvalidInput() {
        val root = Files.createTempDirectory("opencode-sbx-revision").toRealPath()
        val directory = root.toString()
        val spec = SbxLaunchSpec.defaults(directory)
        try {
            val missing = checkNotNull(SbxLaunchSpecSnapshot.read(directory))
            val path = writeStampedSpec(directory, "memory: 4g # first")
            assertNull(SbxLaunchSpec.persist(spec, missing.inspection))
            val valid = checkNotNull(SbxLaunchSpecSnapshot.read(directory))
            path.editPreservingStamp("first", "other")
            assertNull(SbxLaunchSpec.persist(spec, valid.inspection))
            assertTrue(Files.readString(path).endsWith("# other\n"))
            Files.writeString(path, "bad file a")
            val invalid = checkNotNull(SbxLaunchSpecSnapshot.read(directory))
            path.editPreservingStamp("file a", "file b")
            assertNull(SbxLaunchSpec.persist(spec, invalid.inspection))
            assertEquals("bad file b", Files.readString(path))
            assertFalse(Files.exists(path.resolveSibling(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX)))
            val reviewed = checkNotNull(SbxLaunchSpecSnapshot.read(directory))
            assertNotNull(SbxLaunchSpec.persist(spec, reviewed.inspection))
            assertEquals(spec, SbxLaunchSpec.load(directory))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun neitherApplyNorStartupWritesLaunchersThroughALinkedControlDirectory() {
        val parent = Files.createTempDirectory("opencode-linked-control").toRealPath()
        val directory = Files.createDirectory(parent.resolve("workspace")).toString()
        val other = Files.createDirectory(parent.resolve("other"))
        val control = SbxLaunchSpec.projectControlDir(directory)
        val spec = SbxLaunchSpec.defaults(directory).copy(useSandbox = true)
        try {
            org.junit.Assume.assumeTrue(
                runCatching { Files.createSymbolicLink(control, other) }.isSuccess,
            )
            val original = spec.copy(canonicalDirectory = "./").toYaml()
            val path = Files.writeString(other.resolve(SbxLaunchSpec.PROJECT_SPEC_NAME), original)
            assertNull(SbxLaunchSpec.refreshLaunchers(spec))
            assertNull(SbxLaunchSpec.persist(spec.copy(hostPort = 49123)))
            assertEquals(original, Files.readString(path))
            assertFalse(Files.exists(other.resolve(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX)))
            assertFalse(Files.exists(other.resolve(".gitattributes")))
        } finally {
            Files.deleteIfExists(control)
            parent.toFile().deleteRecursively()
        }
    }

    @Test
    fun writingGeneratedFilesDoesNotModifyLinkedFilesOrOverwriteAnExistingTempFile() {
        val root = Files.createTempDirectory("opencode-sbx-write").toRealPath()
        val directory = root.toString()
        val control = Files.createDirectories(SbxLaunchSpec.projectControlDir(directory))
        val target = Files.writeString(root.resolve("unrelated"), "unchanged")
        val temp = control.resolve("${SbxLaunchSpec.PROJECT_SPEC_NAME}.tmp")
        val attributes = control.resolve(".gitattributes")
        try {
            org.junit.Assume.assumeTrue(
                runCatching { Files.createSymbolicLink(attributes, target) }.isSuccess,
            )
            Files.writeString(temp, "other write")
            val spec = SbxLaunchSpec.defaults(directory)
            assertNotNull(SbxLaunchSpec.persist(spec))
            assertEquals("unchanged", Files.readString(target))
            assertEquals("other write", Files.readString(temp))
            assertEquals("*.sh text eol=lf\n", Files.readString(attributes))
            assertEquals(spec, SbxLaunchSpec.load(directory))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun migrationPreservesLegacyCommentsAndUnknownFields() {
        val root = Files.createTempDirectory("opencode-sbx-legacy").toRealPath()
        try {
            val legacy = root.resolve(SbxLaunchSpec.LEGACY_PROJECT_SPEC_NAME)
            val prefix = "# local note\ncanonicalDirectory: ./\nfutureOption: keep-me\n"
            Files.writeString(legacy, prefix + "memory: '8g' # builder\n")
            val spec = checkNotNull(SbxLaunchSpec.load(root.toString()))
            val path = checkNotNull(SbxLaunchSpec.refreshLaunchers(spec))
            assertTrue(Files.readString(path).startsWith(prefix + "memory: '8g' # builder\n"))
            assertEquals(spec, SbxLaunchSpec.load(root.toString()))
            assertFalse(Files.exists(legacy))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun persistRemovesLegacyRootSpecAndLaunchers() {
        val root = Files.createTempDirectory("opencode-sbx-migrate")
        Files.writeString(root.resolve(SbxLaunchSpec.PROJECT_SPEC_NAME), "canonicalDirectory: ./\n")
        Files.writeString(root.resolve(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX), "legacy")
        assertNotNull(
            SbxLaunchSpec.refreshLaunchers(checkNotNull(SbxLaunchSpec.load(root.toString()))),
        )
        assertFalse(Files.exists(root.resolve(SbxLaunchSpec.PROJECT_SPEC_NAME)))
        assertFalse(Files.exists(root.resolve(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX)))
        assertTrue(Files.isRegularFile(SbxLaunchSpec.projectSpecPath(root.toString())))
    }

    @Test
    fun persistRemovesWindowsCmdLauncher() {
        val root = Files.createTempDirectory("opencode-sbx-cmd")
        try {
            val control = SbxLaunchSpec.projectControlDir(root.toString())
            Files.createDirectories(control)
            Files.writeString(control.resolve(SbxLaunchSpec.PROJECT_LAUNCHER_WINDOWS), "legacy cmd")
            assertNotNull(
                SbxLaunchSpec.persist(SbxLaunchSpec.defaults(root.toRealPath().toString())),
            )
            assertFalse(Files.exists(control.resolve(SbxLaunchSpec.PROJECT_LAUNCHER_WINDOWS)))
            assertTrue(Files.isRegularFile(control.resolve(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX)))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun portArgumentPrefersYamlHostPort() {
        val root = Files.createTempDirectory("opencode-sbx-port").toRealPath()
        try {
            val spec =
                SbxLaunchSpec.defaults(
                        root.toString(),
                        hostPort = OpenCodeSettingsState().hostPortOrNull(),
                    )
                    .copy(hostPort = 49123)
            assertNotNull(SbxLaunchSpec.persist(spec))
            assertEquals("49123", SbxLaunchSpec.hostPortArgument(root.toString(), "0"))
            val auto = spec.copy(hostPort = null)
            assertNotNull(SbxLaunchSpec.persist(auto))
            assertEquals("0", SbxLaunchSpec.hostPortArgument(root.toString(), "4096"))
            assertNotNull(SbxLaunchSpec.persist(spec.copy(useSandbox = true)))
            assertNull(SbxLaunchSpec.hostPortArgument(root.toString(), "4096"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun parseYamlReadsFlowStyleKits() {
        val parsed =
            SbxLaunchSpec.parseYaml(
                """
                schemaVersion: 1
                canonicalDirectory: /tmp/project
                kits: [./network-kit, "git+https://example.com/kit.git#ref=v1"]
                """
                    .trimIndent(),
            )
        assertEquals(
            listOf("./network-kit", "git+https://example.com/kit.git#ref=v1"),
            parsed!!.kits,
        )
    }

    @Test
    fun parseYamlKeepsQuotedHashAfterDoubledSingleQuotes() {
        val parsed =
            SbxLaunchSpec.parseYaml(
                """
                schemaVersion: 1
                canonicalDirectory: /tmp/project
                kits:
                  - './kit ''quoted'' #1'
                """
                    .trimIndent(),
            )
        assertEquals(listOf("./kit 'quoted' #1"), parsed!!.kits)
    }

    @Test
    fun parseYamlRejectsUnclosedFlowList() {
        assertNull(
            SbxLaunchSpec.parseYaml(
                """
                schemaVersion: 1
                canonicalDirectory: /tmp/project
                kits: [./network-kit
                """
                    .trimIndent(),
            ),
        )
    }

    @Test
    fun portArgumentMissingYamlUsesFallback() {
        val root = Files.createTempDirectory("opencode-sbx-noport")
        try {
            assertEquals("8181", SbxLaunchSpec.hostPortArgument(root.toString(), "8181"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
