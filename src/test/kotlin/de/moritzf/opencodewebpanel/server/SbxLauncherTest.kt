package de.moritzf.opencodewebpanel.server

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SbxLauncherTest {
    @get:Rule val temp = TemporaryFolder()

    @Before
    fun requireUnixBash() {
        assumeTrue("Unix launcher requires /bin/bash", Files.isExecutable(Path.of("/bin/bash")))
    }

    @Test
    fun adjacentProjectSpecPreservesKitScalarsAndFileMountsFromUnrelatedCwd() {
        val project = directory("project with spaces")
        val caller = directory("unrelated caller")
        val home = directory("home")
        val fileMount = Files.writeString(home.resolve("mounted \"file\" #1.txt"), "fixture")
        val directoryMount = Files.createDirectory(project.resolve("mounted directory"))
        Files.createDirectory(project.resolve("kit #1"))
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            """
            canonicalDirectory: './' # cloned project, not the caller
            name: stale-name-from-another-clone
            memory: "8g" # ignored "quotes and # hashes"
            cpus: '4'
            hostPort: 49123 # fixed publish
            kits:
              - git+https://github.com/team/kits.git#ref=v1&dir=network # unquoted ref
              - "git+https://github.com/team/kits.git#ref=v2&dir=network" # quoted ref
              - './kit #1' # single-quoted hash
              - "./kit \"quoted\" #2" # escaped quotes do not end the scalar
              - './kit ''quoted'' #3' # doubled single quotes
              - "./kit\\path" # escaped backslash
              - ./team's-kit # an apostrophe in a plain scalar is not a quote
            extraMounts:
              - host: "~/mounted \"file\" #1.txt" # file, not directory
                sandbox: '/home/agent/file #1'
              - host: ./mounted directory # relative mount
                sandbox: /home/agent/directory
              - host: ./missing-file
                sandbox: /home/agent/missing
            shareHostOpencodeConfig: false
            """
                .trimIndent(),
        )

        val actual = runLauncher(launcher(project), caller)

        assertEquals(
            listOf(
                "create",
                "--name",
                SbxCli.sandboxName(project.toString()),
                "--memory",
                "8g",
                "--cpus",
                "4",
                "--publish",
                "127.0.0.1:49123:4096/tcp4",
                "--kit",
                "git+https://github.com/team/kits.git#ref=v1&dir=network",
                "--kit",
                "git+https://github.com/team/kits.git#ref=v2&dir=network",
                "--kit",
                "./kit #1",
                "--kit",
                "\"./kit \"\"quoted\"\" #2\"",
                "--kit",
                "./kit 'quoted' #3",
                "--kit",
                "./kit/path",
                "--kit",
                "./team's-kit",
                SbxCli.V1_KIT,
                project.toString(),
            ) +
                protectCreateArgs(
                    project,
                    listOf(
                        "./kit #1",
                        "./kit \"quoted\" #2",
                        "./kit 'quoted' #3",
                        "./kit/path",
                        "./team's-kit",
                    ),
                ) +
                persistCreateArgs(project) +
                listOf(
                    fileMount.toString(),
                    directoryMount.toString(),
                ),
            actual,
        )
        assertProvisioningCwd(project)
    }

    @Test
    fun explicitRelativeDirectoryResolvesWorkspaceAgainstSpecParentAndCanonicalizesSymlinks() {
        val project = directory("real workspace")
        val specDirectory = directory("spec directory")
        val caller = directory("unrelated caller")
        Files.createSymbolicLink(temp.root.toPath().resolve("workspace link"), project)
        Files.writeString(
            specDirectory.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: '../workspace link/.'\nname: stale-clone-name\n",
        )
        val scriptDirectory = directory("script directory")
        Files.writeString(scriptDirectory.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")

        val actual =
            runLauncher(launcher(scriptDirectory), caller, "--sbx-directory", "../spec directory")

        assertEquals(createArgs(project), actual)
        assertProvisioningCwd(project)
    }

    @Test
    fun legacyAbsoluteSpecKeepsNameWhileCanonicalizingWorkspace() {
        val project = directory("real workspace")
        val specDirectory = directory("legacy project")
        val caller = directory("unrelated caller")
        val link = Files.createSymbolicLink(temp.root.toPath().resolve("workspace link"), project)
        Files.writeString(
            specDirectory.resolve("opencode-web-panel.sbx.yaml"),
            "canonicalDirectory: '$link/.'\nname: legacy-sandbox-name\n",
        )

        val actual = runLauncher(launcher(specDirectory), caller)

        assertEquals(createArgs(project, "legacy-sandbox-name"), actual)
        assertProvisioningCwd(project)
        Files.delete(temp.root.toPath().resolve("log/calls"))
        Files.writeString(
            specDirectory.resolve("opencode-web-panel.sbx.yaml"),
            "canonicalDirectory: '$link/.'\n",
        )
        assertEquals(createArgs(project), runLauncher(launcher(specDirectory), caller))
    }

    @Test
    fun machineLauncherWithoutAdjacentSpecUsesCallerProject() {
        val project = directory("caller project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nname: stale-name\n",
        )

        val actual = runLauncher(launcher(directory("machine bin")), project)

        assertEquals(createArgs(project), actual)
        assertProvisioningCwd(project)
    }

    @Test
    fun machineCopyResolvesRelativeWorkspaceAgainstMachineSpecParent() {
        val project = directory("real workspace")
        val caller = directory("unrelated caller")
        val config = Files.createDirectories(temp.root.toPath().resolve("config/sbx"))
        Files.writeString(
            config.resolve("${SbxCli.sandboxName(caller.toString())}.yaml"),
            "canonicalDirectory: '../../real workspace'\nname: stale-name\n",
        )

        val actual = runLauncher(launcher(directory("machine bin")), caller)

        assertEquals(createArgs(project), actual)
        assertProvisioningCwd(project)
    }

    @Test
    fun protectSandboxFilesOverlaysControlDirectoryNotFiles() {
        val project = directory("project")
        val spec = SbxLaunchSpec.projectSpecPath(project.toString())
        Files.createDirectories(spec.parent)
        Files.writeString(spec, "canonicalDirectory: ./\n")
        val args = runLauncher(launcher(project), project)
        assertEquals(createArgs(project), args)
        assertTrue(args.contains(SbxCli.posixPath(spec.parent.toString()) + ":ro"))
        assertFalse(args.any { it.contains("opencode-sbx.yaml") })
        assertFalse(args.any { it.endsWith("opencode-sbx.sh:ro") })
    }

    @Test
    fun launcherInsideControlDirUsesProjectParent() {
        val project = directory("project")
        val control = Files.createDirectories(project.resolve(SbxCli.PROJECT_CONTROL_DIR))
        Files.writeString(
            control.resolve(SbxLaunchSpec.PROJECT_SPEC_NAME),
            "canonicalDirectory: ./\n",
        )
        val args = runLauncher(launcher(control), project)
        assertEquals(createArgs(project), args)
        assertProvisioningCwd(project)
    }

    @Test
    fun protectSandboxFilesFalseSkipsControlFileOverlays() {
        val project = directory("project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nprotectSandboxFiles: false\n",
        )
        val args = runLauncher(launcher(project), project)
        assertEquals(
            listOf(
                "create",
                "--name",
                SbxCli.sandboxName(project.toString()),
                "--memory",
                "4g",
                "--cpus",
                "2",
                "--publish",
                "4096/tcp4",
                SbxCli.V1_KIT,
                project.toString(),
            ) + persistCreateArgs(project),
            args,
        )
        assertFalse(args.any { it.endsWith(":ro") })
    }

    @Test
    fun protectedKitPathsResolveAliasesWithoutMakingProjectReadOnly() {
        val project = directory("project")
        val control = Files.createDirectories(project.resolve(SbxCli.PROJECT_CONTROL_DIR))
        val kit = directory("external kit")
        Files.createSymbolicLink(project.resolve("kit alias"), kit)
        Files.writeString(
            control.resolve(SbxLaunchSpec.PROJECT_SPEC_NAME),
            "canonicalDirectory: ./\nkits: [., './kit alias', '$kit', ./opencode-sbx/../opencode-sbx]\n",
        )
        val args = runLauncher(launcher(control), project)
        assertEquals(listOf("$control:ro", "$kit:ro"), args.filter { it.endsWith(":ro") })
        assertFalse(args.contains("$project:ro"))
    }

    @Test
    fun sharingMountsHostConfigAsIs() {
        val project = directory("project")
        val shared =
            Files.createDirectories(temp.root.toPath().resolve("home/.config/opencode"))
                .toRealPath()
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nshareHostOpencodeConfig: true\n",
        )
        val script = launcher(project)
        assertEquals(createArgs(project) + "$shared:ro", runLauncher(script, project))
    }

    @Test
    fun sharedAliasUsesAnExplicitSourceAndRefusesAnOlderTargetOnReuse() {
        val project = directory("project")
        val first = directory("first")
        val second = directory("second")
        val config =
            Files.createDirectories(temp.root.toPath().resolve("home/.config"))
                .toRealPath()
                .resolve("opencode")
        Files.createSymbolicLink(config, first)
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nshareHostOpencodeConfig: true\npersistSandboxSessions: false\n",
        )
        val script = launcher(project)
        val bind = "$first:$config:ro"
        assertEquals(bind, runLauncher(script, project).last())
        val name = SbxCli.sandboxName(project.toString())
        val inventory = inventory(name, project, bind)
        val args = runLauncher(script, project, serve = true, lsJson = inventory)
        assertTrue(args.contains("XDG_CONFIG_HOME"))
        assertEquals(
            config.parent.toString(),
            Files.readString(temp.root.toPath().resolve("log/config-home")),
        )
        Files.delete(temp.root.toPath().resolve("log/exec.args"))
        Files.delete(config)
        Files.createSymbolicLink(config, second)
        for (old in listOf(bind, "$config:ro", "$second:$config:ro")) {
            val extras =
                if (old.startsWith("$second:")) listOf("/other:$config/commands") else emptyList()
            runLauncher(
                script,
                project,
                expectedExit = 1,
                lsJson = inventory(name, project, old, *extras.toTypedArray()),
            )
            assertFalse(Files.exists(temp.root.toPath().resolve("log/exec.args")))
        }
    }

    @Test
    fun guestMappingsCannotReplaceThePrimaryWorkspaceOrHideTheStore() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val name = SbxCli.sandboxName(project.toString())
        val store = persistCreateArgs(project).single()
        for (other in
            listOf(
                "/other:$project:ro",
                "$project:/other",
                "/other:$store/sub",
                "$store:/other",
                "/other:$project/.opencode:ro",
                "/other:${project.parent}:ro",
            )) {
            runLauncher(
                launcher(project),
                project,
                "--recreate",
                expectedExit = 1,
                lsJson = inventory(name, project, store, other),
            )
            assertFalse(other, Files.exists(temp.root.toPath().resolve("log/rm.args")))
        }
    }

    @Test
    fun aStoreUnderASymlinkedDataRootIsVerifiedBeforeRecreationAndOnReuse() {
        val project = directory("project")
        val name = SbxCli.sandboxName(project.toString())
        val data =
            Files.createDirectories(temp.root.toPath().resolve("home/.local"))
                .toRealPath()
                .resolve("share")
        val real = directory("installed data")
        val relative = "opencode-web-panel/sbx/$name"
        val script = launcher(project)
        val log = temp.root.toPath().resolve("log")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        Files.createSymbolicLink(data, project)
        runLauncher(script, project, "--recreate", expectedExit = 1, owned = true)
        assertFalse(Files.exists(log.resolve("rm.args")))
        assertFalse(Files.exists(project.resolve(relative)))
        Files.delete(data)
        Files.createSymbolicLink(data, real)
        val bind = "$real/$relative:$data/$relative"
        Files.delete(log.resolve("calls"))
        assertEquals(bind, runLauncher(script, project).last())
        val link =
            runLauncher(script, project, serve = true, lsJson = inventory(name, project, bind))
        assertEquals(
            listOf("opencode-link", "$data/$relative", SbxCli.persistSandboxGuestPath()),
            link.takeLast(3),
        )
        Files.delete(log.resolve("exec.args"))
        Files.delete(data)
        Files.createSymbolicLink(data, directory("other data"))
        Files.createDirectories(data.resolve(relative))
        runLauncher(
            script,
            project,
            "--recreate",
            expectedExit = 1,
            lsJson = inventory(name, project, bind),
        )
        assertFalse(Files.exists(log.resolve("rm.args")))
        assertFalse(Files.exists(log.resolve("exec.args")))
    }

    @Test
    fun anExtraFileAliasMustUseTheResolvedBindForBothTheGuestLinkAndReuse() {
        val project = directory("project")
        val file = Files.writeString(directory("external").resolve("file.txt"), "mounted")
        val alias = Files.createSymbolicLink(project.resolve("link.txt"), file)
        val spec =
            SbxLaunchSpec.defaults(project.toString())
                .copy(
                    persistSandboxSessions = false,
                    extraMounts = listOf(SbxExtraMount("./link.txt", "/home/agent/example", true)),
                )
        val script = launcher(project)
        Files.writeString(project.resolve("opencode-sbx.yaml"), spec.toYaml())
        val mounts = SbxCli.resolveExtraMounts(spec.extraMounts, project.toString())
        val arg = SbxCli.extraMountCreateArgs(mounts, project.toString()).single()
        assertEquals("$file:ro", arg)
        assertEquals(arg, runLauncher(script, project).last())
        val initial = inventory(spec.name, project, arg)
        val link = runLauncher(script, project, serve = true, lsJson = initial)
        assertEquals(
            listOf("opencode-link", file.toString(), "/home/agent/example"),
            link.takeLast(3),
        )
        val exec = temp.root.toPath().resolve("log/exec.args")
        Files.delete(exec)
        Files.delete(alias)
        Files.createSymbolicLink(
            alias,
            Files.writeString(file.resolveSibling("other.txt"), "other"),
        )
        for (stale in listOf(initial, inventory(spec.name, project, "$alias:ro"))) {
            runLauncher(script, project, lsJson = stale, expectedExit = 1)
            assertFalse(Files.exists(exec))
        }
    }

    @Test
    fun aStoreRootChangedDuringInventoryCannotCreateFilesInTheProject() {
        val project = directory("project")
        val home = Files.createDirectories(temp.root.toPath().resolve("home/.local")).toRealPath()
        val data = Files.createSymbolicLink(home.resolve("share"), directory("data"))
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(
            launcher(project),
            project,
            lsJson = "[]",
            retargetOnList = data to project,
            expectedExit = 1,
        )
        assertTrue(Files.isSameFile(data, project))
        assertFalse(Files.exists(project.resolve("opencode-web-panel")))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/create.args")))
    }

    @Test
    fun extraMountAliasesCannotSilentlyMergeWithOtherBindsOnRecreation() {
        val project = directory("project")
        val shared =
            Files.createDirectories(temp.root.toPath().resolve("home/.config/opencode"))
                .toRealPath()
        val docs = directory("docs")
        Files.createSymbolicLink(project.resolve("docs"), docs)
        Files.createSymbolicLink(project.resolve("shared"), shared)
        val script = launcher(project)
        val base =
            SbxLaunchSpec.defaults(project.toString())
                .copy(
                    persistSandboxSessions = false,
                    shareHostOpencodeConfig = true,
                )
        val mount = SbxExtraMount("./docs", "/home/agent/docs", readOnly = true)
        for (mounts in
            listOf(
                listOf(
                    mount,
                    mount.copy(hostPath = docs.toString(), sandboxPath = "/home/agent/other"),
                ),
                listOf(SbxExtraMount("./shared", "./shared")),
            )) {
            val spec = base.copy(extraMounts = mounts)
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                SbxExposure.of(spec, project.toString(), hostConfigDir = shared)
            }
            Files.writeString(project.resolve("opencode-sbx.yaml"), spec.toYaml())
            runLauncher(script, project, "--recreate", expectedExit = 1, owned = true)
            assertFalse(launcherOutput(), Files.exists(temp.root.toPath().resolve("log/rm.args")))
        }
        val links =
            listOf(
                mount,
                mount.copy(hostPath = "$project/./docs", sandboxPath = "/home/agent/other"),
            )
        val spec = base.copy(extraMounts = links)
        SbxExposure.of(spec, project.toString(), hostConfigDir = shared)
        Files.writeString(project.resolve("opencode-sbx.yaml"), spec.toYaml())
        Files.deleteIfExists(temp.root.toPath().resolve("log/calls"))
        assertEquals(1, runLauncher(script, project).count { it == "$docs:ro" })
    }

    @Test
    fun existingSharedSandboxUsesGlobalConfigWithoutHostCredentials() {
        val project = directory("project")
        val home = Files.createDirectories(temp.root.toPath().resolve("home")).toRealPath()
        Files.createDirectories(home.resolve(".config/opencode"))
        val auth = home.resolve(".local/share/opencode/auth.json")
        Files.createDirectories(auth.parent)
        Files.writeString(auth, """{"fixture":{"type":"api","key":"fixture-only"}}""")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nshareHostOpencodeConfig: true\n",
        )
        val name = SbxCli.sandboxName(project.toString())
        val lsJson = inventory(name, project, "${home.resolve(".config/opencode")}:ro")
        val args = runLauncher(launcher(project), project, "--web", serve = true, lsJson = lsJson)
        assertEquals(
            listOf(
                "exec",
                "-e",
                "OPENCODE_SERVER_PASSWORD",
                "-e",
                "OPENCODE_PASSWORD",
                "-e",
                "XDG_CONFIG_HOME",
                "-w",
                project.toString(),
                SbxCli.sandboxName(project.toString()),
                "opencode",
                "serve",
                "--hostname",
                "0.0.0.0",
                "--port",
                "4096",
                "--print-logs",
            ),
            args,
        )
        assertEquals(
            home.resolve(".config").toString(),
            Files.readString(temp.root.toPath().resolve("log/config-home")),
        )
        assertEquals("", Files.readString(temp.root.toPath().resolve("log/auth-content")))
    }

    @Test
    fun sharingRequiresOneReadOnlyConfigWorkspaceBeforeExec() {
        val project = directory("project")
        val shared =
            Files.createDirectories(temp.root.toPath().resolve("home/.config/opencode"))
                .toRealPath()
        val name = SbxCli.sandboxName(project.toString())
        val script = launcher(project)
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nshareHostOpencodeConfig: true\n",
        )
        for (mounts in
            listOf(
                emptyList(),
                listOf(shared.toString()),
                listOf("$shared:ro", shared.toString()),
                listOf("$shared:ro", "$shared:ro"),
                listOf("$shared:ro", "$shared/commands"),
                listOf("$shared:ro", shared.parent.toString()),
            )) {
            val paths = com.google.gson.Gson().toJson(listOf(project.toString()) + mounts)
            runLauncher(
                script,
                project,
                "--cli",
                expectedExit = 1,
                lsJson =
                    """[{"name":"$name","id":"owned","agent":"opencode","workspaces":$paths,"extra":["$shared:ro"]}]""",
            )
            assertTrue(launcherOutput(), launcherOutput().contains("read-only"))
            assertTrue(launcherOutput(), launcherOutput().contains("--recreate"))
        }
        assertFalse(Files.exists(temp.root.toPath().resolve("log/exec.args")))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/rm.args")))
    }

    @Test
    fun sharedConfigIsCheckedAfterCreateEvenForAcp() {
        val project = directory("project")
        val shared =
            Files.createDirectories(temp.root.toPath().resolve("home/.config/opencode"))
                .toRealPath()
        val name = SbxCli.sandboxName(project.toString())
        val script = launcher(project)
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nshareHostOpencodeConfig: true\npersistSandboxSessions: false\n",
        )
        val input = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}\n"
        fun run(config: String, expected: Int) {
            Files.deleteIfExists(temp.root.toPath().resolve("log/create.args"))
            runLauncher(
                script,
                project,
                "acp",
                expectedExit = expected,
                createExit = 0,
                lsJson = "[]",
                afterCreate = inventory(name, project, config),
                acpInput = input,
                mergeErrorStream = false,
            )
        }
        run(shared.toString(), 1)
        assertFalse(Files.exists(temp.root.toPath().resolve("log/exec.args")))
        assertEquals("", launcherOutput())
        run("$shared:ro", 37)
        assertEquals(input, Files.readString(temp.root.toPath().resolve("log/acp-input")))
        assertEquals(
            shared.parent.toString(),
            Files.readString(temp.root.toPath().resolve("log/config-home")),
        )
    }

    @Test
    fun sharedConfigCannotBeHiddenByAnotherMountOrLinkedOverDuringRecreate() {
        val project = directory("project")
        val shared =
            Files.createDirectories(temp.root.toPath().resolve("home/.config/opencode"))
                .toRealPath()
        val extra = directory("extra")
        val script = launcher(project)
        for (guest in
            listOf(
                shared.toString(),
                "${shared.parent}",
                "$shared/commands",
                "${shared.parent}/x/../opencode",
            )) {
            Files.writeString(
                project.resolve("opencode-sbx.yaml"),
                "canonicalDirectory: ./\nshareHostOpencodeConfig: true\nextraMounts:\n  - host: $extra\n    sandbox: $guest\n",
            )
            runLauncher(script, project, "--recreate", expectedExit = 1, owned = true)
            assertTrue(launcherOutput(), launcherOutput().contains("overlap"))
        }
        for (command in listOf("create", "exec", "rm")) assertFalse(
            Files.exists(temp.root.toPath().resolve("log/$command.args")),
        )
    }

    @Test
    fun sharingDisabledDoesNotForwardConfigOrAuthEnvironment() {
        val project = directory("project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nshareHostOpencodeConfig: false\n",
        )
        val args = runLauncher(launcher(project), project, "--web", serve = true)
        assertFalse(args.contains("XDG_CONFIG_HOME"))
        assertFalse(args.contains("OPENCODE_AUTH_CONTENT"))
        assertFalse(args.contains("XDG_DATA_HOME"))
    }

    @Test
    fun launcherNeverForwardsHostApiKeysOrOAuthTokens() {
        val project = directory("project")
        val home = Files.createDirectories(temp.root.toPath().resolve("home")).toRealPath()
        Files.createDirectories(home.resolve(".config/opencode"))
        val auth = home.resolve(".local/share/opencode/auth.json")
        Files.createDirectories(auth.parent)
        Files.writeString(
            auth,
            """{"openai":{"type":"oauth","access":"host-access","refresh":"host-refresh"},"fixture":{"type":"api","key":"fixture-only"}}""",
        )
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nshareHostOpencodeConfig: true\n",
        )
        val name = SbxCli.sandboxName(project.toString())
        runLauncher(
            launcher(project),
            project,
            serve = true,
            lsJson = inventory(name, project, "${home.resolve(".config/opencode")}:ro"),
        )
        val forwarded = Files.readString(temp.root.toPath().resolve("log/auth-content"))
        assertEquals("", forwarded)
    }

    @Test
    fun unixLauncherIsValidBashAndDocumentsCliAndWeb() {
        val script = launcher(directory("machine bin"))
        val syntax = ProcessBuilder("/bin/bash", "-n", script.toString()).start()
        assertTrue(syntax.waitFor(5, TimeUnit.SECONDS))
        assertEquals(0, syntax.exitValue())
        val text = Files.readString(script)
        assertTrue(text.contains("./opencode-sbx/opencode-sbx.sh [project]"))
        assertTrue(text.contains("./opencode-sbx/opencode-sbx.sh --web"))
        assertTrue(text.contains("./opencode-sbx/opencode-sbx.sh acp"))
        assertTrue(text.contains("--sbx-directory DIR"))
        assertTrue(text.contains("--oc-args"))
        assertFalse(text.contains("Generated OPENCODE_SERVER_PASSWORD"))
        assertFalse(text.contains("openssl rand"))
        assertFalse(text.contains(" \"\$SBX\" run"))
        assertFalse(text.contains("run -d"))
    }

    @Test
    fun sbxHelpListsLauncherOptionsWithoutInvokingSbx() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        assertEquals(
            emptyList<String>(),
            runLauncher(launcher(project), project, "--sbx-help", expectedExit = 0),
        )
        val output = launcherOutput()
        assertTrue(output, output.contains("--cli"))
        assertTrue(output, output.contains("--web"))
        assertTrue(output, output.contains("--acp"))
        assertTrue(output, output.contains("--oc-args"))
        assertTrue(output, output.contains("--sbx-directory"))
        assertTrue(output, output.contains("sbx exec"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/calls")))
    }

    @Test
    fun nativeHelpAndVersionAreForwardedToOpenCode() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")

        assertEquals(
            listOf("opencode", "--help"),
            runLauncher(launcher(project), project, "--help", serve = true).takeLast(2),
        )
        assertEquals(
            listOf("opencode", "--version"),
            runLauncher(launcher(project), project, "--version", serve = true).takeLast(2),
        )
    }

    @Test
    fun cliAndWebTogetherPrintsUsage() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(launcher(project), project, "--cli", "--web", expectedExit = 2)
        assertTrue(launcherOutput().contains("Usage:"))
    }

    @Test
    fun acpAndWebTogetherPrintsUsage() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(launcher(project), project, "--acp", "--web", expectedExit = 2)
        assertTrue(launcherOutput().contains("Usage:"))
    }

    @Test
    fun acpAndCliTogetherPrintsUsage() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(launcher(project), project, "--acp", "--cli", expectedExit = 2)
        assertTrue(launcherOutput().contains("Usage:"))
    }

    @Test
    fun cliCreateUsesSameSandboxAsWeb() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val script = launcher(project)
        assertEquals(createArgs(project), runLauncher(script, project, "--cli"))
        assertProvisioningCwd(project)
    }

    @Test
    fun existingSandboxCliStartsTuiNotServe() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val args = runLauncher(launcher(project), project, "--cli", serve = true)
        assertEquals(
            listOf(
                "exec",
                "-i",
                "-w",
                project.toString(),
                SbxCli.sandboxName(project.toString()),
                "opencode",
            ),
            args,
        )
        assertFalse(args.contains("serve"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/health-checked")))
    }

    @Test
    fun runningSandboxDefaultsToTuiAndForwardsNativeArguments() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val script = launcher(project)

        val tui = runLauncher(script, project, serve = true)
        assertEquals(
            listOf(
                "exec",
                "-i",
                "-w",
                project.toString(),
                SbxCli.sandboxName(project.toString()),
                "opencode",
            ),
            tui,
        )
        assertFalse(Files.readAllLines(temp.root.toPath().resolve("log/calls")).contains("create"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/health-checked")))

        val run =
            runLauncher(
                script,
                project,
                "run",
                "two words",
                "--model",
                "fixture/model",
                serve = true,
            )
        assertEquals(
            listOf("opencode", "run", "two words", "--model", "fixture/model"),
            run.takeLast(5),
        )
        assertFalse(run.contains("serve"))
    }

    @Test
    fun nativeProjectPathResolvesFromCallerInsteadOfSandboxWorkingDirectory() {
        val project = directory("project")
        val caller = directory("caller")
        val app = Files.createDirectory(project.resolve("app"))
        Files.createSymbolicLink(caller.resolve("project link"), app)
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nworkingDirectory: ./app\n",
        )

        val args = runLauncher(launcher(project), caller, "./project link", "-c", serve = true)
        assertEquals(listOf("opencode", app.toString(), "-c"), args.takeLast(3))
    }

    @Test
    fun nativeServeKeepsItsOwnFlagsInsteadOfStartingManagedWeb() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")

        val args = runLauncher(launcher(project), project, "serve", "--port", "5000", serve = true)
        assertEquals(listOf("opencode", "serve", "--port", "5000"), args.takeLast(4))
        assertFalse(args.contains("-i"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/health-checked")))
    }

    @Test
    fun existingSandboxAcpStartsStdioWithoutTty() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val args = runLauncher(launcher(project), project, "--acp", serve = true)
        assertEquals(
            listOf(
                "exec",
                "-i",
                "-w",
                project.toString(),
                SbxCli.sandboxName(project.toString()),
                "opencode",
                "acp",
            ),
            args,
        )
        assertFalse(args.contains("-t"))
        assertFalse(args.contains("serve"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/health-checked")))
    }

    @Test
    fun acpDoesNotGenerateOrForwardServerPassword() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val args =
            runLauncher(launcher(project), project, "--acp", serve = true, serverPassword = null)
        assertFalse(args.contains("OPENCODE_SERVER_PASSWORD"))
        assertFalse(launcherOutput().contains("Generated OPENCODE_SERVER_PASSWORD"))
    }

    @Test
    fun acpKeepsFirstRequestAndReservesStdoutDuringSetup() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val name = SbxCli.sandboxName(project.toString())
        val persist = persistCreateArgs(project, name).single()
        val request = """{"jsonrpc":"2.0","id":1,"method":"initialize"}""" + "\n"
        runLauncher(
            launcher(project),
            project,
            "--acp",
            serve = true,
            mergeErrorStream = false,
            acpInput = request,
            // The persist relink is a setup exec that writes to stdout.
            lsJson = inventory(name, project, persist),
        )
        val log = temp.root.toPath().resolve("log")
        assertEquals("", Files.readString(log.resolve("setup-input")))
        assertEquals(request, Files.readString(log.resolve("acp-input")))
        assertEquals("""{"jsonrpc":"2.0","id":1,"result":{}}""" + "\n", launcherOutput())
        assertTrue(
            Files.readString(temp.root.toPath().resolve("launcher-error.txt"))
                .contains("Preparing sandbox"),
        )
    }

    @Test
    fun nativeAcpCommandKeepsTheFirstRequestWithoutDuplicatingTheSubcommand() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val request = """{"jsonrpc":"2.0","id":1,"method":"initialize"}""" + "\n"

        val args =
            runLauncher(
                launcher(project),
                project,
                "acp",
                serve = true,
                mergeErrorStream = false,
                acpInput = request,
            )
        assertEquals(listOf("opencode", "acp"), args.takeLast(2))
        assertFalse(args.contains("-t"))
        assertEquals("", Files.readString(temp.root.toPath().resolve("log/setup-input")))
        assertEquals(request, Files.readString(temp.root.toPath().resolve("log/acp-input")))
        assertEquals("""{"jsonrpc":"2.0","id":1,"result":{}}""" + "\n", launcherOutput())
    }

    @Test
    fun openCodeTwoServesDockersKitBinaryFromPath() {
        val project = directory("project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nopenCodeVersion: 2.x\n",
        )
        val args =
            runLauncher(
                launcher(project),
                project,
                "--web",
                serve = true,
                guestVersion = "opencode v2.3.0",
            )
        assertEquals(
            listOf(
                "exec",
                "-e",
                "OPENCODE_SERVER_PASSWORD",
                "-e",
                "OPENCODE_PASSWORD",
                "-w",
                project.toString(),
                SbxCli.sandboxName(project.toString()),
                "opencode",
                "serve",
                "--hostname",
                "0.0.0.0",
                "--port",
                "4096",
                "--print-logs",
            ),
            args,
        )
        assertEquals("", Files.readString(temp.root.toPath().resolve("log/config-content")))
        assertEquals(
            listOf("probe"),
            Files.readAllLines(temp.root.toPath().resolve("log/version-probes")),
        )
    }

    @Test
    fun eachVersionCreatesFromItsOwnDockerKit() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        assertTrue(runLauncher(launcher(project), project).contains(SbxCli.V1_KIT))
        temp.root.toPath().resolve("log").toFile().deleteRecursively()
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\ninstallOpenCodeV2: true\n",
        )
        val v2 = runLauncher(launcher(project), project)
        assertEquals(
            listOf("opencode", project.toString()),
            v2.drop(v2.indexOf("opencode")).take(2),
        )
        assertFalse(v2.contains(SbxCli.V1_KIT))
        assertFalse(
            "A new VM needs no version probe",
            Files.exists(temp.root.toPath().resolve("log/version-probes")),
        )
    }

    @Test
    fun pinnedImageCreatesFromThatTagOrDigestLikeThePlugin() {
        val project = directory("project")
        val digest = "sha256:" + "0123456789abcdef".repeat(4)
        for (image in listOf("2.2.7", digest)) {
            temp.root.toPath().resolve("log").toFile().deleteRecursively()
            val yaml = "canonicalDirectory: ./\nopenCodeVersion: 2.x\nopenCodeImage: $image\n"
            Files.writeString(project.resolve("opencode-sbx.yaml"), yaml)
            val spec = SbxLaunchSpec.parseYaml(yaml)!!
            val args = runLauncher(launcher(project), project)
            val agent = SbxCli.agentFor(spec.openCodeVersion, spec.openCodeImage)
            assertEquals(listOf(agent, project.toString()), args.drop(args.indexOf(agent)).take(2))
            assertFalse(args.contains(SbxCli.AGENT))
        }
    }

    @Test
    fun existingSandboxOfTheOtherVersionMustBeRecreated() {
        val project = directory("project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nopenCodeVersion: 2.x\n",
        )
        runLauncher(
            launcher(project),
            project,
            serve = true,
            expectedExit = 1,
            guestVersion = "1.19.5",
        )
        assertTrue(launcherOutput().contains("runs OpenCode 1.x, but"))
        assertTrue(launcherOutput().contains("--recreate"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/exec.args")))

        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(
            launcher(project),
            project,
            serve = true,
            expectedExit = 1,
            guestVersion = "opencode v2.3.0",
        )
        assertTrue(launcherOutput().contains("runs OpenCode 2.x, but"))
    }

    @Test
    fun authCommandDoesNotInjectProviderConfiguration() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val args =
            runLauncher(
                launcher(project),
                project,
                "--cli",
                "--oc-args",
                "auth",
                "login",
                "openai",
                serve = true,
            )
        assertFalse(args.contains("OPENCODE_CONFIG_CONTENT"))
        assertEquals(listOf("opencode", "auth", "login", "openai"), args.takeLast(4))
        assertEquals("", Files.readString(temp.root.toPath().resolve("log/config-content")))
    }

    @Test
    fun sandboxWithThePluginInstalledOpenCodeMustBeRecreatedFor2x() {
        val project = directory("project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nopenCodeVersion: 2.x\n",
        )
        val name = SbxCli.sandboxName(project.toString())
        val legacy = legacyOpenCodeFixture(project).parent.parent.toRealPath()
        runLauncher(
            launcher(project),
            project,
            serve = true,
            expectedExit = 1,
            lsJson = inventory(name, project, legacy.toString()),
        )
        assertTrue(launcherOutput().contains("--recreate"))
        assertTrue(Files.exists(legacy))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/exec.args")))

        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val args =
            runLauncher(
                launcher(project),
                project,
                "--version",
                serve = true,
                lsJson = inventory(name, project, legacy.toString()),
            )
        assertEquals(
            "1.x never launched that copy",
            listOf("opencode", "--version"),
            args.takeLast(2),
        )
    }

    @Test
    fun sbxWithoutDockersOpenCodeKitIsRefusedBeforeProvisioning() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(
            launcher(project),
            project,
            expectedExit = 1,
            sbxVersion = "sbx version v0.49.1 c5b19951af",
        )
        assertTrue(launcherOutput().contains("0.49.1 is too old"))
        assertTrue(launcherOutput().contains(SbxCli.MINIMUM_SBX_VERSION))
        assertEquals(
            listOf("version"),
            Files.readAllLines(temp.root.toPath().resolve("log/calls")),
        )
    }

    @Test
    fun unreadableSbxVersionDoesNotBlockTheLauncher() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        assertEquals(createArgs(project), runLauncher(launcher(project), project, sbxVersion = ""))
    }

    @Test
    fun existingSandboxWebFlagStartsServe() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val args =
            runLauncher(
                launcher(project),
                project,
                "--web",
                serve = true,
                cliPassword = "cli-test-only",
            )
        assertEquals(
            listOf(
                "exec",
                "-e",
                "OPENCODE_SERVER_PASSWORD",
                "-e",
                "OPENCODE_PASSWORD",
                "-w",
                project.toString(),
                SbxCli.sandboxName(project.toString()),
                "opencode",
                "serve",
                "--hostname",
                "0.0.0.0",
                "--port",
                "4096",
                "--print-logs",
            ),
            args,
        )
        val log = temp.root.toPath().resolve("log")
        assertTrue(Files.exists(log.resolve("health-checked")))
        assertEquals("cli-test-only\ncli-test-only\n", Files.readString(log.resolve("passwords")))
        assertEquals(
            "user = \"opencode:cli-test-only\"\n",
            Files.readString(log.resolve("curl-config")),
        )
        assertFalse(launcherOutput().contains("cli-test-only"))
    }

    @Test
    fun webDoesNotGeneratePasswordWhenUnset() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val args =
            runLauncher(launcher(project), project, "--web", serve = true, serverPassword = null)
        assertFalse(args.contains("OPENCODE_SERVER_PASSWORD"))
        assertFalse(launcherOutput().contains("Generated OPENCODE_SERVER_PASSWORD"))
        assertTrue(Files.exists(temp.root.toPath().resolve("log/health-checked")))
    }

    @Test
    fun openCode2WebGeneratesOnePasswordForServeAndHealthCheck() {
        val project = directory("project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nopenCodeVersion: 2.x\n",
        )
        val args =
            runLauncher(
                launcher(project),
                project,
                "--web",
                serve = true,
                serverPassword = null,
                cliHealth = true,
            )
        val log = temp.root.toPath().resolve("log")
        val (legacy, current) = Files.readAllLines(log.resolve("passwords"))
        assertTrue(current.matches(Regex("[0-9a-f]{48}")))
        assertEquals(current, legacy)
        assertEquals("user = \"opencode:$current\"\n", Files.readString(log.resolve("curl-config")))
        assertTrue(launcherOutput().contains("temporary web password (user opencode): $current"))
        assertFalse(args.any { it.contains(current) })
    }

    @Test
    fun extraArgsAfterDashDashGoToCli() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val cli =
            runLauncher(
                launcher(project),
                project,
                "--cli",
                "--oc-args",
                "--continue",
                serve = true,
            )
        assertEquals("--continue", cli.last())
        assertFalse(cli.contains("serve"))
        assertFalse(cli.contains("OPENCODE_SERVER_PASSWORD"))
    }

    @Test
    fun extraArgsAfterDashDashGoToAcp() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val acp =
            runLauncher(
                launcher(project),
                project,
                "--acp",
                "--oc-args",
                "--print-logs",
                serve = true,
            )
        assertEquals(listOf("opencode", "acp", "--print-logs"), acp.takeLast(3))
        assertFalse(acp.contains("-t"))
        assertFalse(acp.contains("OPENCODE_SERVER_PASSWORD"))
    }

    @Test
    fun extraArgsAfterDashDashGoToWebServe() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val web =
            runLauncher(
                launcher(project),
                project,
                "--web",
                "--oc-args",
                "--print-logs",
                serve = true,
            )
        assertEquals(
            listOf(
                "serve",
                "--hostname",
                "0.0.0.0",
                "--port",
                "4096",
                "--print-logs",
                "--print-logs",
            ),
            web.takeLast(7),
        )
    }

    @Test
    fun separatorPassesLauncherLookingFlagsToOpenCode() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")

        val args = runLauncher(launcher(project), project, "--", "--web", serve = true)
        assertEquals(listOf("opencode", "--web"), args.takeLast(2))
        assertFalse(args.contains("serve"))
    }

    @Test
    fun sharingConfigForwardsEnvironmentToCli() {
        val project = directory("project")
        val home = Files.createDirectories(temp.root.toPath().resolve("home")).toRealPath()
        Files.createDirectories(home.resolve(".config/opencode"))
        val auth = home.resolve(".local/share/opencode/auth.json")
        Files.createDirectories(auth.parent)
        Files.writeString(auth, """{"fixture":{"type":"api","key":"fixture-only"}}""")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nshareHostOpencodeConfig: true\n",
        )
        val lsJson =
            inventory(
                SbxCli.sandboxName(project.toString()),
                project,
                "${home.resolve(".config/opencode")}:ro",
            )
        val args = runLauncher(launcher(project), project, "--cli", serve = true, lsJson = lsJson)
        assertEquals(
            listOf(
                "exec",
                "-i",
                "-e",
                "XDG_CONFIG_HOME",
                "-w",
                project.toString(),
                SbxCli.sandboxName(project.toString()),
                "opencode",
            ),
            args,
        )
        assertEquals(
            home.resolve(".config").toString(),
            Files.readString(temp.root.toPath().resolve("log/config-home")),
        )
        assertEquals("", Files.readString(temp.root.toPath().resolve("log/auth-content")))
    }

    @Test
    fun rmRemovesSandboxWithoutStartingOpencode() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val args =
            runLauncher(
                launcher(project),
                project,
                "--rm",
                expectedExit = 0,
                resultCommand = "rm",
                owned = true,
            )
        assertEquals(listOf("rm", "--force", SbxCli.sandboxName(project.toString())), args)
        assertTrue(launcherOutput().contains("Removed sandbox"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/exec.args")))
    }

    @Test
    fun removalRechecksTheOpenCodeVmIdAndWorkspaceBeforeTouchingTheVmOrHostFiles() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val script = launcher(project)
        val binary = legacyOpenCodeFixture(project)
        val name = SbxCli.sandboxName(project.toString())
        val owned = """[{"id":"one","agent":"opencode","name":"$name","workspaces":["$project"]}]"""
        val log = temp.root.toPath().resolve("log")
        for (next in
            listOf(
                owned.replace("\"one\"", "\"two\""),
                owned.replace("\"one\"", "null"),
                owned.replace("\"opencode\"", "\"other\""),
                owned.replace("$project", "/elsewhere"),
                "[]",
            )) {
            for (mode in listOf("--rm", "--recreate")) {
                Files.deleteIfExists(log.resolve("ls.args"))
                runLauncher(
                    script,
                    project,
                    mode,
                    lsJson = owned,
                    afterList = next,
                    expectedExit = 1,
                )
                assertFalse(Files.exists(log.resolve("rm.args")))
                assertFalse(Files.exists(log.resolve("create.args")))
                assertEquals("guest-binary", Files.readString(binary))
            }
        }
    }

    @Test
    fun foreignAgentAndIncompleteIdentityCannotBeUsedAsAnOpenCodeVm() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val script = launcher(project)
        val name = SbxCli.sandboxName(project.toString())
        for (fields in
            listOf(
                """"id":"one","agent":"other"""",
                """"agent":"opencode"""",
                """"id":"one"""",
                """"id":"","agent":"opencode"""",
            )) {
            val inventory = """[{"name":"$name",$fields,"workspaces":["$project"]}]"""
            for (mode in listOf("--cli", "--rm", "--recreate")) {
                runLauncher(script, project, mode, lsJson = inventory, expectedExit = 1)
            }
        }
        for (command in listOf("create", "exec", "rm")) assertFalse(
            Files.exists(temp.root.toPath().resolve("log/$command.args")),
        )
    }

    @Test
    fun aReplacementVmCannotReceiveTheUserInputEvenWithoutAnySharedMounts() {
        val project = directory("project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\npersistSandboxSessions: false\n",
        )
        val script = launcher(project)
        val vm = inventory(SbxCli.sandboxName(project.toString()), project)
        val log = temp.root.toPath().resolve("log")
        for (mode in listOf("--cli", "--acp", "--web")) {
            Files.deleteIfExists(log.resolve("ls.args"))
            runLauncher(
                script,
                project,
                mode,
                expectedExit = 1,
                lsJson = vm,
                afterList = vm.replace("\"owned\"", "\"replacement\""),
                acpInput = "request\n",
            )
            assertTrue(Files.exists(log.resolve("version-probes")))
            assertFalse(Files.exists(log.resolve("exec.args")))
            assertFalse(Files.exists(log.resolve("health-checked")))
        }
    }

    @Test
    fun rmDoesNotDeleteWhenNameAndWorkspaceAreInDifferentEntries() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val name = SbxCli.sandboxName(project.toString())
        val lsJson =
            """{"sandboxes":[{"name":"$name","id":"one","agent":"opencode","workspaces":["/other/project"]},{"name":"other-box","workspaces":["$project"]}]}"""
        runLauncher(launcher(project), project, "--rm", expectedExit = 1, lsJson = lsJson)
        assertFalse(Files.exists(temp.root.toPath().resolve("log/rm.args")))
        assertTrue(launcherOutput().contains("no owned sandbox"))
    }

    @Test
    fun launcherOnlyAcceptsAnUnambiguousDirectWorkspaceInTheNamedRow() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val name = SbxCli.sandboxName(project.toString())
        val script = launcher(project)
        for (entry in
            listOf(
                """"metadata":["$project"],"workspaces":["/other"]""",
                """"workspaces":["/other"],"nested":{"workspaces":["$project"]}""",
                """"workspaces":[["$project"]]""",
                """"workspaces":["$project",null]""",
                """"workspaces":["$project","$project:ro"]""",
                """"workspaces":["$project","$project:rw"]""",
                """"workspaces":["$project","$project/.:ro"]""",
                """"workspaces":["$project","relative"]""",
                """"workspaces":["$project"]},{"name":"$name","workspaces":["/other"]""",
            )) {
            val inventory = """[{"name":"$name","id":"one","agent":"opencode",$entry}]"""
            for (mode in listOf("--rm", "--recreate", "--cli")) runLauncher(
                script,
                project,
                mode,
                expectedExit = 1,
                lsJson = inventory,
            )
        }
        for (command in listOf("create", "exec", "rm")) assertFalse(
            Files.exists(temp.root.toPath().resolve("log/$command.args")),
        )
    }

    @Test
    fun launcherAcceptsPrettyPrintedGoWorkspaceStringsWithPunctuation() {
        val project = directory("project \"A&B\" <works> ☃")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val name = SbxCli.sandboxName(project.toString())
        val encoded = com.google.gson.Gson().toJson(project.toString())
        val inventory =
            """
            [{"name":"$name", "id":"one", "agent":"opencode", "workspaces": [
              "/other", $encoded
            ]}]
        """
                .trimIndent()
        val args =
            runLauncher(launcher(project), project, "--cli", serve = true, lsJson = inventory)
        assertTrue(args.contains(project.toString()))
    }

    @Test
    fun recreateDoesNotRemoveUnownedNameMatch() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val name = SbxCli.sandboxName(project.toString())
        val lsJson = inventory(name, Path.of("/other/project"))
        val binary = legacyOpenCodeFixture(project)
        runLauncher(
            launcher(project),
            project,
            "--recreate",
            serve = true,
            expectedExit = 1,
            lsJson = lsJson,
        )
        assertFalse(Files.exists(temp.root.toPath().resolve("log/rm.args")))
        assertEquals("guest-binary", Files.readString(binary))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/exec.args")))
    }

    @Test
    fun failedRecreateKeepsLegacyOpenCodeAndDoesNotLaunch() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val binary = legacyOpenCodeFixture(project)
        runLauncher(
            launcher(project),
            project,
            "--recreate",
            owned = true,
            expectedExit = 1,
            removeExit = 9,
        )
        assertEquals("guest-binary", Files.readString(binary))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/exec.args")))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/create.args")))
    }

    @Test
    fun recreateWithUnknownInventoryKeepsLegacyOpenCode() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val binary = legacyOpenCodeFixture(project)
        runLauncher(
            launcher(project),
            project,
            "--recreate",
            expectedExit = 1,
            lsJson = "daemon unavailable",
        )
        assertEquals("guest-binary", Files.readString(binary))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/create.args")))
    }

    @Test
    fun recreateCleansOnlyTheLegacyBinaryAndLeavesUnrelatedOrLinkedFilesAlone() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val script = launcher(project)
        val binary = legacyOpenCodeFixture(project)
        fun recreate() =
            runLauncher(
                script,
                project,
                "--recreate",
                expectedExit = 23,
                createExit = 23,
                lsJson = "[]",
            )
        val other = Files.writeString(binary.resolveSibling("keep"), "other")
        recreate()
        assertTrue(Files.notExists(binary))
        assertEquals("other", Files.readString(other))
        Files.writeString(binary, "unrelated")
        val legacy = binary.parent.parent
        for (component in listOf(binary.parent, legacy, legacy.parent, legacy.parent.parent)) {
            val target = Files.move(component, project.resolveSibling("other"))
            Files.createSymbolicLink(component, target)
            try {
                recreate()
                assertEquals(component.toString(), "unrelated", Files.readString(binary))
            } finally {
                Files.deleteIfExists(component)
                Files.move(target, component)
            }
        }
    }

    @Test
    fun recreateVerifiedMissingVmDropsLegacyOpenCodeBeforeCreate() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val binary = legacyOpenCodeFixture(project)
        runLauncher(
            launcher(project),
            project,
            "--recreate",
            expectedExit = 23,
            createExit = 23,
            lsJson = """{"sandboxes":[]}""",
        )
        assertFalse(Files.exists(binary))
        assertTrue(Files.exists(temp.root.toPath().resolve("log/create.args")))
    }

    @Test
    fun recreateStopsIfTheNameIsTakenBeforeCreation() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val binary = legacyOpenCodeFixture(project)
        runLauncher(
            launcher(project),
            project,
            "--recreate",
            expectedExit = 1,
            lsJson = "[]",
            afterList = inventory(SbxCli.sandboxName(project.toString()), project),
        )
        assertEquals("guest-binary", Files.readString(binary))
        for (command in listOf("create", "exec", "rm")) assertFalse(
            Files.exists(temp.root.toPath().resolve("log/$command.args")),
        )
    }

    /** Binary that releases before Docker's OpenCode kit installed for a sandbox. */
    private fun legacyOpenCodeFixture(project: Path): Path {
        val binary =
            temp.root
                .toPath()
                .resolve("home/.local/share/opencode-web-panel/sbx-opencode")
                .resolve(SbxCli.sandboxName(project.toString()))
                .resolve("bin/opencode")
        Files.createDirectories(binary.parent)
        return Files.writeString(binary, "guest-binary")
    }

    @Test
    fun persistReplaceRequiresThisSandboxWorkspace() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val name = SbxCli.sandboxName(project.toString())
        val persist = persistCreateArgs(project, name).single()
        val lsJson =
            """{"sandboxes":[{"name":"$name","id":"one","agent":"opencode","workspaces":["$project"]},{"name":"other-box","workspaces":["$persist"]}]}"""
        val args = runLauncher(launcher(project), project, "--web", serve = true, lsJson = lsJson)
        assertFalse(args.contains("opencode-link"))
        assertTrue(args.contains("serve"))
    }

    @Test
    fun newlyCreatedVmNeedsOneVerifiedWritableStoreBeforeAnyGuestSetup() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val script = launcher(project)
        val name = SbxCli.sandboxName(project.toString())
        val persist = persistCreateArgs(project, name).single()
        val alias =
            Files.createSymbolicLink(project.resolveSibling("other-store"), Path.of(persist))
        val log = temp.root.toPath().resolve("log")
        for (workspaces in
            listOf(
                listOf(project.toString()),
                listOf(persist),
                listOf(project.toString(), "$persist:ro"),
                listOf(project.toString(), persist, "$persist:ro"),
                listOf(project.toString(), persist, "$persist/."),
                listOf(project.toString(), persist, alias.toString()),
                listOf(project.toString(), persist, "$persist/child"),
                listOf(project.toString(), persist, SbxCli.persistSandboxGuestPath()),
            )) {
            Files.deleteIfExists(log.resolve("create.args"))
            val paths = workspaces.joinToString(",") { "\"$it\"" }
            val inventory =
                """[{"id":"created","name":"$name","agent":"opencode","workspaces":[$paths]}]"""
            runLauncher(script, project, createExit = 0, afterCreate = inventory, expectedExit = 1)
            assertTrue(launcherOutput(), Files.exists(log.resolve("create.args")))
            assertFalse(launcherOutput(), Files.exists(log.resolve("exec.args")))
            assertFalse(Files.exists(log.resolve("rm.args")))
        }
        val created = inventory(name, project, persist)
        Files.deleteIfExists(log.resolve("create.args"))
        val link =
            runLauncher(
                script,
                project,
                createExit = 0,
                afterCreate = created,
                resultCommand = "exec",
            )
        assertEquals(
            listOf("opencode-link", persist, SbxCli.persistSandboxGuestPath()),
            link.takeLast(3),
        )
        assertEquals(SbxCli.extraMountLinkScript(true), link[link.indexOf("-c") + 1])
    }

    @Test
    fun storeVerificationRejectsAReplacementBeforeRelinking() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val name = SbxCli.sandboxName(project.toString())
        val persist = persistCreateArgs(project, name).single()
        val owned = inventory(name, project, persist)
        val log = temp.root.toPath().resolve("log")
        for (next in
            listOf(
                owned.replace("owned", "other"),
                owned.replace(persist, "$persist:ro"),
                owned.replace(project.toString(), "/elsewhere"),
                "[]",
            )) {
            Files.deleteIfExists(log.resolve("ls.args"))
            runLauncher(
                launcher(project),
                project,
                expectedExit = 1,
                lsJson = owned,
                afterList = next,
            )
            assertTrue(launcherOutput(), launcherOutput().contains("identity and mounts"))
            assertFalse(Files.exists(log.resolve("exec.args")))
            assertFalse(Files.exists(log.resolve("rm.args")))
        }
    }

    @Test
    fun failedCopyKeepsTheOriginalAndPreventsPartialDataFromBeingUsedOnRetry() {
        val project = directory("project")
        val store = Path.of(persistCreateArgs(project).single())
        val data = directory("guest")
        val original = Files.writeString(data.resolve("conversation"), "original")
        val body = SbxCli.extraMountLinkScript(true)
        fun attempt(mounted: Boolean): String {
            // The Linux guest supplies mountpoint and readlink -m. Use a real directory here
            // and simulate a copy that runs out of space after writing one file.
            val script =
                """
                mountpoint() { $mounted; }
                readlink() { (cd -P -- "${'$'}3" && pwd -P); }
                cp() { echo partial > "${'$'}4/fragment"; return 1; }
                """
                    .trimIndent() + "\n" + body
            val process =
                ProcessBuilder("/bin/sh", "-c", script, "guest", store.toString(), data.toString())
                    .redirectErrorStream(true)
                    .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(output, 1, process.waitFor())
            assertFalse(Files.isSymbolicLink(data))
            assertEquals("original", Files.readString(original))
            return output
        }
        assertTrue(attempt(false).contains("writable mount"))
        assertFalse(Files.exists(store.resolve(".ocwp-copy-pending")))
        val failed = attempt(true)
        assertTrue(failed, Files.exists(store.resolve("fragment")))
        assertTrue(attempt(true).contains("earlier copy"))
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(launcher(project), project, "--recreate", expectedExit = 1, owned = true)
        assertTrue(launcherOutput(), launcherOutput().contains(".ocwp-copy-pending"))
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\npersistSandboxSessions: false\n",
        )
        runLauncher(
            launcher(project),
            project,
            "--recreate",
            expectedExit = 1,
            lsJson = inventory(SbxCli.sandboxName(project.toString()), project, store.toString()),
        )
        assertTrue(launcherOutput(), launcherOutput().contains(".ocwp-copy-pending"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/rm.args")))
    }

    @Test
    fun reuseRequiresTheInstalledStoreEvenWhenPersistenceIsTurnedOff() {
        val project = directory("project")
        val name = SbxCli.sandboxName(project.toString())
        val store = Path.of(persistCreateArgs(project, name).single())
        val script = launcher(project)
        val log = temp.root.toPath().resolve("log")
        val moved = directory("other-data").resolve("sbx/$name")
        for (enabled in listOf(false, true)) {
            Files.writeString(
                project.resolve("opencode-sbx.yaml"),
                "canonicalDirectory: ./\npersistSandboxSessions: $enabled\n",
            )
            Files.createDirectories(store)
            for (mode in listOf("--cli", "--recreate")) {
                runLauncher(
                    script,
                    project,
                    mode,
                    expectedExit = 1,
                    lsJson = inventory(name, project, moved.toString()),
                )
                assertTrue(launcherOutput(), launcherOutput().contains("storage folder"))
            }
            runLauncher(
                script,
                project,
                expectedExit = 1,
                lsJson = inventory(name, project, store.toString(), "$store:ro"),
            )
            Files.delete(store)
            runLauncher(
                script,
                project,
                expectedExit = 1,
                lsJson = inventory(name, project, store.toString()),
            )
            assertFalse(Files.exists(store))
            assertFalse(Files.exists(log.resolve("exec.args")))
            assertFalse(Files.exists(log.resolve("version-probes")))
            assertFalse(Files.exists(log.resolve("rm.args")))
        }
    }

    @Test
    fun disablingPersistenceCannotOverwriteAnInstalledGuestLink() {
        val project = directory("project")
        val docs = Files.createDirectory(project.resolve("docs"))
        val name = SbxCli.sandboxName(project.toString())
        val store = persistCreateArgs(project, name).single()
        val inventory = inventory(name, project, docs.toString(), store)
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\npersistSandboxSessions: false\nextraMounts:\n  - host: $docs\n    sandbox: ${SbxCli.persistSandboxGuestPath()}\n",
        )
        for (mode in listOf("--cli", "--recreate")) {
            runLauncher(launcher(project), project, mode, expectedExit = 1, lsJson = inventory)
            assertTrue(
                launcherOutput(),
                launcherOutput().contains("overlaps the sandbox conversation storage"),
            )
            assertFalse(Files.exists(temp.root.toPath().resolve("log/exec.args")))
            assertFalse(Files.exists(temp.root.toPath().resolve("log/rm.args")))
        }
    }

    @Test
    fun recreateKeepsTheOldVmWhenALocalKitIsMissing() {
        val project = directory("project")
        for (protect in listOf(false, true)) {
            Files.writeString(
                project.resolve("opencode-sbx.yaml"),
                "canonicalDirectory: ./\nprotectSandboxFiles: $protect\nkits: [./missing-kit]\n",
            )
            runLauncher(launcher(project), project, "--recreate", expectedExit = 1, owned = true)
            assertTrue(launcherOutput(), launcherOutput().contains("missing-kit"))
            assertFalse(Files.exists(temp.root.toPath().resolve("log/rm.args")))
            assertFalse(Files.exists(temp.root.toPath().resolve("log/create.args")))
        }
    }

    @Test
    fun recreateRejectsInvalidOrRetargetedKitPathsBeforeRemoval() {
        val project = directory("project")
        val first = directory("one")
        val second = directory("two")
        val link = Files.createSymbolicLink(project.resolve("kit"), first)
        val script = launcher(project)
        val invalid = Files.writeString(project.resolve("kit.txt"), "not an archive")
        fun check(ref: String, retarget: Pair<Path, Path>? = null) {
            Files.writeString(
                project.resolve("opencode-sbx.yaml"),
                "canonicalDirectory: ./\nkits: ['./$ref']\n",
            )
            runLauncher(
                script,
                project,
                "--recreate",
                expectedExit = 1,
                owned = true,
                retargetOnList = retarget,
            )
            assertFalse(launcherOutput(), Files.exists(temp.root.toPath().resolve("log/rm.args")))
        }
        check(invalid.fileName.toString())
        check("kit")
        Files.writeString(first.resolve("spec.yml"), "kind: mixin\n")
        Files.writeString(second.resolve("spec.yml"), "kind: mixin\n")
        check("kit", link to second)
        assertTrue(Files.isSameFile(link, second))
    }

    @Test
    fun recreateRechecksTheResolvedWorkspaceAndControlFolderBeforeRemoval() {
        val project = directory("project")
        val other = directory("other")
        val app = Files.createDirectory(project.resolve("app"))
        val link = Files.createSymbolicLink(project.resolve("selected"), app)
        val spec = project.resolve("opencode-sbx.yaml")
        Files.writeString(spec, "canonicalDirectory: ./\nworkingDirectory: ./selected\n")
        val script = launcher(project)
        runLauncher(
            script,
            project,
            "--recreate",
            expectedExit = 1,
            owned = true,
            retargetOnList = link to other,
        )
        assertTrue(Files.isSameFile(link, other))
        assertFalse(launcherOutput(), Files.exists(temp.root.toPath().resolve("log/rm.args")))

        // A machine spec can select a different project after the first directory check.
        val caller = directory("caller")
        val config = Files.createDirectories(temp.root.toPath().resolve("config/sbx"))
        Files.writeString(
            config.resolve("${SbxCli.sandboxName(caller.toString())}.yaml"),
            "canonicalDirectory: '$project'\n",
        )
        Files.createSymbolicLink(project.resolve(SbxCli.PROJECT_CONTROL_DIR), other)
        val name = SbxCli.sandboxName(project.toString())
        runLauncher(
            launcher(directory("bin")),
            caller,
            "--recreate",
            expectedExit = 1,
            lsJson = inventory(name, project),
        )
        assertTrue(launcherOutput(), launcherOutput().contains("symbolic link"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/rm.args")))
    }

    @Test
    fun recreateAcceptsReadableKitArchivesAndRemoteRefs() {
        val project = directory("project")
        Files.createFile(project.resolve("network kit.zip"))
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nkits: ['./network kit.zip', git+https://example.org/kits, registry.example.org/team/kit:stable]\n",
        )
        val args =
            runLauncher(
                launcher(project),
                project,
                "--recreate",
                owned = true,
                expectedExit = 1,
                removeExit = 9,
                resultCommand = "rm",
            )
        assertEquals(listOf("rm", "--force", SbxCli.sandboxName(project.toString())), args)
    }

    @Test
    fun extraMountCannotCoverTheSessionDirectoryDuringRecreate() {
        val project = directory("project")
        val docs = Files.createDirectory(project.resolve("docs"))
        val guest = SbxCli.persistSandboxGuestPath()
        for (path in listOf(guest, "$guest/db", "$guest/../opencode", "/home/agent/.local")) {
            Files.writeString(
                project.resolve("opencode-sbx.yaml"),
                "canonicalDirectory: ./\nextraMounts:\n  - host: $docs\n    sandbox: $path\n",
            )
            runLauncher(launcher(project), project, "--recreate", expectedExit = 1, owned = true)
            assertTrue(
                launcherOutput(),
                launcherOutput().contains("overlaps the sandbox conversation storage"),
            )
            assertFalse(Files.exists(temp.root.toPath().resolve("log/rm.args")))
        }
    }

    @Test
    fun windowsDriveCanonicalDirectoryIsNotPrefixedWithSpecBase() {
        val project = directory("project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: C:/definitely-missing-ocwp-test\n",
        )
        runLauncher(launcher(project), project, expectedExit = 1)
        val output = launcherOutput()
        assertFalse(output.contains("${project}/C:"))
        assertTrue(
            output.contains("C:/definitely-missing-ocwp-test") || output.contains("No such file"),
        )
    }

    @Test
    fun absolutePosixWorkspaceAndMountsKeepLiteralBackslashes() {
        val project = directory("project\\literal")
        val docs = directory("docs\\fixture")
        val guest = "/home/agent/docs\\fixture"
        val kit = directory("kit\\fixture")
        val spec =
            SbxLaunchSpec.defaults(project.toString())
                .copy(
                    useSandbox = true,
                    kits = listOf(kit.toString()),
                    extraMounts = listOf(SbxExtraMount(docs.toString(), guest)),
                    persistSandboxSessions = false,
                )
        Files.writeString(project.resolve("opencode-sbx.yaml"), spec.toYaml())
        val script = launcher(project)
        val args = runLauncher(script, project)
        assertTrue(args.contains(kit.toString()))
        assertTrue(args.contains(docs.toString()))
        assertTrue(args.contains(project.toString()))
        val inventory = inventory(spec.name, project, docs.toString())
        val link =
            runLauncher(
                script,
                project,
                createExit = 0,
                afterCreate = inventory,
                resultCommand = "exec",
            )
        assertEquals(listOf("opencode-link", docs.toString(), guest), link.takeLast(3))
        assertEquals(SbxCli.extraMountLinkScript(false), link[link.indexOf("-c") + 1])
        val same = spec.copy(extraMounts = listOf(SbxExtraMount(docs.toString(), "$docs/./")))
        Files.writeString(project.resolve("opencode-sbx.yaml"), same.toYaml())
        Files.deleteIfExists(temp.root.toPath().resolve("log/create.args"))
        val launch =
            runLauncher(
                script,
                project,
                createExit = 0,
                afterCreate = inventory,
                resultCommand = "exec",
            )
        assertFalse(launch.contains("opencode-link"))
        assertTrue(launch.contains(project.toString()))
    }

    @Test
    fun relativeExtraMountIsCanonicalizedBeforeLink() {
        val project = directory("project")
        val docs = Files.createDirectory(project.resolve("docs"))
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            """
            canonicalDirectory: ./
            extraMounts:
              - host: ./docs
                sandbox: /home/agent/docs
            """
                .trimIndent() + "\n",
        )
        val name = SbxCli.sandboxName(project.toString())
        val persist = persistCreateArgs(project, name).single()
        val inventory = inventory(name, project, docs.toString(), persist)
        val args =
            runLauncher(
                launcher(project),
                project,
                createExit = 0,
                afterCreate = inventory,
                resultCommand = "exec",
            )
        assertEquals(
            listOf("exec", "-w", "/", SbxCli.sandboxName(project.toString())),
            args.take(4),
        )
        assertTrue(args.contains("opencode-link"))
        assertTrue(args.contains(docs.toString()))
        assertFalse(args.contains("./docs"))
    }

    @Test
    fun flowStyleKitsArePassedToCreate() {
        val project = directory("project")
        Files.createDirectory(project.resolve("network-kit"))
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nkits: [./network-kit, git+https://example.com/kits.git#ref=v1, './quoted kit']\n",
        )
        val args = runLauncher(launcher(project), project)
        // Items after a comma must not keep their leading space, and quoted flow items
        // must reach --kit exactly as the Kotlin parser reads them.
        assertTrue(args.contains("--kit"))
        assertTrue(args.contains("./network-kit"))
        assertFalse(args.contains(" ./"))
        assertTrue(args.contains("git+https://example.com/kits.git#ref=v1"))
        assertTrue(args.contains("./quoted kit"))
    }

    @Test
    fun quotedPathsAndFlowListsGiveTheSameCreateArgumentsAsThePlugin() {
        val project = directory("project")
        val directory = Files.createDirectory(project.resolve("O'Brien #1"))
        val yaml =
            """
            canonicalDirectory: ./ # checkout
            memory: " 512M "
            cpus: ' 002 '
            hostPort: 049123
            kits: ["./first #1",'./O''Brien #1',./team's-kit, "./a,\"b\" #2", .\kit.yaml,] # local kits
            extraMounts: # shared data
              - readOnly: ' True '
                host: './O''Brien #1' # literal hash
                sandbox: '/home/agent/docs #1'
            protectSandboxFiles: false
            persistSandboxSessions: false
            """
                .trimIndent()
        Files.writeString(project.resolve("opencode-sbx.yaml"), yaml)
        val spec = checkNotNull(SbxLaunchSpec.parseYaml(yaml))
        val refs =
            listOf("./first #1", "./O'Brien #1", "./team's-kit", "./a,\"b\" #2", "./kit.yaml")
        assertEquals(refs, spec.kits)
        assertEquals(
            listOf(SbxExtraMount("./O'Brien #1", "/home/agent/docs #1", readOnly = true)),
            spec.extraMounts,
        )
        val expected =
            SbxCli.buildCreateCommand(
                name = SbxCli.sandboxName(project.toString()),
                workspace = project.toString(),
                memory = "512m",
                cpus = "2",
                hostPort = 49123,
                kits = refs,
                extraWorkspaces = listOf("$directory:ro"),
                agent = SbxCli.V1_KIT,
            )
        assertEquals(expected.drop(1), runLauncher(launcher(project), project))
    }

    @Test
    fun initAcpWritesSetupToStderrNotStdout() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(
            launcher(project),
            project,
            "--init",
            "--acp",
            serve = true,
            mergeErrorStream = false,
        )
        assertEquals("", Files.readString(temp.root.resolve("launcher-output.txt").toPath()).trim())
        assertTrue(
            Files.readString(temp.root.resolve("launcher-error.txt").toPath())
                .contains("spec already exists"),
        )
    }

    @Test
    fun initWritesPortableSpecInCallerDirectoryForMachineLauncher() {
        val project = directory("new project")
        val scriptDirectory = directory("machine bin")

        val actual = runLauncher(launcher(scriptDirectory), project, "--init")

        assertEquals(createArgs(project), actual)
        assertProvisioningCwd(project)
        assertEquals(
            """
            schemaVersion: 1
            canonicalDirectory: ./
            workingDirectory: ./
            name: ${SbxCli.sandboxName(project.toString())}
            memory: 4g
            cpus: "2"
            kits: []
            extraMounts: []
            shareHostOpencodeConfig: false
            openCodeVersion: 1.x
            enableIntellijMcp: false
            protectSandboxFiles: true
            persistSandboxSessions: true
            """
                .trimIndent() + "\n",
            Files.readString(SbxLaunchSpec.projectSpecPath(project.toString())),
        )
        assertFalse(Files.exists(scriptDirectory.resolve("opencode-sbx.yaml")))
        assertFalse(
            Files.exists(
                scriptDirectory.resolve(SbxCli.PROJECT_CONTROL_DIR).resolve("opencode-sbx.yaml"),
            ),
        )
    }

    @Test
    fun webHealthSkipsSpaHtmlAndProbesCliIdentity() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(launcher(project), project, "--web", serve = true, cliHealth = true)
        assertEquals(
            listOf("http://127.0.0.1:49123/global/health", "http://127.0.0.1:49123/api/info"),
            Files.readAllLines(temp.root.toPath().resolve("log/health-paths")),
        )
    }

    @Test
    fun webHealthRequiresACompleteResponseWithTopLevelIdentityFields() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(launcher(project), project, "--web", serve = true, misleadingHealth = true)
        assertEquals(
            listOf("global/health", "api/info", "api/status", "api/health").map {
                "http://127.0.0.1:49123/$it"
            },
            Files.readAllLines(temp.root.toPath().resolve("log/health-paths")),
        )
    }

    @Test
    fun webProbesOnlyTheRequestedLoopbackTcpMappingForTheServePort() {
        val project = directory("project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nhostPort: 49123\n",
        )
        runLauncher(
            launcher(project),
            project,
            "--web",
            serve = true,
            portsJson =
                """[
                  {"host_ip":"0.0.0.0","host_port":49120,"sandbox_port":4096,"protocol":"tcp4"},
                  {"host_ip":"127.0.0.1","host_port":49121,"sandbox_port":4096,"protocol":"udp4"},
                  {"host_ip":"127.0.0.1","host_port":49122,"sandbox_port":8080,"protocol":"tcp4"},
                  {"host_ip":"127.0.0.1","host_port":49124,"sandbox_port":4096,"protocol":"tcp4"},
                  {"host_port":49125,"nested":{"host_ip":"127.0.0.1","sandbox_port":4096,"protocol":"tcp4"}},
                  {"protocol":"tcp4","sandbox_port":4096,"host_port":49123,"host_ip":"127.0.0.1"}
                ]""",
        )
        val log = temp.root.toPath().resolve("log")
        assertEquals(
            listOf("http://127.0.0.1:49123/global/health"),
            Files.readAllLines(log.resolve("health-paths")),
        )
        assertFalse("A matching mapping already exists", Files.exists(log.resolve("port-changes")))
    }

    @Test
    fun automaticWebHealthIgnoresUnrelatedMappings() {
        val project = directory("project")
        Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        runLauncher(
            launcher(project),
            project,
            "--web",
            serve = true,
            portsJson =
                """[
                   {"host_port":49120,"host_ip":"127.0.0.1","protocol":"udp4","sandbox_port":4096},
                   {"host_port":49121,"host_ip":"127.0.0.1","protocol":"tcp4","sandbox_port":8080},
                   {"host_port":49122,"host_ip":"0.0.0.0","protocol":"tcp4","sandbox_port":4096},
                   {"host_port":49124,"nested":{"host_ip":"127.0.0.1","sandbox_port":4096,"protocol":"tcp4"}},
                   {"host_port":49123,"host_ip":"127.0.0.1","protocol":"tcp4","sandbox_port":4096}
                ]""",
        )
        assertEquals(
            listOf("http://127.0.0.1:49123/global/health"),
            Files.readAllLines(temp.root.toPath().resolve("log/health-paths")),
        )
    }

    @Test
    fun ambiguousTcpMappingNeverReceivesTheWebPassword() {
        val project = directory("project")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nhostPort: 49123\n",
        )
        for (address in listOf("127.0.0.1", "0.0.0.0")) {
            for (protocol in listOf("\"tcp\"", "\"TCP4\"", "null")) {
                runLauncher(
                    launcher(project),
                    project,
                    "--web",
                    serve = true,
                    expectedExit = 1,
                    portsJson =
                        """[
                        {"host_ip":"127.0.0.1","host_port":49123,"protocol":"tcp4","sandbox_port":4096},
                        {"host_ip":"$address","host_port":49123,"protocol":$protocol,"sandbox_port":8080}
                    ]""",
                )
                val log = temp.root.toPath().resolve("log")
                for (file in listOf("port-changes", "exec.args", "curl-config")) assertFalse(
                    Files.exists(log.resolve(file)),
                )
            }
        }
    }

    @Test
    fun initDoesNotOverwriteExistingSpec() {
        val project = directory("existing spec project")
        val path = SbxLaunchSpec.projectSpecPath(project.toString())
        Files.createDirectories(path.parent)
        Files.writeString(path, "canonicalDirectory: ./\nmemory: 8g\n")
        runLauncher(launcher(directory("init bin")), project, "--init")
        assertTrue(Files.readString(path).contains("memory: 8g"))
        assertFalse(Files.readString(path).contains("schemaVersion"))
    }

    @Test
    fun initCannotWriteOutsideTheProjectThroughALinkedControlDirectory() {
        val project = directory("project")
        val other = directory("other")
        Files.createSymbolicLink(SbxLaunchSpec.projectControlDir(project.toString()), other)
        runLauncher(launcher(directory("bin")), project, "--init", expectedExit = 1)
        assertTrue(launcherOutput().contains("symbolic link"))
        assertFalse(Files.exists(other.resolve(SbxLaunchSpec.PROJECT_SPEC_NAME)))
    }

    @Test
    fun initDoesNotFollowADanglingSpecLink() {
        val project = directory("project")
        val path = SbxLaunchSpec.projectSpecPath(project.toString())
        val other = directory("other").resolve("unrelated.yaml")
        Files.createDirectories(path.parent)
        Files.createSymbolicLink(path, other)
        runLauncher(launcher(directory("bin")), project, "--init", expectedExit = 1)
        assertTrue(launcherOutput().contains("symbolic link"))
        assertTrue(Files.isSymbolicLink(path))
        assertFalse(Files.exists(other))
    }

    @Test
    fun unusableProjectSpecCannotFallThroughToALegacySpec() {
        val project = directory("project")
        val path = SbxLaunchSpec.projectSpecPath(project.toString())
        val legacy =
            Files.writeString(project.resolve("opencode-sbx.yaml"), "canonicalDirectory: ./\n")
        val script = launcher(directory("bin"))
        Files.createDirectories(path)
        runLauncher(script, project, expectedExit = 1)
        assertTrue(launcherOutput().contains("regular file"))
        Files.delete(path)
        Files.createSymbolicLink(path, legacy)
        runLauncher(script, project, expectedExit = 1)
        assertTrue(launcherOutput().contains("symbolic link"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/create.args")))
    }

    @Test
    fun oversizedSpecStopsBeforeProvisioning() {
        val project = directory("project")
        val text = "canonicalDirectory: ./\n#".padEnd(1024 * 1024 - 1, 'x') + "ü"
        Files.writeString(project.resolve("opencode-sbx.yaml"), text)
        runLauncher(launcher(project), project, expectedExit = 1)
        assertTrue(launcherOutput().contains("1 MiB"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/create.args")))
    }

    @Test
    fun specAtTheUtf8ByteLimitStillProvisions() {
        val project = directory("project")
        val text = "canonicalDirectory: ./\r\n#".padEnd(1024 * 1024 - 2, 'x') + "ü"
        Files.writeString(project.resolve("opencode-sbx.yaml"), text)
        assertEquals(createArgs(project), runLauncher(launcher(project), project))
    }

    @Test
    fun invalidSpecFailsClosedLikeThePlugin() {
        for (yaml in
            listOf(
                "canonicalDirectory: ./\nprotectSandboxFiles: yes\n",
                "canonicalDirectory: ./\n# embedded \u0000 byte\n",
                "canonicalDirectory: ./\nmemory: 8GB\n",
                "canonicalDirectory: ./\n<<<<<<< HEAD\n",
                "memory: 4g\n",
                "canonicalDirectory: ./\nopenCodeImage: 2.2.7\n",
                "canonicalDirectory: ./\nopenCodeVersion: 2.x\nopenCodeImage: 1.18.31\n",
                "canonicalDirectory: ./\nopenCodeVersion: 2.x\nopenCodeImage: 'two words'\n",
            )) {
            val project = directory("project ${yaml.hashCode()}")
            Files.writeString(project.resolve("opencode-sbx.yaml"), yaml)
            runLauncher(launcher(project), project, expectedExit = 1)
            assertTrue(yaml, launcherOutput().contains("invalid spec"))
            assertTrue("Plugin must reject the same spec", SbxLaunchSpec.parseYaml(yaml) == null)
        }
    }

    @Test
    fun ambiguousScalarsAndListsAreRejectedBeforeSetup() {
        val project = directory("project")
        val script = launcher(project)
        for (invalid in
            listOf(
                "kits: [./a]\n  - ./b",
                "kits: [./a,,./b]",
                "kits: [./a,'./b]",
                "kits: [./a, [./b]]",
                "kits: ['a' 'b']",
                "kits: [--help]",
                "kits:\n  - '-x'",
                "kits:\n  - './unclosed",
                "kits:\n  - \"./one\"tail",
                "extraMounts: []\n  - host: ./docs",
                "extraMounts:\n  - host: \"./docs",
                "extraMounts:\n  - host: '  '",
                "extraMounts:\n  - host: ./docs\n    readOnly:",
                "extraMounts:\n  - host: ./docs\n    readOnly: ''",
                "extraMounts:\n  - host: ./docs\n    sandbox: [one, two]",
                "workingDirectory: \"./\" # root\ruseSandbox: true",
                "workingDirectory: ../project",
                "name: default",
                "name: ../bad",
                "name: bad..name",
                "name: bad-.name",
                "name: ${"a".repeat(64)}",
                "cpus: 18446744073709551618",
                "hostPort: 18446744073709551617",
                "memory: 511m",
                "memory: 18446744073709551617g",
                "openCodeVersion: 2.x\nopenCodeImage: 18446744073709551618.0.0",
            )) {
            val yaml = "canonicalDirectory: ./\n$invalid\n"
            Files.writeString(project.resolve("opencode-sbx.yaml"), yaml)
            assertTrue(yaml, SbxLaunchSpec.parseYaml(yaml) == null)
            runLauncher(script, project, expectedExit = 1)
            assertTrue(yaml, launcherOutput().contains("invalid spec"))
            assertFalse(yaml, Files.exists(temp.root.toPath().resolve("log/daemon.args")))
        }
    }

    @Test
    fun invalidUtf8AlsoStopsTheStandaloneLauncherBeforeProvisioning() {
        val project = directory("project")
        val spec = project.resolve("opencode-sbx.yaml")
        Files.write(spec, "canonicalDirectory: ./\n#".toByteArray() + 0xff.toByte())
        val invalid = SbxLaunchSpec.inspect(project.toString()) as SbxLaunchSpecInspection.Invalid
        assertTrue(invalid.revision == null)
        runLauncher(launcher(project), project, expectedExit = 1)
        assertTrue(launcherOutput(), launcherOutput().contains("UTF-8"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/daemon.args")))
    }

    @Test
    fun parentTraversalThroughALinkCannotSelectTwoDifferentWorkingDirectories() {
        val project = directory("project")
        val inside = Files.createDirectories(project.resolve("app/nested"))
        Files.createSymbolicLink(project.resolve("alias"), inside)
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nworkingDirectory: alias/..\n",
        )
        assertTrue(SbxLaunchSpec.inspect(project.toString()) is SbxLaunchSpecInspection.Invalid)
        runLauncher(launcher(project), project, expectedExit = 1)
        assertTrue(launcherOutput(), launcherOutput().contains("workingDirectory"))
        assertFalse(Files.exists(temp.root.toPath().resolve("log/daemon.args")))
    }

    @Test
    fun readOnlyMountIsPassedWithTheSbxSuffix() {
        val project = directory("project")
        val data = directory("data")
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: ./\nmemory: 8G\nextraMounts:\n  - host: '$data'\n    readOnly: true\n",
        )
        val args = runLauncher(launcher(project), project)
        assertTrue(args.contains("$data:ro"))
        assertTrue(args.containsAll(listOf("--memory", "8g")))
    }

    @Test
    fun launcherRechecksEveryExtraBindAndItsAccessBeforeSendingInput() {
        val project = directory("project")
        val docs = directory("docs").toString()
        val spec = SbxLaunchSpec.defaults(project.toString()).copy(persistSandboxSessions = false)
        val script = launcher(project)
        val log = temp.root.toPath().resolve("log")
        val expected = inventory(spec.name, project, "$docs:ro")
        for (guest in listOf(docs, "/home/agent/docs")) {
            val mount = SbxExtraMount(docs, guest, readOnly = true)
            Files.writeString(
                project.resolve("opencode-sbx.yaml"),
                spec.copy(extraMounts = listOf(mount)).toYaml(),
            )
            for (changed in
                listOf(
                    inventory(spec.name, project, docs),
                    inventory(spec.name, project),
                    inventory(spec.name, project, "$docs:ro", docs),
                )) {
                Files.deleteIfExists(log.resolve("ls.args"))
                runLauncher(
                    script,
                    project,
                    "--acp",
                    lsJson = expected,
                    afterList = changed,
                    acpInput = "fixture",
                    expectedExit = 1,
                )
                assertTrue(launcherOutput(), launcherOutput().contains("mount"))
                assertFalse(Files.exists(log.resolve("exec.args")))
                assertFalse(Files.exists(log.resolve("acp-input")))
            }
        }
        runLauncher(
            script,
            project,
            "--acp",
            lsJson = expected,
            acpInput = "fixture",
            serve = true,
        )
        assertEquals("fixture", Files.readString(log.resolve("acp-input")))
    }

    @Test
    fun aSharedKitBindMustStillMatchTheRequestedReadOnlyMount() {
        val project = directory("project")
        val kit = Files.createDirectory(project.resolve("kit"))
        val mount = SbxExtraMount(kit.toString(), "/home/agent/docs", readOnly = true)
        val spec =
            SbxLaunchSpec.defaults(project.toString())
                .copy(
                    persistSandboxSessions = false,
                    kits = listOf("./kit"),
                    extraMounts = listOf(mount),
                )
        Files.writeString(project.resolve("opencode-sbx.yaml"), spec.toYaml())
        val script = launcher(project)
        val args = runLauncher(script, project)
        assertEquals(1, args.count { it == "$kit:ro" })
        runLauncher(
            script,
            project,
            "--acp",
            lsJson = inventory(spec.name, project, kit.toString()),
            acpInput = "fixture",
            expectedExit = 1,
        )
        assertFalse(Files.exists(temp.root.toPath().resolve("log/exec.args")))
    }

    @Test
    fun anUnlinkedExtraBindDoesNotHideTheInstalledConversationStore() {
        val project = directory("project")
        val docs = directory("docs").toString()
        val spec =
            SbxLaunchSpec.defaults(project.toString())
                .copy(
                    persistSandboxSessions = false,
                    extraMounts = listOf(SbxExtraMount(docs, docs)),
                )
        Files.writeString(project.resolve("opencode-sbx.yaml"), spec.toYaml())
        val store = persistCreateArgs(project).single()
        runLauncher(
            launcher(project),
            project,
            "--acp",
            lsJson = inventory(spec.name, project, store, docs),
            acpInput = "fixture",
            serve = true,
        )
        assertEquals("fixture", Files.readString(temp.root.toPath().resolve("log/acp-input")))
    }

    @Test
    fun launcherRejectsAmbiguousMountsBeforeRemovingTheExistingVm() {
        val project = directory("project")
        val first = directory("first").toString()
        val second = directory("second").toString()
        val docs = SbxExtraMount(first, "/home/agent/docs", readOnly = true)
        Files.createDirectories(project.resolve("src/main"))
        val spec =
            SbxLaunchSpec.defaults(project.toString())
                .copy(
                    persistSandboxSessions = false,
                    workingDirectory = "./src/main",
                )
        val script = launcher(project)
        for (conflict in
            listOf(
                SbxExtraMount(second, "/home/agent/./docs/"),
                SbxExtraMount(second, first),
                SbxExtraMount(first, "/home/agent/writable"),
                SbxExtraMount(second, project.toString()),
                SbxExtraMount(second, project.parent.toString()),
                SbxExtraMount(second, "$project/src"),
                SbxExtraMount(second, "/home/agent/docs/nested"),
                SbxExtraMount(second, "/home/agent"),
                SbxExtraMount(second, "/"),
            )) {
            Files.writeString(
                project.resolve("opencode-sbx.yaml"),
                spec.copy(extraMounts = listOf(docs, conflict)).toYaml(),
            )
            runLauncher(script, project, "--recreate", owned = true, expectedExit = 1)
            assertTrue(launcherOutput(), launcherOutput().contains("mount"))
            assertFalse(Files.exists(temp.root.toPath().resolve("log/rm.args")))
            assertFalse(Files.exists(temp.root.toPath().resolve("log/create.args")))
        }
    }

    @Test
    fun guestSetupDoesNotFollowOrOverwriteAnUnrelatedLink() {
        val source = directory("source")
        val other = directory("other")
        val guest = directory("guest")
        val link = Files.createSymbolicLink(guest.resolve("alias"), other)
        val body = SbxCli.extraMountLinkScript(false)
        fun run(path: Path): Int {
            val script =
                // Emulate the guest's GNU readlink and ln on macOS with existing test directories.
                """
                readlink() {
                  if [ "${'$'}1" = -m ]; then (cd -P -- "${'$'}3" && pwd -P); else command readlink "${'$'}2"; fi
                }
                ln() { command ln -s "${'$'}3" "${'$'}4"; }
                """
                    .trimIndent() + "\n" + body
            return ProcessBuilder(
                    "/bin/sh",
                    "-c",
                    script,
                    "guest",
                    source.toString(),
                    path.toString(),
                )
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
                .waitFor()
        }
        assertEquals(1, run(link.resolve("nested")))
        assertFalse(Files.exists(other.resolve("nested")))
        assertEquals(1, run(link))
        assertEquals(other, link.toRealPath())
        val requested = guest.resolve("requested")
        assertEquals(0, run(requested))
        assertEquals(0, run(requested))
        assertEquals(source, requested.toRealPath())
    }

    @Test
    fun createMatchesThePluginForTheSameSpec() {
        val project = directory("project")
        val home = Files.createDirectories(temp.root.toPath().resolve("home")).toRealPath()
        Files.createDirectories(home.resolve("data"))
        Files.createDirectories(project.resolve("docs"))
        Files.createDirectories(project.resolve("kit"))
        val yaml =
            """
            canonicalDirectory: ./
            memory: 6G
            cpus: "3"
            hostPort: 49200
            kits:
              - ./kit
              - git+https://example.com/kits.git#ref=v1
            extraMounts:
              - host: ~/data
                sandbox: ~/data
                readOnly: true
              - host: ./docs
                sandbox: ./docs
              - host: ~/data
                sandbox: data-ro
                readOnly: true
              - host: ~/missing
                sandbox: /home/agent/missing
            """
                .trimIndent() + "\n"
        Files.writeString(project.resolve("opencode-sbx.yaml"), yaml)
        val spec = SbxLaunchSpec.parseYaml(yaml)!!
        val resolved =
            SbxCli.resolveExtraMounts(spec.extraMounts, project.toString(), home.toString())
                .filter { Files.exists(Path.of(it.hostPath)) }
        val expected =
            SbxCli.buildCreateCommand(
                    executable = "sbx",
                    name = SbxCli.sandboxName(project.toString()),
                    workspace = project.toString(),
                    memory = spec.memory,
                    cpus = spec.cpus,
                    hostPort = spec.hostPort,
                    kits = SbxCli.parseKitRefs(spec.kits.joinToString("\n"), home.toString()),
                    extraWorkspaces =
                        SbxCli.extraMountCreateArgs(
                            SbxCli.sandboxProtectMounts(
                                project.toString(),
                                spec.kits,
                                home.toString(),
                            ),
                            project.toString(),
                        ) +
                            persistCreateArgs(project) +
                            SbxCli.extraMountCreateArgs(resolved, project.toString()),
                    agent = SbxCli.agentFor(spec.openCodeVersion),
                )
                .drop(1)
        assertEquals(expected, runLauncher(launcher(project), project))
        assertEquals(
            listOf(
                home.resolve("data").toString(),
                project.resolve("docs").toString(),
                "/home/agent/data-ro",
            ),
            resolved.map { it.sandboxPath },
        )
    }

    @Test
    fun specNameCannotEscapePluginDataDirectory() {
        val project = directory("project")
        val home = Files.createDirectories(temp.root.toPath().resolve("home")).toRealPath()
        Files.createDirectories(home.resolve(".local/share/opencode-web-panel/sbx-opencode"))
        val sentinel =
            Files.writeString(
                Files.createDirectories(home.resolve("sentinel")).resolve("keep"),
                "keep",
            )
        Files.writeString(
            project.resolve("opencode-sbx.yaml"),
            "canonicalDirectory: '$project'\nname: ../../../../sentinel\n",
        )
        runLauncher(
            launcher(project),
            project,
            "--recreate",
            expectedExit = 1,
            lsJson = """{"sandboxes":[]}""",
        )
        assertTrue("Launcher must not delete outside its data directory", Files.exists(sentinel))
        assertTrue(launcherOutput().contains("invalid sandbox name"))
    }

    private fun directory(name: String): Path = temp.newFolder(name).toPath().toRealPath()

    private fun launcher(directory: Path): Path {
        val script =
            checkNotNull(javaClass.getResourceAsStream("opencode-sbx.sh")).bufferedReader().use {
                it.readText()
            }
        // Integration probes deliberately stop at create, before serve and its health poller.
        assertTrue(
            "Windows Git Bash identity must match SbxCli.sandboxIdentityPath",
            script.contains("identity_path"),
        )
        assertTrue(
            "In-guest Windows binds are /c/..., not C:/...",
            script.contains("guest_bind_path"),
        )
        assertTrue(
            "Mount paths must be argv, not interpolated shell",
            script.contains("opencode-link"),
        )
        assertFalse(
            "Docker's OpenCode kit supplies the binary",
            script.contains("/home/agent/.opencode"),
        )
        assertTrue("--recreate drops the legacy OpenCode copy", script.contains("sbx-opencode"))
        assertTrue(
            "Same minimum as the plugin",
            script.contains("MINIMUM_SBX_VERSION=\"${SbxCli.MINIMUM_SBX_VERSION}\""),
        )
        assertFalse("Provisioning must not start the detached agent TUI", script.contains("run -d"))
        assertFalse("TUI must use sbx exec, not sbx run", script.contains(" \"\$SBX\" run"))
        return Files.writeString(directory.resolve("opencode-sbx.sh"), script)
    }

    private fun launcherOutput(): String =
        Files.readString(temp.root.resolve("launcher-output.txt").toPath())

    private fun inventory(name: String, project: Path, vararg mounts: String): String {
        val paths = com.google.gson.Gson().toJson(listOf(project.toString()) + mounts)
        return """[{"id":"owned","agent":"opencode","name":"$name","workspaces":$paths}]"""
    }

    private fun createArgs(project: Path, name: String = SbxCli.sandboxName(project.toString())) =
        listOf(
            "create",
            "--name",
            name,
            "--memory",
            "4g",
            "--cpus",
            "2",
            "--publish",
            "4096/tcp4",
            SbxCli.V1_KIT,
            project.toString(),
        ) + protectCreateArgs(project) + persistCreateArgs(project, name)

    private fun protectCreateArgs(project: Path, kits: List<String> = emptyList()): List<String> {
        return SbxCli.extraMountCreateArgs(
            SbxCli.sandboxProtectMounts(project.toString(), kits),
            project.toString(),
        )
    }

    private fun persistCreateArgs(
        project: Path,
        name: String = SbxCli.sandboxName(project.toString()),
    ): List<String> {
        val home = Files.createDirectories(temp.root.toPath().resolve("home")).toRealPath()
        val dir =
            Files.createDirectories(
                home.resolve(".local/share/opencode-web-panel/sbx").resolve(name),
            )
        return listOf(dir.toRealPath().toString())
    }

    private fun assertProvisioningCwd(project: Path) {
        for (command in listOf("daemon", "ls", "create")) {
            assertEquals(
                project.toString(),
                Files.readString(temp.root.toPath().resolve("log/$command.cwd")),
            )
        }
    }

    private fun runLauncher(
        script: Path,
        cwd: Path,
        vararg args: String,
        serve: Boolean = false,
        expectedExit: Int = 37,
        resultCommand: String? = null,
        owned: Boolean = false,
        serverPassword: String? = "launcher-test-only",
        cliPassword: String? = null,
        lsJson: String? = null,
        afterCreate: String? = null,
        afterList: String? = null,
        retargetOnList: Pair<Path, Path>? = null,
        mergeErrorStream: Boolean = true,
        createExit: Int = 37,
        removeExit: Int = 0,
        sbxVersion: String = "sbx version v0.53.0 2c62838074",
        guestVersion: String = "",
        acpInput: String? = null,
        cliHealth: Boolean = false,
        misleadingHealth: Boolean = false,
        portsJson: String =
            """[{"host_ip":"127.0.0.1","host_port":49123,"sandbox_port":4096,"protocol":"tcp4"}]""",
    ): List<String> {
        val bin = Files.createDirectories(temp.root.toPath().resolve("fake bin")).toRealPath()
        val log = Files.createDirectories(temp.root.toPath().resolve("log")).toRealPath()
        val fakeSbx =
            Files.writeString(
                bin.resolve("sbx"),
                """
                #!/bin/bash
                set -euo pipefail
                printf '%s\n' "${'$'}1" >> "${'$'}OCWP_TEST_LOG/calls"
                if [[ "${'$'}1" == ls && -n "${'$'}OCWP_TEST_AFTER_LIST" && -e "${'$'}OCWP_TEST_LOG/ls.args" ]]; then
                  printf '%s\n' "${'$'}OCWP_TEST_AFTER_LIST"
                  exit 0
                fi
                if [[ "${'$'}1" == exec && "${'$'}2" == -w && "${'$'}3" == / && "${'$'}5" == opencode && "${'$'}6" == --version && ${'$'}# -eq 6 ]]; then
                  echo probe >> "${'$'}OCWP_TEST_LOG/version-probes"
                  printf '%s\n' "${'$'}OCWP_TEST_GUEST_VERSION"
                  exit 0
                fi
                case "${'$'}1" in
                  daemon|ls|create|exec|rm)
                    printf '%s' "${'$'}(pwd -P)" > "${'$'}OCWP_TEST_LOG/${'$'}1.cwd"
                    printf '%s\0' "${'$'}@" > "${'$'}OCWP_TEST_LOG/${'$'}1.args"
                    ;;
                  ports|version) ;;
                  *) exit 97 ;;
                esac
                case "${'$'}1" in
                  daemon)
                    if [[ "${'$'}OCWP_TEST_ACP" == true ]]; then
                      cat > "${'$'}OCWP_TEST_LOG/setup-input"
                    fi
                    exit 0 ;;
                  ls)
                    if [[ -L "${'$'}OCWP_TEST_LINK" ]]; then
                      ln -sfn "${'$'}OCWP_TEST_TARGET" "${'$'}OCWP_TEST_LINK"
                    fi
                    if [[ -n "${'$'}OCWP_TEST_AFTER_CREATE" && -e "${'$'}OCWP_TEST_LOG/create.args" ]]; then
                      printf '%s\n' "${'$'}OCWP_TEST_AFTER_CREATE"
                    elif [[ -n "${'$'}OCWP_TEST_LS" ]]; then
                      printf '%s\n' "${'$'}OCWP_TEST_LS"
                    elif [[ "${'$'}OCWP_TEST_SERVE" == true ]]; then
                      printf '{"sandboxes":[{"id":"owned","agent":"opencode","name":"%s","workspaces":["%s"]}]}\n' "${'$'}OCWP_TEST_NAME" "${'$'}OCWP_TEST_WORKSPACE"
                    else
                      printf '{"sandboxes":[]}\n'
                    fi ;;
                  create) exit "${'$'}{OCWP_TEST_CREATE_EXIT:-37}" ;;
                  rm) exit "${'$'}OCWP_TEST_REMOVE_EXIT" ;;
                  exec)
                    printf '%s\n' "${'$'}{OPENCODE_SERVER_PASSWORD:-}" "${'$'}{OPENCODE_PASSWORD:-}" > "${'$'}OCWP_TEST_LOG/passwords"
                    printf '%s' "${'$'}{XDG_CONFIG_HOME:-}" > "${'$'}OCWP_TEST_LOG/config-home"
                    printf '%s' "${'$'}{OPENCODE_AUTH_CONTENT:-}" > "${'$'}OCWP_TEST_LOG/auth-content"
                    printf '%s' "${'$'}{OPENCODE_CONFIG_CONTENT:-}" > "${'$'}OCWP_TEST_LOG/config-content"
                    for a in "${'$'}@"; do
                      if [[ "${'$'}a" == opencode-link && "${'$'}OCWP_TEST_ACP" == true ]]; then
                        echo "Preparing sandbox"
                        exit 0
                      fi
                    done
                    has_serve=0
                    for a in "${'$'}@"; do
                      [[ "${'$'}a" == serve ]] && has_serve=1
                      if [[ "${'$'}a" == acp && "${'$'}OCWP_TEST_ACP" == true ]]; then
                        cat > "${'$'}OCWP_TEST_LOG/acp-input"
                        printf '%s\n' '{"jsonrpc":"2.0","id":1,"result":{}}'
                      fi
                    done
                    if [[ "${'$'}has_serve" -eq 1 && "${'$'}OCWP_TEST_MANAGED_WEB" == true ]]; then
                      for ((i=0; i<500; i++)); do
                        [[ -e "${'$'}OCWP_TEST_LOG/health-checked" ]] && break
                        sleep 0.01
                      done
                    fi
                    exit 37 ;;
                  ports)
                    if [[ "${'$'}3" != --json ]]; then echo "${'$'}*" >> "${'$'}OCWP_TEST_LOG/port-changes"; fi
                    printf '%s\n' "${'$'}OCWP_TEST_PORTS" ;;
                  version) printf '%s\n' "${'$'}OCWP_TEST_SBX_VERSION" ;;
                esac
                """
                    .trimIndent() + "\n",
            )
        assertTrue(fakeSbx.toFile().setExecutable(true, true))
        // The health poller must never contact a real server in these launcher tests.
        assertTrue(
            Files.writeString(
                    bin.resolve("curl"),
                    """
                    #!/bin/bash
                    for arg in "${'$'}@"; do
                      if [[ "${'$'}arg" == -K ]]; then cat > "${'$'}OCWP_TEST_LOG/curl-config"; break; fi
                    done
                    url="${'$'}{!#}"
                    echo "${'$'}url" >> "${'$'}OCWP_TEST_LOG/health-paths"
                    if [[ "${'$'}OCWP_TEST_MISLEADING_HEALTH" == true ]]; then
                      case "${'$'}url" in
                        */global/health) echo '{"metadata":{"healthy":true}}'; exit 0 ;;
                        */api/info) echo '{"pid":123,"nested":{"version":"2.6.7"}}'; exit 0 ;;
                        */api/status) echo '{"pid":123,"version":"2.6.7",}'; exit 0 ;;
                        */api/health) echo '{"healthy":true}' ;;
                      esac
                    elif [[ "${'$'}OCWP_TEST_CLI_HEALTH" == true ]]; then
                      if [[ "${'$'}url" == */api/info ]]; then
                        echo '{"pid":123,"version":"2.0.12"}'
                      else
                        echo '<!doctype html><html><body>OpenCode</body></html>'
                        exit 0
                      fi
                    else
                      echo '{"healthy":true}'
                    fi
                    : > "${'$'}OCWP_TEST_LOG/health-checked"
                    """
                        .trimIndent() + "\n",
                )
                .toFile()
                .setExecutable(true, true),
        )
        val output = temp.root.resolve("launcher-output.txt")
        val error = temp.root.resolve("launcher-error.txt")
        val process =
            ProcessBuilder(listOf("/bin/bash", script.toString()) + args)
                .directory(cwd.toFile())
                .redirectErrorStream(mergeErrorStream)
                .redirectOutput(output)
                .apply {
                    if (!mergeErrorStream) redirectError(error)
                    // Never inherit credentials, BASH_ENV, sbx overrides, or the user's executable
                    // PATH.
                    environment().clear()
                    environment()
                        .putAll(
                            mapOf(
                                "PATH" to "$bin:/usr/bin:/bin",
                                "HOME" to
                                    Files.createDirectories(temp.root.toPath().resolve("home"))
                                        .toRealPath()
                                        .toString(),
                                "OCWP_CONFIG_DIR" to
                                    temp.root.toPath().resolve("config").toString(),
                                "OCWP_SBX" to fakeSbx.toString(),
                                "OCWP_TEST_LOG" to log.toString(),
                                "OCWP_TEST_SERVE" to serve.toString(),
                                "OCWP_TEST_MANAGED_WEB" to args.contains("--web").toString(),
                                "OCWP_TEST_NAME" to SbxCli.sandboxName(script.parent.toString()),
                                "OCWP_TEST_WORKSPACE" to script.parent.toString(),
                                "OCWP_TEST_CREATE_EXIT" to createExit.toString(),
                                "OCWP_TEST_REMOVE_EXIT" to removeExit.toString(),
                                "OCWP_TEST_SBX_VERSION" to sbxVersion,
                                "OCWP_TEST_GUEST_VERSION" to guestVersion,
                                "OCWP_TEST_ACP" to (acpInput != null).toString(),
                                "OCWP_TEST_CLI_HEALTH" to cliHealth.toString(),
                                "OCWP_TEST_MISLEADING_HEALTH" to misleadingHealth.toString(),
                                "OCWP_TEST_PORTS" to portsJson,
                                "OCWP_TEST_AFTER_CREATE" to afterCreate.orEmpty(),
                                "OCWP_TEST_AFTER_LIST" to afterList.orEmpty(),
                                "OCWP_TEST_LINK" to retargetOnList?.first?.toString().orEmpty(),
                                "OCWP_TEST_TARGET" to retargetOnList?.second?.toString().orEmpty(),
                                "OCWP_TEST_LS" to
                                    (lsJson
                                        ?: if (owned) {
                                            inventory(SbxCli.sandboxName(cwd.toString()), cwd)
                                        } else {
                                            ""
                                        }),
                            ),
                        )
                    if (serverPassword != null)
                        environment()["OPENCODE_SERVER_PASSWORD"] = serverPassword
                    if (cliPassword != null) environment()["OPENCODE_PASSWORD"] = cliPassword
                }
                .start()
        process.outputStream.use { input -> acpInput?.let { input.write(it.toByteArray()) } }
        try {
            assertTrue("Launcher timed out", process.waitFor(10, TimeUnit.SECONDS))
            assertEquals(
                Files.readString(output.toPath()) +
                    if (error.exists()) Files.readString(error.toPath()) else "",
                expectedExit,
                process.exitValue(),
            )
        } finally {
            process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        if (expectedExit != 37 && resultCommand == null) return emptyList()
        if (!serve && expectedExit == 37 && createExit != 0) {
            assertEquals(
                listOf("version", "daemon", "ls", "create"),
                Files.readAllLines(log.resolve("calls")),
            )
        }
        val command = resultCommand ?: if (serve) "exec" else "create"
        return Files.readString(log.resolve("$command.args")).removeSuffix("\u0000").split('\u0000')
    }
}
