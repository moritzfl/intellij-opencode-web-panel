package de.moritzf.opencodewebpanel.server

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SbxCliTest {

    @Test
    fun mountPathsResolveAgainstProjectRatherThanIdeWorkingDirectory() {
        val root =
            java.nio.file.Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()
        val home = root.resolve("user")
        val workspace = root.resolve("project")
        assertEquals(
            listOf(
                SbxExtraMount(
                    SbxCli.posixPath(home.resolve("docs #1").toString()),
                    "/home/agent/docs",
                ),
                SbxExtraMount(
                    SbxCli.posixPath(workspace.resolve("local.txt").toString()),
                    "/home/agent/file",
                ),
                SbxExtraMount(
                    SbxCli.posixPath(workspace.resolve("data").toString()),
                    SbxCli.posixPath(workspace.resolve("data").toString()),
                ),
            ),
            SbxCli.resolveExtraMounts(
                listOf(
                    SbxExtraMount("~/docs #1", "~/docs"),
                    SbxExtraMount("./local.txt", "/home/agent/file"),
                    SbxExtraMount("./data", "./data"),
                ),
                workspace.toString(),
                home.toString(),
            ),
        )
    }

    @Test
    fun hostMountVariableUsesEachDevelopersEnvironmentOrHomeFallback() {
        val root =
            java.nio.file.Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath().normalize()
        val home = root.resolve("user")
        val custom = root.resolve("Gradle home ä")
        val mount =
            SbxExtraMount(
                "\${GRADLE_USER_HOME:-~/.gradle}",
                "/home/agent/.gradle-host",
                readOnly = true,
            )
        for (environment in
            listOf(
                emptyMap(),
                mapOf("GRADLE_USER_HOME" to ""),
                mapOf("GRADLE_USER_HOME" to custom.toString()),
            )) {
            val expected =
                if (environment["GRADLE_USER_HOME"].isNullOrEmpty()) home.resolve(".gradle")
                else custom
            assertEquals(
                listOf(mount.copy(hostPath = SbxCli.posixPath(expected.toString()))),
                SbxCli.resolveExtraMounts(
                    listOf(mount),
                    root.toString(),
                    home.toString(),
                    environment,
                ),
            )
        }
    }

    @Test
    fun hostMountVariablesAreLiteralAndSupportSubdirectories() {
        assertEquals(
            "/data/Gradle home/config",
            SbxCli.expandHostMountPath(
                "\${TOOLS}/config",
                "/home/user",
                mapOf("TOOLS" to "/data/Gradle home"),
            ),
        )
        assertEquals(
            "/data/\$(touch untouched)/config",
            SbxCli.expandHostMountPath(
                "\${TOOLS}/config",
                "/home/user",
                mapOf("TOOLS" to "/data/\$(touch untouched)"),
            ),
        )
        assertEquals(
            "/data/\${OTHER}",
            SbxCli.expandHostMountPath(
                "\${TOOLS}",
                "/home/user",
                mapOf("TOOLS" to "/data/\${OTHER}", "OTHER" to "not-expanded"),
            ),
        )
        assertThrows(IllegalArgumentException::class.java) {
            SbxCli.expandHostMountPath("\${MISSING}", "/home/user", emptyMap())
        }
        assertThrows(IllegalArgumentException::class.java) {
            SbxCli.expandHostMountPath("\${TOOLS:=unsupported}", "/home/user", emptyMap())
        }
    }

    @Test
    fun sandboxNameIsStablePrefixPlusSha256Prefix() {
        val name = SbxCli.sandboxName("/tmp/project")
        assertTrue(name.startsWith("ide-ocwp-"))
        assertEquals(SbxCli.sandboxName("/tmp/project"), name)
        assertTrue(SbxCli.isValidSandboxName(name))
        assertFalse(SbxCli.isValidSandboxName("default"))
        assertFalse(SbxCli.isValidSandboxName("x"))
    }

    @Test
    fun sanitizeMemoryAndCpusFallBackToDefaults() {
        assertEquals("4g", SbxCli.sanitizeMemory(null))
        assertEquals("4g", SbxCli.sanitizeMemory("nope"))
        assertNull(SbxCli.parseMemory("8GB"))
        assertNull(SbxCli.parseCpus("0"))
        assertEquals("8g", SbxCli.sanitizeMemory("8G"))
        assertEquals("512m", SbxCli.sanitizeMemory("512m"))
        assertEquals("2", SbxCli.sanitizeCpus(null))
        assertEquals("2", SbxCli.sanitizeCpus("0"))
        assertEquals("4", SbxCli.sanitizeCpus("4"))
    }

    @Test
    fun windowsSandboxIdentityUnifiesMsysAndDriveSpellings() {
        assertEquals(
            "C:/Users/me/project",
            SbxCli.sandboxIdentityPath("C:\\Users\\me\\project", "Windows 11"),
        )
        assertEquals(
            "C:/Users/me/project",
            SbxCli.sandboxIdentityPath("/c/Users/me/project", "Windows 11"),
        )
        assertEquals(
            SbxCli.sandboxName("C:/Users/me/project", "Windows 11"),
            SbxCli.sandboxName("/c/Users/me/project", "Windows 11"),
        )
        assertEquals("/tmp/project", SbxCli.sandboxIdentityPath("/tmp/project", "Mac OS X"))
    }

    @Test
    fun diagnoseReportsUnsupportedFromJson() {
        assertTrue(SbxCli.diagnoseReportsUnsupported("""{"supported":false}"""))
        assertTrue(SbxCli.diagnoseReportsUnsupported("""{"virtualization":{"available":false}}"""))
        assertTrue(SbxCli.diagnoseReportsUnsupported("""{"errors":["Apple silicon only"]}"""))
        assertFalse(SbxCli.diagnoseReportsUnsupported("""{"supported":true}"""))
        assertTrue(
            SbxCli.diagnoseReportsUnsupported(
                """{"checks":[{"name":"Virtualization","status":"fail","message":"not supported"}]}""",
            ),
        )
        assertFalse(
            SbxCli.diagnoseReportsUnsupported(
                """{"checks":[{"name":"Authentication","status":"fail"},{"name":"Virtualization","status":"pass"}]}""",
            ),
        )
        assertTrue(SbxCli.looksUnsupportedHost("Mac OS X", "x86_64"))
        assertFalse(SbxCli.looksUnsupportedHost("Mac OS X", "aarch64"))
    }

    @Test
    fun parseExtraMountRowsPairsHostAndSandboxPaths() {
        assertEquals(
            listOf("/work/C#Proj" to "/work/C#Proj"),
            SbxCli.parseExtraMountRows("/work/C#Proj # trailing comment\n# whole-line comment"),
        )
        assertEquals(
            listOf("~/docs" to "/home/agent/docs", "/no/such/dir" to "/home/agent/missing"),
            SbxCli.parseExtraMountRows(
                " ~/docs | /home/agent/docs \n\n /no/such/dir | /home/agent/missing \n ~/docs | /home/agent/docs ",
            ),
        )
        assertEquals(
            "~/docs | /home/agent/docs\n/no/such/dir | /home/agent/missing",
            SbxCli.normalizeExtraMountText(
                " ~/docs | /home/agent/docs \n\n /no/such/dir | /home/agent/missing \n ~/docs | /home/agent/docs ",
            ),
        )
        val command =
            SbxCli.buildLinkExtraMountCommand(
                name = "ide-ocwp-abc",
                mount = SbxExtraMount("/Users/me/docs", "/home/agent/docs"),
            )
        assertEquals(listOf("sbx", "exec", "-w", "/", "ide-ocwp-abc", "sh", "-c"), command.take(7))
        assertEquals(
            "set -- '/Users/me/docs' '/home/agent/docs'\n${SbxCli.extraMountLinkScript(false)}",
            decodedGuestScript(command),
        )
        assertTrue(SbxCli.needsSandboxLink(SbxExtraMount("/Users/me/docs", "/home/agent/docs")))
        assertFalse(SbxCli.needsSandboxLink(SbxExtraMount("/tmp/docs", "/tmp/docs")))
        assertEquals("C:/Users/me/docs", SbxCli.posixPath("C:\\Users\\me\\docs"))
        assertEquals("./kit.yaml", SbxCli.parseLineList(".\\kit.yaml").single())
        assertEquals(
            listOf("C:/Users/me/docs" to "/home/agent/docs"),
            SbxCli.parseExtraMountRows("C:\\Users\\me\\docs | /home/agent/docs"),
        )
        assertEquals(
            "C:/Users/me/kit.yaml",
            SbxCli.parseKitRefs("C:\\Users\\me\\kit.yaml").single(),
        )
        assertEquals(
            "https://github.com/org/kit.git",
            SbxCli.parseKitRefs("https://github.com/org/kit.git").single(),
        )
    }

    @Test
    fun createCommandAddsKitsBeforeAgent() {
        assertEquals(
            listOf(
                "sbx",
                "create",
                "--name",
                "ide-ocwp-abc",
                "--memory",
                "4g",
                "--cpus",
                "2",
                "--publish",
                "4096/tcp4",
                "--kit",
                "./my-kit",
                "--kit",
                "docker.io/sbx/playwright-kit:latest",
                "opencode",
                "/tmp/project",
            ),
            SbxCli.buildCreateCommand(
                name = "ide-ocwp-abc",
                workspace = "/tmp/project",
                kits = listOf("./my-kit", "docker.io/sbx/playwright-kit:latest"),
            ),
        )
        assertEquals(
            listOf("./my-kit", "/Users/me/kits/lint"),
            SbxCli.parseKitRefs("./my-kit\n~/kits/lint\n# comment", home = "/Users/me"),
        )
    }

    @Test
    fun createPassesEachReviewedKitAsOneCsvFieldWhileAddTakesALiteralArgument() {
        val name = "ide-ocwp-abc"
        val kits = listOf("./one,two", "./kit \"quoted\"", "git+https://example.org/kits#dir=a,b")
        val create = SbxCli.buildCreateCommand(name = name, workspace = "/tmp/project", kits = kits)
        assertEquals(
            listOf(
                "--kit",
                "\"./one,two\"",
                "--kit",
                "\"./kit \"\"quoted\"\"\"",
                "--kit",
                "\"git+https://example.org/kits#dir=a,b\"",
            ),
            create.dropWhile { it != "--kit" }.dropLast(2),
        )
        for (ref in kits) {
            assertEquals(
                listOf("sbx", "kit", "add", name, ref),
                SbxCli.buildAddKitCommand(name = name, ref = ref),
            )
        }
    }

    @Test
    fun extraMountCreateArgsAppendReadOnlySuffix() {
        val mounts =
            listOf(
                SbxExtraMount("/Users/me/docs", "/home/agent/docs"),
                SbxExtraMount(
                    "/Users/me/.config/opencode",
                    "/Users/me/.config/opencode",
                    readOnly = true,
                ),
                SbxExtraMount("/tmp/project", "/tmp/project", readOnly = true),
            )
        assertEquals(
            listOf("/Users/me/docs", "/Users/me/.config/opencode"),
            SbxCli.extraMountHostPaths(mounts, "/tmp/project"),
        )
        assertEquals(
            listOf("/Users/me/docs", "/Users/me/.config/opencode:ro"),
            SbxCli.extraMountCreateArgs(mounts, "/tmp/project"),
        )
        for (arg in listOf("/Users/me/.config/opencode:ro", "C:/Users/me/docs:ro")) {
            assertEquals(arg, SbxWorkspaceBind.parse(arg)?.argument)
        }
        assertEquals("C:/Users/me/docs", SbxCli.workspaceHostPath("C:/Users/me/docs:ro"))
        assertEquals("/c/Users/me/docs", SbxCli.guestBindPath("C:/Users/me/docs"))
        assertEquals("/c/Users/me/docs", SbxCli.guestBindPath("C:\\Users\\me\\docs"))
        assertEquals("/Users/me/docs", SbxCli.guestBindPath("/Users/me/docs"))
    }

    @Test
    fun linuxBindsAndGuestLinksKeepLiteralBackslashesAndNeverResolveThroughTheHost() {
        val literal = "/work/a\\b"
        val other = "/work/a/b"
        assertEquals(literal, SbxCli.guestBindPath(literal))
        assertEquals(literal, SbxCli.workspaceHostPath("$literal:ro"))
        assertEquals(literal, SbxCli.parseLineList(literal).single())
        assertEquals(literal, SbxCli.portableHostPath(literal, "/work", ""))
        assertEquals("/work/a\\b/child", SbxCli.guestBindPath("$literal/child"))
        assertEquals("//server/share/path", SbxCli.posixPath("\\\\server\\share\\path"))
        assertFalse(SbxCli.mountsOverlap(literal, other))
        assertTrue(SbxCli.mountsOverlap(literal, "$literal/../a\\b/child"))
        assertTrue(SbxCli.mountsOverlap("C:\\Users\\Me\\config", "/c/Users/Me/config/commands"))
        assertTrue(SbxCli.mountsOverlap("C:\\Users\\Me\\config", "c:/users/me/config/sub"))
        assertTrue(SbxCli.needsSandboxLink(SbxExtraMount(other, literal)))
        assertFalse(SbxCli.needsSandboxLink(SbxExtraMount("C:/docs", "/c/docs/")))
        assertFalse(SbxCli.needsSandboxLink(SbxExtraMount(literal, "$literal/./")))
        if (java.io.File.separatorChar != '/') return
        assertFalse(SbxCli.hasReadOnlyWorkspace(listOf("$other:ro"), literal))
        assertTrue(SbxCli.hasReadOnlyWorkspace(listOf("$literal:ro", other), literal))
        val dir = java.nio.file.Files.createTempDirectory("guest-mount").toRealPath()
        try {
            val host = java.nio.file.Files.createDirectory(dir.resolve("host"))
            val alias = java.nio.file.Files.createSymbolicLink(dir.resolve("alias"), host)
            assertTrue(SbxCli.needsSandboxLink(SbxExtraMount(host.toString(), alias.toString())))
            fun attached(vararg args: String) =
                SbxCli.hasExactWorkspace(args.toList(), host.toString(), readOnly = true)
            assertTrue(attached("$host:ro"))
            assertFalse(attached(host.toString()))
            assertFalse(attached("$alias:ro"))
            assertFalse(attached("$host:ro", alias.toString()))
            assertFalse(attached("$host:ro", "$host:ro"))
            val persist = SbxExtraMount(host.toString(), SbxCli.persistSandboxGuestPath())
            assertFalse(SbxCli.persistMountIsAttached(listOf(alias.toString()), persist))
            for (other in
                listOf(
                    alias.toString(),
                    "$alias/child",
                    "$host:ro",
                    "$host:rw",
                    "$host/.",
                    "$host/child",
                    host.parent.toString(),
                    persist.sandboxPath,
                    "/home/agent/.local",
                )) {
                assertFalse(
                    other,
                    SbxCli.persistMountIsAttached(listOf(host.toString(), other), persist),
                )
            }
            assertTrue(
                SbxCli.persistMountIsAttached(listOf(host.toString(), "$host-other"), persist),
            )
            assertFalse(
                SbxCli.persistMountIsAttached(
                    listOf(host.toString()),
                    persist.copy(readOnly = true),
                ),
            )
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun onlyTheManagedSessionDirectoryCanUseTheReplacementScript() {
        val mount = SbxCli.persistSandboxMount("ide-ocwp-abc")
        for (invalid in
            listOf(
                mount.copy(sandboxPath = "/home/agent/docs"),
                mount.copy(hostPath = "/other"),
                mount.copy(readOnly = true),
            )) {
            assertThrows(IllegalArgumentException::class.java) {
                SbxCli.buildLinkExtraMountCommand(
                    name = "ide-ocwp-abc",
                    mount = invalid,
                    replaceExistingDirectory = true,
                )
            }
        }
    }

    @Test
    fun sharedCommandsNeedOneReadOnlyWorkspaceInTheRunningSandbox() {
        val root = "/home/user/.config/opencode"
        assertTrue(SbxCli.hasReadOnlyWorkspace(listOf("/workspace", "$root:ro"), root))
        assertTrue(
            SbxCli.hasReadOnlyWorkspace(listOf("C:/Users/me/config:ro"), "C:\\Users\\me\\config"),
        )
        assertFalse(
            SbxCli.hasReadOnlyWorkspace(
                listOf("C:/Users/me/config:ro", "/c/Users/me/config/plugins"),
                "C:\\Users\\me\\config",
            ),
        )
        assertFalse(SbxCli.hasReadOnlyWorkspace(listOf("/workspace", root), root))
        assertFalse(SbxCli.hasReadOnlyWorkspace(listOf("$root:ro", root), root))
        assertFalse(SbxCli.hasReadOnlyWorkspace(listOf("$root:ro", "$root:ro"), root))
        assertFalse(SbxCli.hasReadOnlyWorkspace(listOf("$root:ro", "$root/commands"), root))
        assertFalse(SbxCli.hasReadOnlyWorkspace(listOf("$root:ro", "/home/user/.config"), root))
        assertFalse(SbxCli.hasReadOnlyWorkspace(listOf("$root:ro", "$root:rw"), root))
        assertFalse(SbxCli.hasReadOnlyWorkspace(listOf("$root:ro", "relative/path"), root))
        assertTrue(SbxCli.hasReadOnlyWorkspace(listOf("$root:ro", "$root-backup"), root))
        assertFalse(SbxCli.hasReadOnlyWorkspace(listOf("$root/sub:ro"), root))
        assertFalse(SbxCli.hasReadOnlyWorkspace(emptyList(), root))
    }

    @Test
    fun mappedWorkspacesCannotHideOrDuplicateTheProjectConfigOrStore() {
        val project = "/work/project"
        val config = "/home/user/.config/opencode"
        val store = SbxExtraMount("/data/sbx/example", SbxCli.persistSandboxGuestPath())
        val binds = listOf(project, "$config:ro", store.hostPath)
        fun workspace(extra: String) = SbxCli.hasExactWorkspace(binds + extra, project, false)
        fun shared(extra: String) = SbxCli.hasReadOnlyWorkspace(binds + extra, config)
        fun attached(extra: String) = SbxCli.persistMountIsAttached(binds + extra, store)
        assertFalse(workspace("/another:$project:ro"))
        assertFalse(workspace("$project:/another"))
        assertFalse(workspace("/another:$project/.opencode:ro"))
        assertFalse(workspace("/another:/work:ro"))
        assertTrue(workspace("$project/opencode-sbx:ro"))
        assertFalse(shared("/another:$config/commands:ro"))
        assertFalse(shared("$config/commands:/other"))
        assertFalse(shared("/another:/unrelated:rw"))
        assertFalse(attached("/another:${store.hostPath}"))
        assertFalse(attached("${store.hostPath}:/another"))
        assertFalse(attached("/another:${store.sandboxPath}/child"))
        assertTrue(workspace("/another:/other:ro"))
        assertTrue(shared("/another:/other:ro"))
        assertTrue(attached("/another:/other:ro"))
        assertEquals("C:/cfg", SbxCli.workspaceHostPath("C:/cfg:/c/Users/me/opencode:ro"))
    }

    @Test
    fun inventoryRejectsAmbiguousPathsAndKeepsDriveAndUncSources() {
        for (invalid in
            listOf(
                "/project:/guest/../project",
                "/project/./src:/guest",
                "/project:/guest//sub",
                "/project:/guest:rw",
                "/project:/guest:ro:ro",
                "/project:relative",
                "/project\n:/guest",
            )) assertNull(invalid, SbxWorkspaceBind.parse(invalid))
        for (source in listOf("C:/Users/me", "//files/shared", "/project/a\\b")) {
            val bind = SbxWorkspaceBind(source, "/home/agent/path", true)
            assertEquals(bind, SbxWorkspaceBind.parse(bind.argument))
        }
    }

    @Test
    fun aSharedAliasMustNameTheMountedSourceAndGuestPath() {
        val dir = Files.createTempDirectory("config-mount").toRealPath()
        try {
            val first = Files.createDirectory(dir.resolve("first"))
            val second = Files.createDirectory(dir.resolve("second"))
            val alias = dir.resolve("opencode")
            org.junit.Assume.assumeTrue(
                runCatching { Files.createSymbolicLink(alias, first) }.isSuccess,
            )
            val target = SbxCli.guestBindPath(alias.toString())
            val mounted = "${SbxCli.posixPath(first.toString())}:$target:ro"
            fun verifies(vararg paths: String) =
                SbxCli.hasReadOnlyWorkspace(paths.toList(), alias.toString())
            assertTrue(verifies(mounted))
            assertFalse(verifies("$alias:ro"))
            assertFalse(verifies("$first:ro"))
            assertFalse(verifies(mounted, "$first/commands:/other:ro"))
            Files.delete(alias)
            Files.createSymbolicLink(alias, second)
            assertFalse(verifies(mounted))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun incompleteWorkspaceArraysCannotVerifySandboxMounts() {
        for (invalid in
            listOf(
                """["/project","/cfg:ro",null]""",
                """["/project","/cfg:ro",{}]""",
                """["/project","/cfg:ro",""]""",
                """["/project","/cfg:ro",]""",
                """["/project","/cfg:ro",["/other"]]""",
                """"/cfg:ro"""",
            )) {
            val json = """[{"id":"id","name":"example","workspaces":$invalid}]"""
            assertNull(invalid, SbxCli.parseLsJsonOrNull(json, requireUniqueIdentities = true))
        }
    }

    @Test
    fun guestToHostPathMappingsCoverExtraMountsPersistAndWindowsBinds() {
        val mappings =
            SbxCli.guestToHostPathMappings(
                "C:/Users/me/project",
                listOf(SbxExtraMount("/Users/me/docs", "/home/agent/docs")),
                persistHostPath = "/Users/me/.local/share/opencode-web-panel/sbx/ide-ocwp-x",
            )
        assertEquals(
            "/Users/me/docs/guide.md",
            OpenCodeServerProtocol.applyGuestToHostPrefixes("/home/agent/docs/guide.md", mappings),
        )
        assertEquals(
            "/Users/me/.local/share/opencode-web-panel/sbx/ide-ocwp-x/opencode.db",
            OpenCodeServerProtocol.applyGuestToHostPrefixes(
                "${SbxCli.persistSandboxGuestPath()}/opencode.db",
                mappings,
            ),
        )
        assertEquals(
            "C:/Users/me/project/src/Main.kt",
            OpenCodeServerProtocol.applyGuestToHostPrefixes(
                "/c/Users/me/project/src/Main.kt",
                mappings,
            ),
        )
        assertTrue(mappings.zipWithNext().all { it.first.first.length >= it.second.first.length })
    }

    @Test
    fun sandboxServerDirectoryUsesGuestSpellingButNativeKeepsHostSpelling() {
        val host = "C:/work/sample-repo/app"
        assertEquals(
            "/c/work/sample-repo/app",
            OpenCodeHostPaths.serverDirectory("sbx:example", host),
        )
        assertEquals(host, OpenCodeHostPaths.serverDirectory(OpenCodeServerBackend.NATIVE_ID, host))
        assertEquals(
            "/c/work/sample-repo/app",
            OpenCodeHostPaths.serverDirectory("sbx:example", host, "/c/work/sample-repo"),
        )
        assertEquals(
            "/c/work/sample-repo/app",
            OpenCodeHostPaths.serverDirectory("sbx:example", host, "/c/work/sample-repo\\app"),
        )
        assertEquals(
            "c:/WORK/sample-repo/app",
            OpenCodeHostPaths.serverDirectory(
                OpenCodeServerBackend.NATIVE_ID,
                host,
                "c:/WORK/sample-repo/app",
            ),
        )
    }

    @Test
    fun sandboxProtectMountsCoverLocalKitDirectoriesNotFiles() {
        val root =
            java.nio.file.Path.of(System.getProperty("java.io.tmpdir"))
                .resolve("ocwp-protect")
                .toAbsolutePath()
                .normalize()
        val control = root.resolve(SbxCli.PROJECT_CONTROL_DIR)
        val nestedKit = control.resolve(SbxCli.NETWORK_KIT_DIR)
        val kit = root.resolve("extra-kit")
        val directories = setOf(control.toString(), nestedKit.toString(), kit.toString())
        val mounts =
            SbxCli.sandboxProtectMounts(
                root.toString(),
                listOf(
                    "./${SbxCli.PROJECT_CONTROL_DIR}/${SbxCli.NETWORK_KIT_DIR}",
                    "./extra-kit",
                    "./opencode-sbx.yaml",
                    "git+https://github.com/team/kits.git#ref=v1",
                    "docker.io/sbx/playwright-kit:latest",
                ),
                isDirectory = { directories.contains(it.toString()) },
            )
        assertEquals(
            listOf(
                SbxExtraMount(
                    SbxCli.posixPath(control.toString()),
                    SbxCli.posixPath(control.toString()),
                    readOnly = true,
                ),
                SbxExtraMount(
                    SbxCli.posixPath(kit.toString()),
                    SbxCli.posixPath(kit.toString()),
                    readOnly = true,
                ),
            ),
            mounts,
        )
        assertTrue(SbxCli.isLocalKitRef("./opencode-network-kit"))
        assertTrue(SbxCli.isLocalKitRef("~/kits/net"))
        assertFalse(SbxCli.isLocalKitRef("git+https://github.com/team/kits.git#ref=v1"))
        assertFalse(SbxCli.isLocalKitRef("docker.io/sbx/playwright-kit:latest"))
        assertFalse(SbxCli.isLocalKitRef("organization/kit"))
        assertEquals(
            listOf(
                SbxCli.posixPath(control.toString()) + ":ro",
                SbxCli.posixPath(kit.toString()) + ":ro",
            ),
            SbxCli.extraMountCreateArgs(mounts, root.toString()),
        )
    }

    @Test
    fun staleCreateReasonsWarnWhenExistingVmLacksNewOverlays() {
        val record =
            SbxSandboxRecord("id", "ide-ocwp-x", "opencode", "/tmp/p", shareHostConfig = true)
        assertEquals(
            listOf("read-only sandbox files", "read-only host OpenCode config"),
            SbxCli.staleCreateReasons(
                record,
                "4g",
                "2",
                protectSandboxFiles = true,
                extraCreateArgs = listOf("/tmp/p/opencode-sbx.yaml:ro", "/tmp/cfg:ro"),
                shareHostConfig = true,
            ),
        )
        val current =
            record.copy(
                createSnapshot =
                    SbxCli.createSnapshot("4g", "2", true, listOf("/tmp/p/opencode-sbx.yaml:ro")),
            )
        assertTrue(
            SbxCli.staleCreateReasons(
                    current,
                    "4g",
                    "2",
                    true,
                    listOf("/tmp/p/opencode-sbx.yaml:ro"),
                )
                .isEmpty(),
        )
        assertEquals(
            listOf("memory", "CPU count"),
            SbxCli.staleCreateReasons(
                current,
                "8g",
                "4",
                true,
                listOf("/tmp/p/opencode-sbx.yaml:ro"),
            ),
        )
        assertTrue(
            SbxCli.staleCreateReasons(
                    record,
                    "4g",
                    "2",
                    protectSandboxFiles = false,
                    extraCreateArgs = emptyList(),
                    shareHostConfig = false,
                    persistSandboxSessions = true,
                )
                .contains("persisted sandbox sessions"),
        )
    }

    @Test
    fun persistDataHomeIsPluginLocalNotHostOpencodeDb() {
        val root =
            java.nio.file.Path.of(System.getProperty("java.io.tmpdir"))
                .resolve("ocwp-data")
                .toAbsolutePath()
                .normalize()
        val home =
            SbxCli.sandboxPersistDataHome(
                "ide-ocwp-abc",
                SbxCli.persistDataDir(
                    userHome = root.toString(),
                    xdgDataHome = null,
                    osName = "Linux",
                    override = null,
                ),
            )
        assertTrue(home.contains("opencode-web-panel/sbx/ide-ocwp-abc"))
        assertFalse(home.endsWith("/opencode"))
        assertFalse(home.contains(".local/share/opencode/"))
        val win =
            SbxCli.persistDataDir(
                userHome = "C:\\Users\\me",
                xdgDataHome = null,
                osName = "Windows 11",
                override = null,
                localAppData = "C:\\Users\\me\\AppData\\Local",
            )
        assertEquals(
            "C:/Users/me/AppData/Local/opencode-web-panel",
            SbxCli.posixPath(win.toString()),
        )
        val mount = SbxCli.persistSandboxMount("ide-ocwp-abc")
        assertEquals("/home/agent/.local/share/opencode", mount.sandboxPath)
        assertTrue(SbxCli.needsSandboxLink(mount))
        val replace =
            SbxCli.buildLinkExtraMountCommand(
                name = "ide-ocwp-abc",
                mount = mount,
                replaceExistingDirectory = true,
            )
        val replaceScript = decodedGuestScript(replace)!!
        assertTrue(replaceScript.contains("cp -a"))
        assertFalse(replaceScript.contains("rm -rf"))
        assertTrue(replaceScript.contains("mountpoint -q"))
        assertTrue(
            replaceScript.startsWith(
                "set -- '${SbxCli.guestBindPath(mount.hostPath)}' '${mount.sandboxPath}'\n",
            ),
        )
        val windowsPersist =
            SbxExtraMount(
                "C:/Users/me/AppData/Local/opencode-web-panel/sbx/ide-ocwp-abc",
                SbxCli.persistSandboxGuestPath(),
            )
        assertEquals(
            "set -- '/c/Users/me/AppData/Local/opencode-web-panel/sbx/ide-ocwp-abc' '/home/agent/.local/share/opencode'\n${SbxCli.extraMountLinkScript(false)}",
            decodedGuestScript(
                SbxCli.buildLinkExtraMountCommand(name = "ide-ocwp-abc", mount = windowsPersist),
            ),
        )
        assertTrue(
            decodedGuestScript(
                    SbxCli.buildLinkExtraMountCommand(
                        name = "ide-ocwp-abc",
                        mount =
                            SbxExtraMount("C:/Users/O'Brien/docs #1", "/home/agent/O'Brien/docs"),
                    ),
                )!!
                .startsWith(
                    "set -- '/c/Users/O'\\''Brien/docs #1' '/home/agent/O'\\''Brien/docs'\n",
                ),
        )
        assertFalse(SbxCli.persistMountIsAttached(emptyList(), mount))
        assertTrue(SbxCli.persistMountIsAttached(listOf(mount.hostPath), mount))
        val data =
            SbxCli.persistDataDir(
                userHome = root.toString(),
                xdgDataHome = null,
                osName = "Linux",
                override = null,
            )
        val legacy = java.nio.file.Path.of(SbxCli.legacyGuestOpenCodeDataHome("ide-ocwp-abc", data))
        assertTrue(
            SbxCli.posixPath(legacy.toString())
                .endsWith("opencode-web-panel/sbx-opencode/ide-ocwp-abc"),
        )
        java.nio.file.Files.createDirectories(legacy.resolve("bin"))
        java.nio.file.Files.writeString(legacy.resolve("bin/opencode"), "x")
        SbxCli.deleteLegacyGuestOpenCode("ide-ocwp-abc", data)
        assertFalse(java.nio.file.Files.exists(legacy))
    }

    @Test
    fun legacyCleanupRemovesOnlyTheInstalledBinaryAndNeverFollowsLinks() {
        if (java.io.File.separatorChar != '/') return
        val root = Files.createTempDirectory("legacy-cleanup").toRealPath()
        val name = "ide-ocwp-test"
        try {
            val data = Files.createDirectory(root.resolve("data"))
            val legacy = Path.of(SbxCli.legacyGuestOpenCodeDataHome(name, data))
            val bin = Files.createDirectories(legacy.resolve("bin"))
            val binary = Files.writeString(bin.resolve("opencode"), "guest")
            val other = Files.writeString(bin.resolve("keep"), "other")
            SbxCli.deleteLegacyGuestOpenCode(name, data)
            assertTrue(Files.notExists(binary))
            assertEquals("other", Files.readString(other))
            Files.writeString(binary, "unrelated")
            for (component in listOf(bin, legacy, legacy.parent, data)) {
                val target = Files.move(component, root.resolve("other"))
                Files.createSymbolicLink(component, target)
                try {
                    SbxCli.deleteLegacyGuestOpenCode(name, data)
                    assertEquals(component.toString(), "unrelated", Files.readString(binary))
                } finally {
                    Files.deleteIfExists(component)
                    Files.move(target, component)
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun createCommandAppendsExtraWorkspaces() {
        assertEquals(
            listOf(
                "sbx",
                "create",
                "--name",
                "ide-ocwp-abc",
                "--memory",
                "4g",
                "--cpus",
                "2",
                "--publish",
                "4096/tcp4",
                "opencode",
                "/tmp/project",
                "/Users/me/.local/share/opencode",
            ),
            SbxCli.buildCreateCommand(
                name = "ide-ocwp-abc",
                workspace = "/tmp/project",
                extraWorkspaces = listOf("/Users/me/.local/share/opencode", "/tmp/project"),
            ),
        )
    }

    @Test
    fun createCommandPublishesTcp4AndPinsMemoryCpus() {
        assertEquals(
            listOf(
                "sbx",
                "create",
                "--name",
                "ide-ocwp-abc",
                "--memory",
                "4g",
                "--cpus",
                "2",
                "--publish",
                "4096/tcp4",
                "opencode",
                "/tmp/project",
            ),
            SbxCli.buildCreateCommand(name = "ide-ocwp-abc", workspace = "/tmp/project"),
        )
        assertEquals("4096/tcp4", SbxCli.publishSpec())
        assertEquals("127.0.0.1:8080:4096/tcp4", SbxCli.publishSpec(8080))
        assertEquals(
            "127.0.0.1:49161:4096/tcp4",
            SbxCli.unpublishSpec(SbxPortMapping("127.0.0.1", 49161, 4096, "tcp4")),
        )
        assertEquals(
            listOf("sbx", "ports", "ide-ocwp-abc", "--publish", "127.0.0.1:4096:4096/tcp4"),
            SbxCli.buildPortsPublishCommand(
                name = "ide-ocwp-abc",
                publish = SbxCli.publishSpec(4096),
            ),
        )
        assertEquals(
            listOf("sbx", "ports", "ide-ocwp-abc", "--unpublish", "127.0.0.1:49161:4096/tcp4"),
            SbxCli.buildPortsUnpublishCommand(
                name = "ide-ocwp-abc",
                publish = "127.0.0.1:49161:4096/tcp4",
            ),
        )
        assertEquals(
            listOf(
                "sbx",
                "create",
                "--name",
                "ide-ocwp-abc",
                "--memory",
                "4g",
                "--cpus",
                "2",
                "--publish",
                "127.0.0.1:4096:4096/tcp4",
                "opencode",
                "/tmp/project",
            ),
            SbxCli.buildCreateCommand(
                name = "ide-ocwp-abc",
                workspace = "/tmp/project",
                hostPort = 4096,
            ),
        )
    }

    @Test
    fun policyAllowIsSandboxScoped() {
        assertEquals(
            listOf(
                "sbx",
                "policy",
                "allow",
                "network",
                "--sandbox",
                "ide-ocwp-abc",
                "localhost:64342",
            ),
            SbxCli.buildPolicyAllowCommand(name = "ide-ocwp-abc", target = "localhost:64342"),
        )
        assertEquals(
            listOf(
                "sbx",
                "policy",
                "allow",
                "network",
                "--sandbox",
                "ide-ocwp-abc",
                "models.opencode.ai:443",
            ),
            SbxCli.buildPolicyAllowCommand(
                name = "ide-ocwp-abc",
                target = "models.opencode.ai:443",
            ),
        )
    }

    @Test
    fun policyInitNeverRunsWithoutExplicitArgv() {
        assertEquals(
            listOf("sbx", "policy", "init", "balanced"),
            SbxCli.buildPolicyInitCommand(),
        )
    }

    @Test
    fun daemonStartsDetachedAndOnlyFallsBackForAnUnsupportedFlag() {
        assertEquals(listOf("sbx", "daemon", "start", "--detach"), SbxCli.buildDaemonStartCommand())
        assertEquals(listOf("sbx", "daemon", "start"), SbxCli.buildLegacyDaemonStartCommand())
        assertTrue(SbxCli.daemonDetachUnsupported("error: unknown flag: --detach"))
        assertTrue(SbxCli.daemonDetachUnsupported("flag provided but not defined: --detach"))
        assertFalse(SbxCli.daemonDetachUnsupported("daemon failed to start: container missing"))
        assertFalse(SbxCli.daemonDetachUnsupported("command timed out after 60000ms"))
    }

    @Test
    fun execServeUsesBareEnvKeysAndInVmBind() {
        val command =
            SbxCli.buildExecServeCommand(
                name = "ide-ocwp-abc",
                workspace = "/tmp/project",
                extraEnvKeys = listOf(SbxCli.CONFIG_OVERLAY_ENV, "XDG_CONFIG_HOME"),
            )
        assertEquals(
            listOf(
                "sbx",
                "exec",
                "-e",
                "OPENCODE_SERVER_PASSWORD",
                "-e",
                "OPENCODE_PASSWORD",
                "-e",
                "OCWP_CONFIG_OVERLAY",
                "-e",
                "XDG_CONFIG_HOME",
                "-w",
                "/tmp/project",
                "ide-ocwp-abc",
                "sh",
                "-c",
            ),
            command.take(15),
        )
        val script = decodedGuestScript(command)!!
        assertTrue(
            script.startsWith(
                "set -- 'serve' '--hostname' '0.0.0.0' '--port' '4096' '--print-logs'\n",
            ),
        )
        assertTrue("Docker's kit binary on PATH", script.endsWith("exec opencode \"\$@\""))
        assertFalse(script.contains(".opencode/bin"))
        assertFalse(SbxCli.commandContainsBoundEnvAssignment(command))
        assertTrue(
            SbxCli.commandContainsBoundEnvAssignment(
                command + "${SbxCli.CONFIG_OVERLAY_ENV}={}",
            ),
        )
        assertEquals(
            listOf(
                "sbx",
                "exec",
                "-e",
                "OPENCODE_SERVER_PASSWORD",
                "-e",
                "OPENCODE_PASSWORD",
                "-w",
                "/tmp/project",
                "ide-ocwp-abc",
                "opencode",
                "serve",
                "--hostname",
                "0.0.0.0",
                "--port",
                "4096",
                "--print-logs",
            ),
            SbxCli.buildExecServeCommand(name = "ide-ocwp-abc", workspace = "/tmp/project"),
        )
        val windows =
            SbxCli.buildExecServeCommand(
                name = "ide-ocwp-abc",
                workspace = "C:\\work\\sample-repo\\app",
            )
        assertEquals("/c/work/sample-repo/app", windows[windows.indexOf("-w") + 1])
        assertFalse(windows.contains("C:/work/sample-repo/app"))
    }

    @Test
    fun serveOverlayUsesASeparateAnonymousConfigAndKeepsTheKitsInlineConfig() {
        org.junit.Assume.assumeTrue(
            java.nio.file.Files.isExecutable(java.nio.file.Path.of("/bin/sh")),
        )
        val root = java.nio.file.Files.createTempDirectory("ocwp-serve-overlay")
        try {
            val bin = java.nio.file.Files.createDirectories(root.resolve("bin"))
            val opencode = bin.resolve("opencode")
            java.nio.file.Files.writeString(
                opencode,
                $$"""
                #!/bin/sh
                set -eu
                [ -r "$OPENCODE_CONFIG" ]
                printf '%s|%s|%s|' "$OPENCODE_CONFIG_CONTENT" "${OCWP_CONFIG_OVERLAY-unset}" "$*"
                cat "$OPENCODE_CONFIG"
                """
                    .trimIndent(),
            )
            assertTrue(opencode.toFile().setExecutable(true))
            val script =
                decodedGuestScript(
                    SbxCli.buildExecServeCommand(
                        name = "ide-ocwp-abc",
                        workspace = "/tmp/project",
                        extraEnvKeys = listOf(SbxCli.CONFIG_OVERLAY_ENV),
                    ),
                )!!
            val overlay =
                """{"mcp":{"idea":{"type":"remote","url":"http://host.docker.internal:64342/stream","enabled":true}}}"""
            val inline = """{"permission":{"*":"deny"},"mcp":{"idea":{"enabled":false}}}"""
            // Docker guests are Linux. Use the fixture directory and the equivalent descriptor
            // path when exercising the script on macOS.
            val local =
                script.replace("/dev/shm/", "./").let {
                    if (java.nio.file.Files.isDirectory(java.nio.file.Path.of("/proc/self/fd"))) it
                    else it.replace("/proc/\$\$/fd/", "/dev/fd/")
                }
            fun serve(explicit: Boolean = false): Pair<Int, String> {
                val process =
                    ProcessBuilder("/bin/sh", "-c", local)
                        .apply {
                            directory(root.toFile())
                            environment().clear()
                            environment()["PATH"] = "$bin:/usr/bin:/bin"
                            if (explicit) environment()["OPENCODE_CONFIG"] = "private-path"
                            environment()["OPENCODE_CONFIG_CONTENT"] = inline
                            environment()[SbxCli.CONFIG_OVERLAY_ENV] = overlay
                        }
                        .redirectErrorStream(true)
                        .start()
                val output = process.inputStream.bufferedReader().readText()
                assertTrue(process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))
                return process.exitValue() to output.trimEnd()
            }
            val args = "serve --hostname 0.0.0.0 --port 4096 --print-logs"
            assertEquals(0 to "$inline|unset|$args|$overlay", serve())
            val (exit, message) = serve(explicit = true)
            assertTrue(message, exit != 0 && "OPENCODE_CONFIG" in message)
            assertFalse("private-path" in message || inline in message || overlay in message)
            assertEquals(listOf("bin"), root.toFile().list()?.toList())
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun networkKitTemplateIsAV3MixinWithCommonHostsCommented() {
        val yaml = SbxCli.networkKitTemplateYaml()
        assertTrue(yaml.startsWith("schemaVersion: \"3\"\nkind: mixin\n"))
        assertFalse("v3 descriptors have no top-level name", yaml.contains("\nname:"))
        assertTrue(yaml.contains("  - type: com.docker.sandbox/network-policy@1\n"))
        assertTrue(yaml.contains("\n      runtime:\n        allow:\n"))
        assertTrue(yaml.contains("Docker's OpenCode kits already allow"))
        assertTrue(yaml.contains("uncomment ALL THREE lines"))
        assertTrue(yaml.contains("          # - \"*\"\n"))
        assertTrue(yaml.contains("CIDRs alone do not allow hostname requests"))
        assertTrue(yaml.contains("          # - 0.0.0.0/0\n"))
        assertTrue(yaml.contains("NOT a local-only restriction"))
        assertTrue(yaml.contains("          # - localhost\n"))
        assertTrue(yaml.contains("          # - api.mistral.ai  # Mistral\n"))
        assertFalse("Covered by Docker's kit", yaml.contains("api.openai.com"))
        assertFalse(Regex("(?m)^\\s+- ").containsMatchIn(yaml.substringAfter("allow:\n")))
        assertEquals("./opencode-sbx/opencode-network-kit", SbxCli.networkKitRef())
    }

    @Test
    fun legacyKitFormatRejectionIsRecognized() {
        assertTrue(
            SbxCli.reportsLegacyKitFormat(
                "error: resolve kits: cannot mix v3 kits with v1/v2 kits in one sandbox; compositions are single-format",
            ),
        )
        assertFalse(SbxCli.reportsLegacyKitFormat("error: kit not found"))
    }

    @Test
    fun remotePkillEscalatesToKillAndMatchesWrappedArgv() {
        val command = SbxCli.buildRemotePkillCommand(name = "ide-ocwp-abc")
        assertEquals("sbx", command[0])
        assertEquals("exec", command[1])
        assertEquals("-w", command[2])
        assertEquals("/", command[3])
        assertEquals("ide-ocwp-abc", command[4])
        assertEquals("sh", command[5])
        assertEquals("-c", command[6])
        val script = decodedGuestScript(command)!!
        assertTrue(
            script.contains(
                "pkill -TERM -f '[o]pencode serve --hostname 0.0.0.0 --port 4096 --print-logs'",
            ),
        )
        assertTrue(
            script.contains(
                "pkill -KILL -f '[o]pencode serve --hostname 0.0.0.0 --port 4096 --print-logs'",
            ),
        )
        assertTrue(script.contains("pkill -0 -f"))
        assertFalse(script.contains("^opencode serve"))
        assertFalse(SbxCli.commandContainsBoundEnvAssignment(command))
    }

    @Test
    fun parseLsJsonFixtureFromSpike() {
        val entries = SbxCli.parseLsJson(resource("sbx-ls-running.json"))
        assertEquals(1, entries.size)
        val sandbox = entries.single()
        assertEquals("ide-ocwp-spike", sandbox.name)
        assertEquals("7ab26e93-c28f-4310-a567-0c059b22a4a3", sandbox.id)
        assertEquals("opencode", sandbox.agent)
        assertEquals("running", sandbox.status)
        assertEquals(
            listOf(
                "/var/folders/9z/vghfln3n0s5c12b80dfmwmww0000gn/T/opencode/sbx-ocwp-spike-project",
            ),
            sandbox.workspaces,
        )
        assertEquals(49161, SbxCli.publishedHostPort(sandbox.ports))
    }

    @Test
    fun parsesCurrentLiveInventoryFixtures() {
        // Captured on macOS with sbx 0.49.1, 2026-10-20; names/host paths anonymized.
        val sandbox = SbxCli.parseLsJsonOrNull(resource("sbx-ls-0.49.1.json"))!!.single()
        assertEquals("dd1642cc-c281-4521-a030-f7cbe04641b0", sandbox.id)
        assertEquals("stopped", sandbox.status)
        assertEquals(
            listOf(
                "/workspace/project",
                "/workspace/project/opencode-sbx:ro",
                "/home/user/.config/opencode:ro",
            ),
            sandbox.workspaces,
        )
        assertTrue(sandbox.ports.isEmpty())
        // Captured on macOS with sbx 0.53.0 from Docker's OpenCode kit, 2026-11-13; anonymized.
        val kit = SbxCli.parseLsJsonOrNull(resource("sbx-ls-0.53.0.json"))!!.single()
        assertEquals(SbxCli.AGENT, kit.agent)
        assertEquals("running", kit.status)
        assertEquals(
            listOf(
                "/workspace/project",
                "/workspace/project/opencode-sbx:ro",
                "/home/user/.local/share/opencode-web-panel/sbx/ide-ocwp-0123456789ab",
            ),
            kit.workspaces,
        )
        assertEquals(listOf(49154), SbxCli.publishedHostPorts(kit.ports))
    }

    @Test
    fun sandboxListsAcceptBothEnvelopesAndIgnoreAdditionalFields() {
        val legacy = resource("sbx-ls-running.json")
        val array =
            com.google.gson.JsonParser.parseString(legacy).asJsonObject.getAsJsonArray("sandboxes")
        array[0].asJsonObject.addProperty("detached", false)
        array[0].asJsonObject.addProperty("created_at", "2026-10-20T08:00:00Z")
        assertEquals(SbxCli.parseLsJson(legacy), SbxCli.parseLsJsonOrNull(array.toString()))
        assertEquals(
            SbxCli.parseLsJson(legacy),
            SbxCli.parseLsJsonOrNull("""{"future":true,"sandboxes":$array}"""),
        )
        assertEquals(emptyList<SbxSandboxListEntry>(), SbxCli.parseLsJsonOrNull(" \n [] \n"))
    }

    @Test
    fun malformedSandboxInventoryIsNotAnEmptyInventory() {
        assertNull(SbxCli.parseLsJsonOrNull("ERROR: daemon unavailable"))
        assertNull(SbxCli.parseLsJsonOrNull("{}"))
        for (invalid in
            listOf(
                "null",
                "true",
                "42",
                "[",
                "[] trailing",
                "{\"sandboxes\":null}",
                "{\"sandboxes\":{}}",
            )) {
            assertNull(invalid, SbxCli.parseLsJsonOrNull(invalid))
        }
        assertEquals(
            "Entries without an id are skipped, not a reason to distrust the whole inventory",
            emptyList<SbxSandboxListEntry>(),
            SbxCli.parseLsJsonOrNull("""{"sandboxes":[{"name":"missing-id"}]}"""),
        )
        assertEquals(
            emptyList<SbxSandboxListEntry>(),
            SbxCli.parseLsJsonOrNull("""{"sandboxes":[]}"""),
        )
    }

    @Test
    fun parsePortsJsonFixtureFromSpike() {
        val ports = SbxCli.parsePortsJson(resource("sbx-ports-running.json"))
        assertEquals(1, ports.size)
        assertEquals("127.0.0.1", ports.single().hostIp)
        assertEquals(49159, ports.single().hostPort)
        assertEquals(4096, ports.single().sandboxPort)
        assertEquals("tcp4", ports.single().protocol)
        assertEquals(49159, SbxCli.publishedHostPort(ports))
        assertEquals(listOf(49159), SbxCli.publishedHostPorts(ports))
        assertTrue(SbxCli.parsePortsJson(resource("sbx-ports-stopped.json")).isEmpty())
    }

    @Test
    fun publishedHostPortsTriesEveryLoopbackMapping() {
        val ports =
            listOf(
                SbxPortMapping("127.0.0.1", 49154, 4096, "tcp4"),
                SbxPortMapping("0.0.0.0", 49155, 4096, "tcp4"),
                SbxPortMapping("127.0.0.1", 49156, 4096, "tcp4"),
                SbxPortMapping("127.0.0.1", 8080, 8080, "tcp4"),
            )
        assertEquals(listOf(49154, 49156), SbxCli.publishedHostPorts(ports))
        assertEquals(listOf(49156), SbxCli.publishedHostPorts(ports, desiredHostPort = 49156))
        assertEquals(emptyList<Int>(), SbxCli.publishedHostPorts(ports, desiredHostPort = 4096))
    }

    @Test
    fun onlyExplicitLoopbackTcpMappingsCanReceiveOpenCodeCredentials() {
        val ports =
            SbxCli.parsePortsJson(
                """[
                   {"host_ip":"127.0.0.1","host_port":49120,"sandbox_port":4096,"protocol":"udp4"},
                   {"host_ip":"127.0.0.1","host_port":49121,"sandbox_port":4096},
                   {"host_ip":"127.0.0.1","host_port":49122,"sandbox_port":4096,"protocol":"tcp6"},
                   {"host_ip":"127.0.0.1","host_port":0,"sandbox_port":4096,"protocol":"tcp4"},
                   {"host_ip":"127.0.0.1","host_port":4295016419,"sandbox_port":4096,"protocol":"tcp4"},
                   {"host_ip":"127.0.0.1","host_port":49124,"sandbox_port":4294971392,"protocol":"tcp4"},
                   {"host_ip":"127.0.0.1","host_port":49125.5,"sandbox_port":4096,"protocol":"tcp4"},
                   {"host_ip":"127.0.0.1","host_port":49126,"sandbox_port":4096,"protocol":"tcp"}
                ]""",
            )
        assertEquals(listOf(49126), SbxCli.publishedHostPorts(ports))
        assertEquals(listOf(49126), SbxCli.loopbackPortMappings(ports).map { it.hostPort })
        val requested = mutableListOf<String>()
        healthyPublishedSandboxUrl(ports, null, "fixture") { url, _ ->
            requested += url
            false
        }
        assertEquals(listOf("http://127.0.0.1:49126"), requested)
    }

    @Test
    fun policyInitializationRequiresAGlobalRule() {
        assertFalse(SbxCli.policyIsInitialized("""{"rules":[]}"""))
        assertFalse(
            SbxCli.policyIsInitialized(
                """{"rules":[{"scope":"sandbox","applies_to":"sandbox:x"}]}""",
            ),
        )
        assertFalse(SbxCli.policyIsInitialized("not json"))
        assertTrue(
            SbxCli.policyIsInitialized(
                """{"rules":[{"id":"default-ai-services","scope":"global","applies_to":"all"}]}""",
            ),
        )
    }

    @Test
    fun policyStateIsUnknownUnlessSbxAnsweredWithARuleList() {
        assertEquals(false, SbxCli.policyState("""{"rules":[]}"""))
        assertEquals(false, SbxCli.policyState("""{"rules":[{"scope":"sandbox"}]}"""))
        assertEquals(false, SbxCli.policyState("""{"rules":[{"scope":"sandbox:example"}]}"""))
        assertNull(SbxCli.policyState("""{"rules":[{"scope":"unknown"}]}"""))
        assertEquals(true, SbxCli.policyState("""{"rules":[{"scope":"global"}]}"""))
        assertEquals(true, SbxCli.policyState("""{"rules":[null,{"applies_to":"all"}]}"""))
        assertNull(SbxCli.policyState("""{"rules":[{"scope":"sandbox"},{}]}"""))
        assertNull(SbxCli.policyState("""{"rules":[null]}"""))
        for (unreadable in listOf("", "not json", "[]", "{}", """{"rules":null}""")) {
            assertNull(unreadable, SbxCli.policyState(unreadable))
        }
    }

    @Test
    fun conflictingSandboxMatchesNameOrWorkspace() {
        val entries = SbxCli.parseLsJson(resource("sbx-ls-running.json"))
        val workspace = entries.single().workspaces.single()
        assertEquals(
            entries.single(),
            SbxCli.conflictingSandbox(entries, "ide-ocwp-spike", "/tmp/other"),
        )
        assertEquals(entries.single(), SbxCli.conflictingSandbox(entries, "other-name", workspace))
        assertNull(SbxCli.conflictingSandbox(entries, "other-name", "/tmp/other"))
        assertNull(
            "A VM recorded for another project may mount this directory as an extra workspace",
            SbxCli.conflictingSandbox(entries, "other-name", workspace) { true },
        )
    }

    @Test
    fun recreateReasonsRequireReadOnlyConfigEvenOnLegacyAndAdoptedVms() {
        val record = SbxSandboxRecord("id", "ide-ocwp-x", "opencode", "/p", shareHostConfig = true)
        val config =
            SbxExtraMount("/home/u/.config/opencode", "/home/u/.config/opencode", readOnly = true)
        val data = SbxExtraMount("/data", "/data", readOnly = true)
        fun reasons(listed: List<String>, adopted: Boolean = false) =
            SbxCli.recreateReasons(
                record.copy(adopted = adopted),
                listed,
                "/p",
                "",
                true,
                listOf(config, data),
                emptyList(),
                config.hostPath,
            )
        for (adopted in listOf(false, true)) {
            val writable = reasons(listOf("/p", config.hostPath, "/data:ro"), adopted)
            assertTrue(writable.toString(), writable.single().contains("read-only"))
            assertTrue(reasons(listOf("/p", "/data:ro"), adopted).isNotEmpty())
            assertTrue(
                reasons(listOf("/p", "${config.hostPath}:ro", "/data:ro"), adopted).isEmpty(),
            )
        }
        assertEquals(
            listOf("mount /data should be read-only"),
            reasons(listOf("/p", "/home/u/.config/opencode:ro", "/data")),
        )
        assertEquals(
            emptyList<String>(),
            SbxCli.recreateReasons(
                record.copy(adopted = true),
                listOf("/p"),
                "/p",
                "./x",
                false,
                listOf(data),
                emptyList(),
                null,
            ),
        )
    }

    @Test
    fun aVmWithThePluginInstalledOpenCodeMustMoveToDockersKit() {
        val record = SbxSandboxRecord("id", "ide-ocwp-x", "opencode", "/p")
        val legacy = "/data/opencode-web-panel/sbx-opencode/ide-ocwp-x"
        fun reasons(listed: List<String>) =
            SbxCli.recreateReasons(
                record,
                listed,
                "/p",
                "",
                false,
                emptyList(),
                emptyList(),
                null,
                legacy,
            )
        assertEquals(
            listOf(
                "OpenCode 2 now comes from Docker's sandbox kit; this VM still runs the plugin-installed copy",
            ),
            reasons(listOf("/p", legacy)),
        )
        assertEquals(emptyList<String>(), reasons(listOf("/p")))
        assertEquals(
            "1.x never launched the plugin-installed copy; the mount is still known",
            emptyList<String>(),
            SbxCli.recreateReasons(
                record,
                listOf("/p", legacy),
                "/p",
                "",
                false,
                emptyList(),
                emptyList(),
                null,
                legacy,
                SbxOpenCodeVersion.V1,
            ),
        )
    }

    @Test
    fun eachOpenCodeVersionUsesItsOwnDockerKit() {
        assertEquals("opencode", SbxCli.agentFor(SbxOpenCodeVersion.V2))
        assertEquals("docker.io/sbx/opencode:1.18.31", SbxCli.agentFor(SbxOpenCodeVersion.V1))
        val v1 =
            SbxCli.buildCreateCommand(
                name = "ide-ocwp-abc",
                workspace = "/tmp/project",
                kits = listOf("./kit"),
                agent = SbxCli.agentFor(SbxOpenCodeVersion.V1),
            )
        assertEquals(
            listOf("--kit", "./kit", SbxCli.V1_KIT, "/tmp/project"),
            v1.takeLast(4),
        )
        assertEquals(
            listOf("sbx", "exec", "-w", "/", "ide-ocwp-abc", "opencode", "upgrade", "--print-logs"),
            SbxCli.buildExecUpgradeCommand(name = "ide-ocwp-abc"),
        )
        // The 2.x kit's binary is no install method `opencode upgrade` detects; see
        // SbxGuestUpgradeScriptTest for the script's behavior.
        val v2 =
            SbxCli.buildExecUpgradeCommand(
                name = "ide-ocwp-abc",
                version = SbxOpenCodeVersion.V2,
            )
        assertEquals(listOf("sbx", "exec", "-w", "/", "ide-ocwp-abc", "sh", "-c"), v2.take(7))
        assertTrue(
            decodedGuestScript(v2)!!.contains(
                "opencode upgrade --method curl --print-logs </dev/null",
            ),
        )
    }

    @Test
    fun pinnedOpenCode2ImageIsATagOrDigestOfDockersKit() {
        val digest = "sha256:" + "0123456789abcdef".repeat(4)
        assertEquals("opencode", SbxCli.agentFor(SbxOpenCodeVersion.V2, null))
        assertEquals(
            "docker.io/sbx/opencode:2.2.7",
            SbxCli.agentFor(SbxOpenCodeVersion.V2, "2.2.7"),
        )
        assertEquals(
            "docker.io/sbx/opencode@$digest",
            SbxCli.agentFor(SbxOpenCodeVersion.V2, digest),
        )
        assertEquals(
            "A pin never applies to 1.x",
            SbxCli.V1_KIT,
            SbxCli.agentFor(SbxOpenCodeVersion.V1, "2.2.7"),
        )
        assertNull(SbxCli.normalizeOpenCodeImage(" latest "))
        assertNull(SbxCli.normalizeOpenCodeImage(""))
        assertEquals("Latest", SbxCli.normalizeOpenCodeImage("Latest"))
        assertNull(SbxCli.openCodeImageProblem("2.3.0-rc.1", SbxOpenCodeVersion.V2))
        assertNull(SbxCli.openCodeImageProblem(digest, SbxOpenCodeVersion.V2))
        assertNotNull(SbxCli.openCodeImageProblem("2.2.7", SbxOpenCodeVersion.V1))
        assertNotNull(SbxCli.openCodeImageProblem("1.18.31", SbxOpenCodeVersion.V2))
        assertNotNull(SbxCli.openCodeImageProblem("-flag", SbxOpenCodeVersion.V2))
        assertEquals("sha256:0123456789ab…", SbxCli.openCodeImageLabel(digest))
        assertEquals("latest", SbxCli.openCodeImageLabel(null))
        assertEquals(
            "Docker's OpenCode 2 kit 2.2.7",
            SbxCli.kitLabel(SbxOpenCodeVersion.V2, "2.2.7"),
        )
    }

    @Test
    fun changedImagePinIsAStaleCreateReasonForKnownRecords() {
        val record = SbxSandboxRecord("id", "ide-ocwp-abc", "opencode", "/tmp/p")
        assertNull(
            "Records of older releases are unknown",
            SbxCli.staleOpenCodeImageReason(record, SbxOpenCodeVersion.V2, "2.2.7"),
        )
        val latest = record.copy(openCodeImage = SbxCli.AGENT)
        assertNull(SbxCli.staleOpenCodeImageReason(latest, SbxOpenCodeVersion.V2, null))
        assertEquals(
            "Docker image 2.2.7",
            SbxCli.staleOpenCodeImageReason(latest, SbxOpenCodeVersion.V2, "2.2.7"),
        )
        val pinned = record.copy(openCodeImage = SbxCli.agentFor(SbxOpenCodeVersion.V2, "2.2.7"))
        assertEquals(
            "Docker image latest",
            SbxCli.staleOpenCodeImageReason(pinned, SbxOpenCodeVersion.V2, null),
        )
        assertNull(
            "A version switch is the mismatch check's job",
            SbxCli.staleOpenCodeImageReason(pinned, SbxOpenCodeVersion.V1, null),
        )
    }

    @Test
    fun runningVersionMustMatchTheSelectedKit() {
        assertNull(SbxCli.openCodeVersionMismatch(SbxOpenCodeVersion.V1, "1.18.31"))
        assertNull(SbxCli.openCodeVersionMismatch(SbxOpenCodeVersion.V1, "1.19.5"))
        assertNull(SbxCli.openCodeVersionMismatch(SbxOpenCodeVersion.V2, "2.3.0"))
        assertNull(SbxCli.openCodeVersionMismatch(SbxOpenCodeVersion.V2, "v2.3.0"))
        assertNull(
            "Unknown is not a mismatch",
            SbxCli.openCodeVersionMismatch(SbxOpenCodeVersion.V2, null),
        )
        assertNull(SbxCli.openCodeVersionMismatch(SbxOpenCodeVersion.V2, "unknown"))
        assertNull(
            "Only a version line counts",
            SbxCli.openCodeVersionMismatch(SbxOpenCodeVersion.V1, """{"jsonrpc":"2.0"}"""),
        )
        assertNotNull(SbxCli.openCodeVersionMismatch(SbxOpenCodeVersion.V1, "opencode v2.3.0"))
        assertEquals(
            "this sandbox runs OpenCode 1.18.31, but opencode-sbx.yaml selects 2.x (Docker's latest OpenCode 2 kit)",
            SbxCli.openCodeVersionMismatch(SbxOpenCodeVersion.V2, "1.18.31"),
        )
        assertEquals(
            "this sandbox runs OpenCode 2.3.0, but opencode-sbx.yaml selects 1.x (Docker's OpenCode 1.x kit)",
            SbxCli.openCodeVersionMismatch(SbxOpenCodeVersion.V1, "v2.3.0"),
        )
    }

    @Test
    fun kitAddPermissionPromptIsRecognized() {
        assertTrue(
            SbxCli.kitAddNeedsTerminalApproval(
                "warning: this change requests permissions beyond what this sandbox was granted\n" +
                    "  + network.runtime.allow: api.mistral.ai\n" +
                    "error: stdin is not a terminal; run this command in a terminal to answer the prompt",
            ),
        )
        assertFalse(SbxCli.kitAddNeedsTerminalApproval("error: kit not found"))
    }

    @Test
    fun sbxVersionGateOnlyStopsAReportedOlderRelease() {
        assertEquals(listOf("sbx", "version"), SbxCli.buildVersionCommand())
        assertEquals(listOf(0, 53, 0), SbxCli.parseSbxVersion("sbx version v0.53.0 2c62838074"))
        assertNull(SbxCli.unsupportedSbxVersion("sbx version v0.53.0 2c62838074"))
        assertNull(SbxCli.unsupportedSbxVersion("sbx version v${SbxCli.MINIMUM_SBX_VERSION}"))
        assertNull(SbxCli.unsupportedSbxVersion("sbx version v1.0.0-rc.1"))
        assertEquals("0.49.1", SbxCli.unsupportedSbxVersion("sbx version v0.49.1 c5b19951af"))
        assertEquals("0.50.1", SbxCli.unsupportedSbxVersion("0.50.1"))
        assertNull("Unreadable output is not an old CLI", SbxCli.unsupportedSbxVersion(""))
        assertNull(SbxCli.unsupportedSbxVersion("error: daemon unavailable"))
    }

    @Test
    fun invalidVmIdsCannotAuthorizeNamedCommands() {
        for (id in listOf("one two", "one\\u0000two", "one/two", " one")) {
            val json =
                """[{"id":"$id","name":"fixture","agent":"opencode","workspaces":["/workspace"]}]"""
            assertNull(id, SbxCli.parseLsJsonOrNull(json, requireUniqueIdentities = true))
        }
    }

    @Test
    fun ownedSandboxMatchesByIdEvenWhenProjectIsNotFirstWorkspace() {
        val project = "/tmp/project"
        val persist = "/tmp/persist"
        val protect = "/tmp/project/opencode-sbx"
        val entry =
            SbxSandboxListEntry(
                name = "ide-ocwp-spike",
                id = "7ab26e93-c28f-4310-a567-0c059b22a4a3",
                agent = "opencode",
                status = "running",
                ports = emptyList(),
                workspaces = listOf(protect, persist, project),
            )
        val record =
            SbxSandboxRecord(
                sandboxId = entry.id,
                name = "stale-name",
                agent = "claude",
                workspace = project,
            )
        assertEquals(entry, SbxCli.findOwnedSandbox(listOf(entry), record))
        assertNull(
            SbxCli.findOwnedSandbox(
                listOf(entry),
                record.copy(sandboxId = "00000000-0000-0000-0000-000000000000"),
            ),
        )
        val fixture = SbxCli.parseLsJson(resource("sbx-ls-running.json"))
        assertEquals(
            fixture.single(),
            SbxCli.findOwnedSandbox(
                fixture,
                SbxSandboxRecord(fixture.single().id, "other", "opencode", "/tmp/other"),
            ),
        )
    }

    @Test
    fun chosenHostPathsAreWrittenSoTheSpecWorksForAColleague() {
        val workspace = "/Users/ada/git/project"
        val home = "/Users/ada"
        fun portable(path: String, real: String? = null) =
            SbxCli.portableHostPath(path, workspace, home, real)
        assertEquals("./", portable("/Users/ada/git/project"))
        assertEquals("./opencode-sbx/kit", portable("/Users/ada/git/project/opencode-sbx/kit/"))
        assertEquals("~/.gradle", portable("/Users/ada/.gradle"))
        assertEquals("~", portable("/Users/ada"))
        assertEquals("/opt/tools", portable("/opt/tools"))
        assertEquals(
            "A sibling that only shares the prefix is not inside",
            "~/git/project-two/kit",
            portable("/Users/ada/git/project-two/kit"),
        )
        assertEquals(
            "The chooser's spelling goes through a link; the project root is stored resolved",
            "./kits/tools",
            SbxCli.portableHostPath(
                "/var/work/project/kits/tools",
                "/private/var/work/project",
                home,
                realPath = "/private/var/work/project/kits/tools",
            ),
        )
        assertEquals(
            "./app",
            SbxCli.portableHostPath("C:\\Users\\Ada\\project\\app", "c:/users/ada/project", ""),
        )
        assertEquals(
            "A drive root keeps its slash",
            "D:/",
            SbxCli.portableHostPath("D:\\", "c:/users/ada/project", "C:/Users/Ada"),
        )
        assertEquals("/", SbxCli.portableHostPath("/", workspace, home))
        assertEquals(
            "No workspace and no home leave the path alone",
            "/data/x",
            SbxCli.portableHostPath("/data/x", null, ""),
        )
    }

    @Test
    fun localKitsAreAFolderWithADescriptorOrAZipFile() {
        val root = java.nio.file.Files.createTempDirectory("ocwp-kits")
        try {
            val workspace = root.toString()
            val folder = java.nio.file.Files.createDirectories(root.resolve("kits/tools"))
            assertEquals(
                "No spec.yaml in this folder",
                SbxCli.localKitProblem("./kits/tools", workspace)!!.substringBefore(": "),
            )
            val spec = java.nio.file.Files.writeString(folder.resolve("spec.yml"), "kind: mixin\n")
            assertNull(SbxCli.localKitProblem("./kits/tools", workspace))
            assertEquals(spec, SbxCli.localKitSpecFile(folder))
            val preferred =
                java.nio.file.Files.writeString(folder.resolve("spec.yaml"), "kind: mixin\n")
            assertEquals(preferred, SbxCli.localKitSpecFile(folder))
            assertEquals(
                "Choosing the descriptor means its folder",
                folder,
                SbxCli.kitPathForChosenFile(preferred),
            )

            val archive = java.nio.file.Files.writeString(root.resolve("kits/team.zip"), "zip")
            assertNull(SbxCli.localKitProblem("./kits/team.zip", workspace))
            assertEquals(archive, SbxCli.kitPathForChosenFile(archive))
            java.nio.file.Files.writeString(root.resolve("kits/notes.txt"), "x")
            assertTrue(
                SbxCli.localKitProblem("./kits/notes.txt", workspace)!!.startsWith("Not a kit"),
            )
            assertTrue(
                SbxCli.localKitProblem("./kits/gone", workspace)!!.startsWith(
                    "Not on this computer",
                ),
            )
            assertNull(
                "Registry and Git kits are not checked on disk",
                SbxCli.localKitProblem("docker.io/sbx/playwright-kit:latest", workspace),
            )
            assertNull(SbxCli.localKitPath("git+https://github.com/team/kits.git", workspace))

            assertEquals(SbxCli.KitSource.LOCAL, SbxCli.kitSource("./kits/tools"))
            assertEquals(SbxCli.KitSource.LOCAL, SbxCli.kitSource("~/kits/team.zip"))
            assertEquals(
                SbxCli.KitSource.GIT,
                SbxCli.kitSource("git+https://github.com/team/kits.git#ref=v1"),
            )
            assertEquals(SbxCli.KitSource.REGISTRY, SbxCli.kitSource("sbx/playwright:1.0.0"))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    private fun resource(name: String): String {
        return javaClass.getResource("/de/moritzf/opencodewebpanel/server/$name")!!.readText()
    }
}

internal fun decodedGuestScript(command: List<String>): String? {
    val index = command.indexOf("-c")
    val wrapper = command.getOrNull(index + 1) ?: return null
    val prefix = "printf %s "
    val suffix = " | base64 -d | sh"
    if (!wrapper.startsWith(prefix) || !wrapper.endsWith(suffix)) return null
    val payload = wrapper.substring(prefix.length, wrapper.length - suffix.length)
    return String(Base64.getDecoder().decode(payload), StandardCharsets.UTF_8)
}
