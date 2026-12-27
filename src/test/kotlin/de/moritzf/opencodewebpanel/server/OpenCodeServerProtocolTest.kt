package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test

class OpenCodeServerProtocolTest {
    private val tempDirs = mutableListOf<Path>()

    @After
    fun deleteTempDirectories() {
        tempDirs.forEach { it.toFile().deleteRecursively() }
        tempDirs.clear()
    }

    private fun tempDir(prefix: String): Path {
        val dir = Files.createTempDirectory(prefix)
        tempDirs.add(dir)
        return dir
    }

    @Test
    fun buildOpenCodeCommandUsesLoopbackDynamicPortAndLogs() {
        assertEquals(
            listOf("opencode", "serve", "--hostname", "127.0.0.1", "--port", "0", "--print-logs"),
            OpenCodeServerProtocol.buildOpenCodeCommand(),
        )
    }

    @Test
    fun buildOpenCodeCommandUsesConfiguredFixedPort() {
        assertEquals(
            listOf(
                "opencode",
                "serve",
                "--hostname",
                "127.0.0.1",
                "--port",
                "4096",
                "--print-logs",
            ),
            OpenCodeServerProtocol.buildOpenCodeCommand("4096"),
        )
    }

    @Test
    fun buildOpenCodeCommandUsesConfiguredExecutable() {
        assertEquals(
            listOf(
                "/custom/bin/opencode",
                "serve",
                "--hostname",
                "127.0.0.1",
                "--port",
                "4096",
                "--print-logs",
            ),
            OpenCodeServerProtocol.buildOpenCodeCommand("4096", "/custom/bin/opencode"),
        )
    }

    @Test
    fun createProcessBuilderSetsProjectDirectoryAndServerPassword() {
        val projectDirectory = tempDir("opencode-project")
        try {
            val processBuilder =
                OpenCodeServerProtocol.createProcessBuilder(
                    projectBasePath = projectDirectory.toString(),
                    password = "secret-password",
                    port = "4096",
                    executable = "/custom/bin/opencode",
                    path = "test-path",
                )

            assertEquals(
                OpenCodeServerProtocol.buildOpenCodeCommand("4096", "/custom/bin/opencode"),
                processBuilder.command(),
            )
            assertEquals(projectDirectory.toFile(), processBuilder.directory())
            assertTrue(processBuilder.redirectErrorStream())
            assertEquals("test-path", processBuilder.environment()["PATH"])
            assertEquals(
                "secret-password",
                processBuilder.environment()["OPENCODE_SERVER_PASSWORD"],
            )
            assertEquals(
                processBuilder.environment()["OPENCODE_SERVER_PASSWORD"],
                processBuilder.environment()["OPENCODE_PASSWORD"],
            )
        } finally {
            projectDirectory.toFile().delete()
        }
    }

    @Test
    fun createProcessBuilderForwardsIdeHttpProxy() {
        val processBuilder =
            OpenCodeServerProtocol.createProcessBuilder(
                projectBasePath = null,
                password = "secret-password",
                path = "test-path",
                httpProxy =
                    IdeHttpProxy(
                        protocol = IdeHttpProxy.Protocol.HTTP,
                        host = "127.0.0.1",
                        port = 7897,
                        username = "admin",
                        password = "secret",
                    ),
            )

        assertEquals(
            "http://admin:secret@127.0.0.1:7897",
            processBuilder.environment()["HTTP_PROXY"],
        )
        assertEquals(
            "http://admin:secret@127.0.0.1:7897",
            processBuilder.environment()["HTTPS_PROXY"],
        )
        assertTrue(processBuilder.environment()["NO_PROXY"].orEmpty().contains("127.0.0.1"))
    }

    @Test
    fun createProcessBuilderCanStripInheritedProxy() {
        val processBuilder =
            OpenCodeServerProtocol.createProcessBuilder(
                projectBasePath = null,
                password = "secret-password",
                path = "test-path",
                httpProxy = IdeHttpProxy(IdeHttpProxy.Protocol.HTTP, "127.0.0.1", 7897),
                stripInheritedProxy = true,
            )

        assertNull(processBuilder.environment()["HTTP_PROXY"])
        assertNull(processBuilder.environment()["HTTPS_PROXY"])
    }

    @Test
    fun createProcessBuilderUsesDetectedExecutablePathForLaunch() {
        val projectDirectory = tempDir("opencode-project")
        val executableDirectory = tempDir("opencode-bin")
        val executable = executableDirectory.resolve("opencode").toFile()
        try {
            executable.writeText("")
            executable.setExecutable(true)

            val processBuilder =
                OpenCodeServerProtocol.createProcessBuilder(
                    projectBasePath = projectDirectory.toString(),
                    password = "secret-password",
                    path = executableDirectory.toString(),
                )

            assertEquals(executable.absolutePath, processBuilder.command().first())
        } finally {
            executable.delete()
            executableDirectory.toFile().delete()
            projectDirectory.toFile().delete()
        }
    }

    @Test
    fun createProcessBuilderKeepsDefaultDirectoryWhenProjectPathIsMissing() {
        val processBuilder =
            OpenCodeServerProtocol.createProcessBuilder(
                projectBasePath = null,
                password = "secret-password",
                path = "test-path",
            )

        assertNull(processBuilder.directory())
    }

    @Test
    fun resolvePathPreservesCurrentEntriesAndAddsCommonEntriesWithoutDuplicates() {
        val currentPath = listOf("/custom/bin", "/usr/bin").joinToString(File.pathSeparator)

        assertEquals(
            listOf("/custom/bin", "/usr/bin", "/bin").joinToString(File.pathSeparator),
            OpenCodeServerProtocol.resolvePath(currentPath, listOf("/usr/bin", "/bin")),
        )
    }

    @Test
    fun resolvePathAddsExpandedWindowsPackageManagerLocations() {
        val path =
            OpenCodeServerProtocol.resolvePath(
                currentPath = "",
                environment =
                    mapOf(
                        "APPDATA" to "C:\\Users\\Alice\\AppData\\Roaming",
                        "LOCALAPPDATA" to "C:\\Users\\Alice\\AppData\\Local",
                        "USERPROFILE" to "C:\\Users\\Alice",
                        "PROGRAMDATA" to "C:\\ProgramData",
                        "NVM_HOME" to "C:\\Users\\Alice\\AppData\\Roaming\\nvm",
                    ),
            )

        assertTrue(path.contains("C:\\Users\\Alice\\AppData\\Roaming\\npm"))
        assertTrue(path.contains("C:\\Users\\Alice\\AppData\\Local\\pnpm"))
        assertTrue(path.contains("C:\\Users\\Alice\\scoop\\shims"))
        assertTrue(path.contains("C:\\ProgramData\\chocolatey\\bin"))
        assertFalse(path.contains("%APPDATA%"))
        assertFalse(path.contains("%USERNAME%"))
    }

    @Test
    fun resolvePathAddsHomeInstallLocations() {
        val path =
            OpenCodeServerProtocol.resolvePath(
                currentPath = "",
                environment = mapOf("HOME" to "/Users/alice"),
            )

        assertTrue(path.contains("/Users/alice/.opencode/bin"))
        assertTrue(path.contains("/Users/alice/.local/bin"))
    }

    @Test
    fun resolveExecutableForLaunchKeepsBareNameWhenMissing() {
        assertEquals(
            "sbx",
            OpenCodeServerProtocol.resolveExecutableForLaunch(
                "sbx",
                path = "/tmp/does-not-exist-opencode-path",
            ),
        )
    }

    @Test
    fun detectExecutablePathFindsExecutableOnPath() {
        val executableDirectory = tempDir("opencode-bin")
        val executable = executableDirectory.resolve("opencode").toFile()
        try {
            executable.writeText("")
            executable.setExecutable(true)

            assertEquals(
                executable.absolutePath,
                OpenCodeServerProtocol.detectExecutablePath(path = executableDirectory.toString()),
            )
        } finally {
            executable.delete()
            executableDirectory.toFile().delete()
        }
    }

    @Test
    fun detectExecutablePathFindsWindowsCommandShimOnPath() {
        val executableDirectory = tempDir("opencode-bin")
        val executable = executableDirectory.resolve("opencode.cmd").toFile()
        try {
            executable.writeText("")

            assertEquals(
                executable.absolutePath,
                OpenCodeServerProtocol.detectExecutablePath(path = executableDirectory.toString()),
            )
        } finally {
            executable.delete()
            executableDirectory.toFile().delete()
        }
    }

    @Test
    fun detectExecutablePathPrefersWindowsCommandShimOverExtensionlessNpmShellShim() {
        val executableDirectory = tempDir("opencode-bin")
        val shellShim = executableDirectory.resolve("opencode").toFile()
        val commandShim = executableDirectory.resolve("opencode.cmd").toFile()
        try {
            shellShim.writeText("#!/bin/sh\n")
            shellShim.setExecutable(true)
            commandShim.writeText("")

            assertEquals(
                commandShim.absolutePath,
                OpenCodeServerProtocol.detectExecutablePath(
                    path = executableDirectory.toString(),
                    osName = "Windows 11",
                ),
            )
        } finally {
            shellShim.delete()
            commandShim.delete()
            executableDirectory.toFile().delete()
        }
    }

    @Test
    fun detectExecutablePathReturnsNullWhenExecutableIsMissing() {
        val executableDirectory = tempDir("opencode-bin")
        try {
            assertNull(
                OpenCodeServerProtocol.detectExecutablePath(path = executableDirectory.toString()),
            )
        } finally {
            executableDirectory.toFile().delete()
        }
    }

    @Test
    fun resolveExecutableForLaunchFallsBackToCommandNameWhenExecutableIsMissing() {
        val executableDirectory = tempDir("opencode-bin")
        try {
            assertEquals(
                "opencode",
                OpenCodeServerProtocol.resolveExecutableForLaunch(
                    path = executableDirectory.toString(),
                ),
            )
        } finally {
            executableDirectory.toFile().delete()
        }
    }

    @Test
    fun toCefZoomLevelConvertsPercentageScale() {
        assertEquals(0.0, OpenCodeServerProtocol.toCefZoomLevel(100), 0.0001)
        assertEquals(1.0, OpenCodeServerProtocol.toCefZoomLevel(120), 0.0001)
        assertTrue(OpenCodeServerProtocol.toCefZoomLevel(80) < 0.0)
    }

    @Test
    fun parseServerUrlAcceptsOpenCodeOutputAndTrimsTrailingSlash() {
        assertEquals(
            "http://127.0.0.1:60482",
            OpenCodeServerProtocol.parseServerUrl(
                "OpenCode server listening on http://127.0.0.1:60482/",
            ),
        )
        assertEquals(
            "http://localhost:4096",
            OpenCodeServerProtocol.parseServerUrl(
                "opencode server listening on http://localhost:4096",
            ),
        )
        assertEquals(
            "http://127.0.0.1:50839",
            OpenCodeServerProtocol.parseServerUrl("server listening on http://127.0.0.1:50839"),
        )
        assertNull(OpenCodeServerProtocol.parseServerUrl("starting server"))
    }

    @Test
    fun listenBannersRequireAnExplicitLoopbackOrigin() {
        val origin = "http://127.0.0.1:4096"
        for (invalid in
            listOf(
                "command output: server listening on $origin",
                "server listening on $origin extra text",
                "server listening on $origin/path",
                "server listening on $origin?x=1",
                "server listening on $origin#fragment",
                "server listening on http://user@127.0.0.1:4096",
                "server listening on http://127.0.0.1",
                "server listening on http://127.0.0.1:0",
                "server listening on http://127.0.0.1:65536",
            )) assertNull(invalid, OpenCodeServerProtocol.parseServerUrl(invalid))
    }

    @Test
    fun parseServerUrlRejectsNonLoopbackHosts() {
        assertNull(
            OpenCodeServerProtocol.parseServerUrl(
                "OpenCode server listening on http://192.168.1.10:60482",
            ),
        )
        assertNull(
            OpenCodeServerProtocol.parseServerUrl(
                "OpenCode server listening on http://example.com:60482",
            ),
        )
        assertNull(OpenCodeServerProtocol.parseServerUrl("server listening on http://0.0.0.0:4096"))
        assertFalse(OpenCodeServerProtocol.isLoopbackServerUrl("http://10.0.0.1:4096"))
        assertFalse(OpenCodeServerProtocol.isLoopbackServerUrl("http://0.0.0.0:4096"))
        assertTrue(OpenCodeServerProtocol.isLoopbackServerUrl("http://127.0.0.1:4096"))
        assertTrue(OpenCodeServerProtocol.isLoopbackServerUrl("http://localhost:4096"))
        val published = OpenCodeServerProtocol.publishedSandboxUrl(49161)
        assertEquals("http://127.0.0.1:49161", published)
        assertTrue(OpenCodeServerProtocol.isLoopbackServerUrl(published))
    }

    @Test
    fun buildServerRootUrlTrimsTrailingSlash() {
        assertEquals(
            "http://127.0.0.1:60482",
            OpenCodeServerProtocol.buildServerRootUrl("http://127.0.0.1:60482/"),
        )
    }

    @Test
    fun buildProjectUrlLoadsServerRootWithoutProjectPath() {
        assertEquals(
            "http://127.0.0.1:60482",
            OpenCodeServerProtocol.buildProjectUrl("http://127.0.0.1:60482/"),
        )
    }

    @Test
    fun buildProjectUrlLoadsCurrentProjectSessionPage() {
        assertEquals(
            "http://127.0.0.1:60482/L1VzZXJzL3NhbXBsZS9NeSBQcm9qZWN0/session",
            OpenCodeServerProtocol.buildProjectUrl(
                "http://127.0.0.1:60482/",
                "/Users/sample/My Project",
            ),
        )
    }

    @Test
    fun buildServerSessionUrlBuildsTheNativeServerRoute() {
        // serverKey is base64url (no padding) of the origin - the same encoding the SPA uses.
        assertEquals(
            "http://127.0.0.1:60482/",
            OpenCodeServerProtocol.buildServerSessionUrl("http://127.0.0.1:60482/"),
        )
        assertEquals(
            "http://127.0.0.1:60482/server/aHR0cDovLzEyNy4wLjAuMTo2MDQ4Mg/session/ses_abc123",
            OpenCodeServerProtocol.buildServerSessionUrl("http://127.0.0.1:60482/", "ses_abc123"),
        )
    }

    @Test
    fun runeSessionRoutesUseQueryAndParseBothFrontendForms() {
        assertTrue(OpenCodeServerProtocol.isRuneWebUi("2.6.1"))
        assertTrue(OpenCodeServerProtocol.isRuneWebUi(" v2.6.0 "))
        assertTrue(OpenCodeServerProtocol.isRuneWebUi("V2.6.4"))
        assertFalse(OpenCodeServerProtocol.isRuneWebUi("2.5.1"))
        assertFalse(OpenCodeServerProtocol.isRuneWebUi("development"))
        val rune =
            OpenCodeServerProtocol.buildServerSessionUrl(
                "http://127.0.0.1:60482/",
                "ses_abc123",
                "2.6.1",
            )
        assertEquals("http://127.0.0.1:60482/?session=ses_abc123", rune)
        assertEquals(
            "http://127.0.0.1:60482/?directory=%2Ftmp%2Fproject",
            OpenCodeServerProtocol.buildServerSessionUrl(
                "http://127.0.0.1:60482/",
                null,
                "2.6.1",
                "/tmp/project",
            ),
        )
        assertEquals(
            "http://127.0.0.1:60482/",
            OpenCodeServerProtocol.buildServerSessionUrl(
                "http://127.0.0.1:60482/",
                null,
                "2.6.1",
            ),
        )
        assertEquals("ses_abc123", OpenCodeServerProtocol.sessionIdFromUrl(rune))
        val solid =
            OpenCodeServerProtocol.buildServerSessionUrl("http://127.0.0.1:60482", "ses_abc123")
        assertEquals(
            "ses_abc123",
            OpenCodeServerProtocol.sessionIdFromUrl(solid),
        )
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                "http://127.0.0.1:60482",
                solid,
                rune,
            ),
        )
    }

    @Test
    fun runeRouteComparisonNormalizesQueryOrderAndEncoding() {
        val server = "http://127.0.0.1:60482"
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                "$server/?directory=%2Ftmp%2Fmy%20project&session=ses%5Fabc123",
                "$server/?session=ses_abc123&directory=/tmp/my+project",
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                "$server/?location%5Bdirectory%5D=%2Ftmp%2Fmy%20project&session=ses_abc123",
                "/?session=ses%5Fabc123&directory=%2Ftmp%2Fmy+project",
            ),
        )
    }

    @Test
    fun runeRouteComparisonRejectsDifferentSessionOrDirectory() {
        val server = "http://127.0.0.1:60482"
        val current = "$server/?session=ses_abc123&directory=%2Ftmp%2Fone"
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                current,
                "$server/?directory=%2Ftmp%2Ftwo&session=ses_abc123",
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                current,
                "$server/?directory=%2Ftmp%2Fone&session=ses_xyz789",
            ),
        )
    }

    @Test
    fun runeRouteComparisonKeepsViewParamsExact() {
        val server = "http://127.0.0.1:60482"
        val current = "$server/?session=ses_abc123&directory=%2Ftmp%2Fproject"
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                current,
                "$server/?session=ses_abc123&directory=%2Ftmp%2Fproject&view=settings",
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                "$server/?session=ses_abc123&directory=%2Ftmp%2Fproject&view=settings",
                "$server/?session=ses_abc123&directory=%2Ftmp%2Fproject&view=general",
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                "$server/?session=ses_abc123&view=settings",
                "$server/?session=ses_abc123",
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                "$server/?session=ses_abc123&directory=%2Ftmp%2Fproject&view=settings",
                "/?session=ses_abc123&directory=%2Ftmp%2Fproject&view=settings",
            ),
        )
    }

    @Test
    fun solidLocationQueriesKeepExactRouteHandling() {
        val server = "http://127.0.0.1:60482"
        val path = OpenCodeServerProtocol.buildSessionRoute(server, "/tmp", "ses_abc123")
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                "$server$path?location%5Bdirectory%5D=%2Ftmp%2Fone",
                "$path?location%5Bdirectory%5D=%2Ftmp%2Ftwo",
            ),
        )
    }

    @Test
    fun runeRouteDirectoryUsesOnlyOneExactQueryDirectory() {
        assertEquals(
            "/tmp/project",
            OpenCodeServerProtocol.routeDirectoryFromUrl(
                "http://127.0.0.1:60482/?session=ses_one&directory=%2Ftmp%2Fproject",
            ),
        )
        assertEquals(
            "/tmp/project",
            OpenCodeServerProtocol.routeDirectoryFromUrl(
                "http://127.0.0.1:60482/?location%5Bdirectory%5D=%2Ftmp%2Fproject",
            ),
        )
        assertNull(
            OpenCodeServerProtocol.routeDirectoryFromUrl(
                "http://127.0.0.1:60482/?directory=%2Fone&directory=%2Ftwo",
            ),
        )
        assertNull(
            OpenCodeServerProtocol.routeDirectoryFromUrl(
                "http://127.0.0.1:60482/?notdirectory=%2Ftmp%2Fproject",
            ),
        )
    }

    @Test
    fun duplicateRuneSessionQueriesFailClosed() {
        val server = "http://127.0.0.1:60482"
        val duplicate = "$server/?session=ses_one&session=ses_two"
        assertNull(OpenCodeServerProtocol.sessionIdFromUrl(duplicate))
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(server, duplicate, duplicate),
        )
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                "$server/?session=ses_one&session=ses_one",
                "$server/?session=ses_one&session=ses_one",
            ),
        )
        assertNull(
            OpenCodeServerProtocol.sessionIdFromUrl(
                "$server/?session=ses_one&directory=%2Fone&directory=%2Ftwo",
            ),
        )
        assertEquals(
            "ses_one",
            OpenCodeServerProtocol.sessionIdFromUrl("$server/?%73ession=ses_one"),
        )
        for (route in
            listOf(
                "/?session=ses_",
                "/?session=ses_one&directory=relative",
                "/server/key/session/ses_one?session=ses_other",
                "/server/key/session/ses_one/session/ses_other",
            )) {
            assertNull(route, OpenCodeServerProtocol.sessionIdFromUrl(server + route))
        }
    }

    @Test
    fun unsupportedOpenCodeVersionsAreDetectedAgainstTheCentralMinimum() {
        assertEquals("1.18.0", OpenCodeServerProtocol.MINIMUM_SUPPORTED_OPENCODE_VERSION)
        assertTrue(OpenCodeServerProtocol.isOpenCodeVersionUnsupported("1.17.9"))
        assertTrue(OpenCodeServerProtocol.isOpenCodeVersionUnsupported("v1.17.9"))
        assertTrue(OpenCodeServerProtocol.isOpenCodeVersionUnsupported("1.18.0-rc.1"))
        assertFalse(OpenCodeServerProtocol.isOpenCodeVersionUnsupported("1.18.0"))
        assertFalse(OpenCodeServerProtocol.isOpenCodeVersionUnsupported("1.18.1"))
        assertFalse(OpenCodeServerProtocol.isOpenCodeVersionUnsupported("2.0.0"))
        assertFalse(OpenCodeServerProtocol.isOpenCodeVersionUnsupported("development"))
        assertFalse(OpenCodeServerProtocol.isOpenCodeVersionUnsupported(null))
    }

    @Test
    fun externalHttpUrlAllowsOnlyHttpLinksOutsideOpenCodeOrigin() {
        val serverUrl = "http://127.0.0.1:4096"

        assertEquals(
            "https://example.com/docs",
            OpenCodeServerProtocol.externalHttpUrl("https://example.com/docs", serverUrl),
        )
        assertEquals(
            "http://example.com/docs",
            OpenCodeServerProtocol.externalHttpUrl(" http://example.com/docs ", serverUrl),
        )
        assertNull(OpenCodeServerProtocol.externalHttpUrl("http://127.0.0.1:4096/docs", serverUrl))
        assertNull(OpenCodeServerProtocol.externalHttpUrl("/docs", serverUrl))
        assertNull(OpenCodeServerProtocol.externalHttpUrl("mailto:test@example.com", serverUrl))
    }

    @Test
    fun logIndicatesPortConflictMatchesKnownFailurePatterns() {
        assertTrue(
            OpenCodeServerProtocol.logIndicatesPortConflict(
                listOf("Error: listen EADDRINUSE: address already in use 127.0.0.1:4096"),
                4096,
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.logIndicatesPortConflict(
                listOf("error: Failed to start server. Is port 4096 in use?"),
                4096,
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.logIndicatesPortConflict(
                listOf("ServeError:", "Failed to start server. Is port 40960 in use?"),
                4096,
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.logIndicatesPortConflict(
                listOf("listen EADDRINUSE: address already in use 127.0.0.1:3000"),
                4096,
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.logIndicatesPortConflict(
                listOf("opencode server listening on http://127.0.0.1:4096"),
                4096,
            ),
        )
        assertFalse(OpenCodeServerProtocol.logIndicatesPortConflict(emptyList(), 4096))
    }

    @Test
    fun aBareOneXServeErrorRequiresAnOccupiedLoopbackPort() {
        val output = listOf("Error: Unexpected error", "ServeError")
        val port =
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { occupied ->
                assertTrue(
                    OpenCodeServerProtocol.logIndicatesPortConflict(output, occupied.localPort),
                )
                assertFalse(
                    OpenCodeServerProtocol.logIndicatesPortConflict(
                        listOf("config error"),
                        occupied.localPort,
                    ),
                )
                occupied.localPort
            }
        assertFalse(OpenCodeServerProtocol.logIndicatesPortConflict(output, port))
        assertFalse(OpenCodeServerProtocol.logIndicatesPortConflict(output, 0))
    }

    @Test
    fun lifecycleStatusNamesTheCurrentRuntimeAndItsState() {
        val html =
            formatOpenCodeServerLifecycleStatusText(
                OpenCodeServerLifecycleState.STARTING,
                "native:example",
            )

        assertTrue(html.contains("&#9679;"))
        assertTrue(html.contains("#FFC107"))
        assertTrue(html.contains("Dedicated Server: Starting"))
        assertTrue(
            formatOpenCodeServerLifecycleStatusText(
                    OpenCodeServerLifecycleState.STOPPED,
                    "service:example",
                )
                .contains("Shared Service: Disconnected"),
        )
        assertTrue(
            formatOpenCodeServerLifecycleStatusText(
                    OpenCodeServerLifecycleState.RUNNING,
                    "sbx:example",
                )
                .contains("Docker Sandbox: Running"),
        )
    }

    @Test
    fun statusShowsTheReleaseAndAddressWithProtocolOnlyAsFallback() {
        val url = "http://127.0.0.1:4096"
        assertEquals(
            "OpenCode 1.18.23 · $url",
            formatOpenCodeServerStatusDetail(url, "1.18.23", OpenCodeWireProtocol.V1_18),
        )
        assertEquals(
            "OpenCode 2.0.5 · $url",
            formatOpenCodeServerStatusDetail(url, "2.0.5", OpenCodeWireProtocol.V2_CLI),
        )
        assertEquals(
            "API 2.x · $url",
            formatOpenCodeServerStatusDetail(url, null, OpenCodeWireProtocol.V2_CLI),
        )
        assertEquals(url, formatOpenCodeServerStatusDetail(url, null))
    }

    @Test
    fun localFileDropTextUsesOpenCodeProjectRelativeConvention() {
        val projectRoot = tempDir("opencode-project")
        try {
            val file = projectRoot.resolve("src/main/App.kt")
            Files.createDirectories(file.parent)
            Files.writeString(file, "fun main() {}")

            assertEquals(
                "file:src/main/App.kt",
                OpenCodeServerProtocol.localFileDropText(file.toFile(), projectRoot.toString()),
            )
        } finally {
            projectRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun localFileDropTextRejectsFilesOutsideProject() {
        val projectRoot = tempDir("opencode-project")
        val outsideRoot = tempDir("opencode-outside")
        try {
            val file = outsideRoot.resolve("outside.txt")
            Files.writeString(file, "outside")

            assertNull(
                OpenCodeServerProtocol.localFileDropText(file.toFile(), projectRoot.toString()),
            )
        } finally {
            projectRoot.toFile().deleteRecursively()
            outsideRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun parseSessionInfoReadsBareAndEnvelopedSessions() {
        val bare =
            OpenCodeSessionApi.parseSessionInfo(
                """{"id":"ses_1","title":"Fix the build","directory":"/tmp/project"}""",
                OpenCodeWireProtocol.V1_18,
            )!!
        assertEquals("ses_1", bare.id)
        assertEquals("Fix the build", bare.title)
        assertNull(bare.parentID)
        assertEquals("/tmp/project", bare.directory)

        val enveloped =
            OpenCodeSessionApi.parseSessionInfo(
                """{"data":{"id":"ses_2","title":"Subtask","parentID":"ses_1","projectID":"project","location":{"directory":"/private/tmp/other"},"directory":"/tmp/other"}}""",
                OpenCodeWireProtocol.V2_CLI,
            )!!
        assertEquals("Subtask", enveloped.title)
        assertEquals("ses_1", enveloped.parentID)
        assertEquals("/private/tmp/other", enveloped.directory)

        val untitled =
            OpenCodeSessionApi.parseSessionInfo(
                """{"id":"ses_3","directory":"/project"}""",
                OpenCodeWireProtocol.V1_18_EMBEDDED_V2,
            )!!
        assertEquals("", untitled.title)
    }

    @Test
    fun parseSessionInfoRejectsMalformedResponses() {
        for (body in
            listOf(
                "",
                "not json",
                "[]",
                "{}",
                """{"title":"Missing id","directory":"/project"}""",
                """{"id":"ses_1","directory":"/project","time":false}""",
                """{id:"ses_1","directory":"/project"}""",
            )) {
            assertNull(body, OpenCodeSessionApi.parseSessionInfo(body, OpenCodeWireProtocol.V1_18))
        }
    }

    @Test
    fun lookupsRequireTheEnvelopeAndOwnerOfTheConnectedProtocol() {
        val classic = """{"id":"ses_1","directory":"/project","projectID":"project"}"""
        val cli = """{"id":"ses_1","location":{"directory":"/project"},"projectID":"project"}"""
        for (field in listOf("id", "projectID", "directory", "location")) {
            val mixed = """{"$field":"other","data":$cli}"""
            assertNull(
                mixed,
                OpenCodeSessionApi.parseSessionInfo(mixed, OpenCodeWireProtocol.V2_CLI),
            )
        }
        for (protocol in OpenCodeWireProtocol.entries) {
            for (record in listOf(classic, cli)) {
                for (body in listOf(record, """{"data":$record}""")) {
                    val expected =
                        when (protocol) {
                            OpenCodeWireProtocol.V1_18,
                            OpenCodeWireProtocol.V1_18_EMBEDDED_V2 -> body == classic
                            OpenCodeWireProtocol.V2_CLI -> body != record && record == cli
                            OpenCodeWireProtocol.UNKNOWN -> false
                        }
                    assertEquals(
                        "$protocol $body",
                        expected,
                        OpenCodeSessionApi.parseSessionInfo(body, protocol) != null,
                    )
                }
            }
        }
    }

    @Test
    fun recoveryRecognizesArchivedAndRevertedSessionsOnBothProtocols() {
        val fields = """"id":"ses_1","time":{"archived":123},"revert":{"messageID":"msg_2"}"""
        for ((protocol, body) in
            listOf(
                OpenCodeWireProtocol.V1_18 to """{$fields,"directory":"/project"}""",
                OpenCodeWireProtocol.V2_CLI to
                    """{"data":{$fields,"location":{"directory":"/project"},"projectID":"project"}}""",
            )) {
            val info = checkNotNull(OpenCodeSessionApi.parseSessionInfo(body, protocol))
            assertTrue(info.archived)
            assertTrue(info.hasRevert)
        }
        val current =
            checkNotNull(
                OpenCodeSessionApi.parseSessionInfo(
                    """{"id":"ses_2","time":{"archived":null},"revert":null,"directory":"/project"}""",
                    OpenCodeWireProtocol.V1_18,
                ),
            )
        assertFalse(current.archived)
        assertFalse(current.hasRevert)
    }

    @Test
    fun parseSessionChildrenReadsBareAndEnvelopedArrays() {
        val bare =
            OpenCodeSessionApi.parseClassicSessionChildren(
                """[{"id":"ses_child","title":"Subtask","parentID":"ses_1","directory":"/project"}]""",
            )
        assertEquals(listOf("ses_child"), bare.map { it.id })
        assertEquals(listOf("ses_1"), bare.map { it.parentID })

        val enveloped =
            OpenCodeSessionApi.parseClassicSessionChildren(
                """{"data":[{"id":"ses_2","parentID":"ses_1","directory":"/project"},{"id":"ses_3","parentID":"ses_1","directory":"/project"}]}""",
            )
        assertEquals(listOf("ses_2", "ses_3"), enveloped.map { it.id })
    }

    @Test
    fun parseSessionChildrenRejectsMalformedResponses() {
        for (body in
            listOf(
                "",
                "not json",
                "{}",
                """{"data":{}}""",
                """[{"title":"Missing id","directory":"/project"}]""",
                """[{"id":"ses_child","parentID":"ses_1","location":{"directory":"/project"}}]""",
                """[{"id":"ses_child","parentID":"ses_1","directory":"/other","location":{"directory":"/project"}}]""",
            )) {
            assertTrue(body, OpenCodeSessionApi.parseClassicSessionChildren(body).isEmpty())
        }
    }

    @Test
    fun buildSessionRouteEncodesDirectoryAndSession() {
        val root = OpenCodeServerProtocol.buildSessionRoute("/tmp/project", null)
        assertEquals("/" + OpenCodeServerProtocol.encodeDirectory("/tmp/project"), root)
        assertEquals(root, OpenCodeServerProtocol.buildSessionRoute("/tmp/project", ""))
        assertEquals(
            "$root/session/ses_1",
            OpenCodeServerProtocol.buildSessionRoute("/tmp/project", "ses_1"),
        )
        // With a server URL, prefer the 1.18 directoryless route the SPA actually uses.
        val serverRoute =
            OpenCodeServerProtocol.buildSessionRoute(
                "http://127.0.0.1:60482",
                "/tmp/project",
                "ses_1",
            )
        assertEquals(
            "/server/${OpenCodeServerProtocol.encodeDirectory("http://127.0.0.1:60482")}/session/ses_1",
            serverRoute,
        )
    }

    @Test
    fun sessionIdFromUrlReadsClassicAndServerRoutes() {
        assertEquals(
            "ses_abc123",
            OpenCodeServerProtocol.sessionIdFromUrl(
                "http://127.0.0.1:1234/L3RtcC9wcm9qZWN0/session/ses_abc123",
            ),
        )
        assertEquals(
            "ses_abc123",
            OpenCodeServerProtocol.sessionIdFromUrl(
                OpenCodeServerProtocol.buildServerSessionUrl(
                    "http://127.0.0.1:1234",
                    "ses_abc123",
                ) + "?x=1#frag",
            ),
        )
        assertNull(OpenCodeServerProtocol.sessionIdFromUrl(null))
        assertNull(OpenCodeServerProtocol.sessionIdFromUrl("http://127.0.0.1:1234/L3RtcA/session"))
        assertNull(OpenCodeServerProtocol.sessionIdFromUrl("http://127.0.0.1:1234/new-session"))
        assertNull(
            OpenCodeServerProtocol.sessionIdFromUrl(
                "http://127.0.0.1:1234/x/session/ses%2F..%2Fevil",
            ),
        )
    }

    @Test
    fun onlyTheLivePanelCanDismissSessionNotifications() {
        val origin = "http://ocwp-a.localhost:4096"
        val other = "http://ocwp-b.localhost:4096"
        for (version in listOf("1.19.6", "2.5.1", "2.6.4")) {
            val url = OpenCodeServerProtocol.buildServerSessionUrl(origin, "ses_a", version)
            assertEquals("ses_a", OpenCodeServerProtocol.sessionIdForPage(origin, url))
            assertNull(OpenCodeServerProtocol.sessionIdForPage(other, url))
            assertNull(OpenCodeServerProtocol.sessionIdForPage(null, url))
            assertNull(OpenCodeServerProtocol.sessionIdForPage(origin, "about:blank"))
        }
        val foreign =
            OpenCodeServerProtocol.buildServerSessionUrl(other, "ses_a").replace(other, origin)
        assertNull(OpenCodeServerProtocol.sessionIdForPage(origin, foreign))
        assertNull(
            OpenCodeServerProtocol.sessionIdForPage(origin, "$origin/?session=ses_a&session=ses_b"),
        )
    }

    @Test
    fun serverRoutesBelongToTheirExactBrowserOrigin() {
        val origin = "http://ocwp-a.localhost:4096"
        val path = OpenCodeServerProtocol.buildSessionRoute(origin, "/workspace", "ses_a")
        val session = origin + path
        val loopback = "http://127.0.0.1:4096"
        val other = OpenCodeServerProtocol.buildSessionRoute(loopback, "/workspace", "ses_a")
        assertTrue(OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(origin, session, path))
        for (invalid in
            listOf(
                origin + other,
                "$origin/prefix$path",
                "$origin/session/ses_a",
                "$origin/invalid/session/ses_a",
                "$origin/server/other/session/ses_a",
                "$session?session=ses_a",
                "$session//",
                session.replace("ses_a", "ses%5Fa"),
                session.replace("/session/", "/%73ession/"),
                session.removePrefix("http:"),
            )) {
            assertNull(invalid, OpenCodeServerProtocol.navigationRoute(invalid))
            assertFalse(
                invalid,
                OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(origin, invalid, invalid),
            )
            assertFalse(
                invalid,
                OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(origin, session, invalid),
            )
        }
        assertFalse(OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(origin, session, other))
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(origin, session, loopback + other),
        )
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(origin, session, loopback + path),
        )
        for ((server, browser) in
            listOf(
                "http://LOCALHOST:80" to "http://localhost",
                "https://LOCALHOST:443" to "https://localhost",
            )) {
            val url = OpenCodeServerProtocol.buildServerSessionUrl(server, "ses_a")
            assertEquals(
                "$server/server/${OpenCodeServerProtocol.encodeDirectory(browser)}/session/ses_a",
                url,
            )
            assertEquals("ses_a", OpenCodeServerProtocol.sessionIdFromUrl(url))
            assertTrue(
                OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                    server,
                    url.replace(server, browser),
                    url,
                ),
            )
        }
    }

    @Test
    fun projectDisplayNameUsesLastPathSegment() {
        assertEquals("project", OpenCodeServerProtocol.projectDisplayName("/tmp/project"))
        assertEquals("project", OpenCodeServerProtocol.projectDisplayName("/tmp/project/"))
        assertEquals("project", OpenCodeServerProtocol.projectDisplayName("C:\\code\\project\\"))
        assertEquals("/", OpenCodeServerProtocol.projectDisplayName("/"))
    }

    @Test
    fun parseBusySessionIdsKeepsBusyAndRetrySessions() {
        val json =
            """
            {
              "ses_busy": {"type": "busy"},
              "ses_retry": {"type": "retry", "attempt": 2},
              "ses_idle": {"type": "idle"},
              "ses_broken": "busy"
            }
            """
                .trimIndent()

        assertEquals(
            setOf("ses_busy", "ses_retry"),
            OpenCodeServerProtocol.parseBusySessionIds(json),
        )
    }

    @Test
    fun parseBusySessionIdsReadsCliActiveRunningMap() {
        assertEquals(
            setOf("ses_f547e1692ffelWnvCLl1OK8i4s"),
            OpenCodeServerProtocol.parseBusySessionIds(
                wireFixture("v2_cli/session-active-running.json"),
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.parseBusySessionIds(
                    wireFixture("v2_cli/session-active-empty.json"),
                )
                .isEmpty(),
        )
    }

    @Test
    fun parseBusySessionIdsToleratesMalformedResponses() {
        assertTrue(OpenCodeServerProtocol.parseBusySessionIds("").isEmpty())
        assertTrue(OpenCodeServerProtocol.parseBusySessionIds("not json").isEmpty())
        assertTrue(OpenCodeServerProtocol.parseBusySessionIds("[]").isEmpty())
        assertTrue(OpenCodeServerProtocol.parseBusySessionIds("{}").isEmpty())
    }

    @Test
    fun parsePendingRequestIdsReadsRequestIds() {
        val json =
            """
            [
              {"id": "per_1", "sessionID": "ses_1"},
              {"id": "que_2"},
              {"sessionID": "ses_2"},
              {"id": ""},
              "per_3"
            ]
            """
                .trimIndent()

        assertEquals(listOf("per_1", "que_2"), OpenCodeServerProtocol.parsePendingRequestIds(json))
    }

    @Test
    fun parsePendingRequestIdsToleratesMalformedResponses() {
        assertTrue(OpenCodeServerProtocol.parsePendingRequestIds("").isEmpty())
        assertTrue(OpenCodeServerProtocol.parsePendingRequestIds("not json").isEmpty())
        assertTrue(OpenCodeServerProtocol.parsePendingRequestIds("{}").isEmpty())
    }

    @Test
    fun parsePendingRequestsRequiresSafeRequestAndSessionIds() {
        val requests =
            OpenCodeServerProtocol.parsePendingRequests(
                """
                [
                                {"id":"per_1","sessionID":"ses_1"},
                                {"id":"que_2","sessionID":"ses_2"},
                                {"id":"per_1","sessionID":"ses_duplicate"},
                                {"id":"per/unsafe","sessionID":"ses_3"},
                                {"id":"per_4"},
                                {"id":"per_5","sessionID":"not-a-session"}
                            ]
                """
                    .trimIndent(),
            )

        assertEquals(
            listOf(
                OpenCodePendingRequestSummary("per_1", "ses_1"),
                OpenCodePendingRequestSummary("que_2", "ses_2"),
            ),
            requests,
        )
        assertTrue(OpenCodeServerProtocol.parsePendingRequests("{}").isEmpty())
        assertTrue(
            OpenCodeServerProtocol.parsePendingRequestsResult("""[{"id":"per_1"}]""")
                is OpenCodeProtocolResult.Failure,
        )
        assertEquals(
            OpenCodeProtocolResult.Success(listOf(OpenCodePendingRequestSummary("per_1", "ses_1"))),
            OpenCodeServerProtocol.parsePendingRequestsResult(
                """[{"id":"per_1","sessionID":"ses_1"}]""",
            ),
        )
    }

    @Test
    fun parsePendingRequestsReadsCliDataEnvelope() {
        val pending =
            OpenCodeServerProtocol.parsePendingRequests(
                wireFixture("v2_cli/permission-request-pending.json"),
            )
        assertEquals(
            listOf(
                OpenCodePendingRequestSummary(
                    "per_0ab82a936001Ab0k4zIgsRFD7a",
                    "ses_f547e1692ffelWnvCLl1OK8i4s",
                    OpenCodePermissionScope(
                        "external_directory",
                        listOf("/tmp/*"),
                        listOf("/tmp/*"),
                    ),
                ),
            ),
            pending,
        )
        assertTrue(
            OpenCodeServerProtocol.parsePendingRequests(
                    wireFixture("v2_cli/permission-request-empty.json"),
                )
                .isEmpty(),
        )
    }

    @Test
    fun parsePendingRequestsReadsRuneFormEnvelope() {
        assertEquals(
            listOf(OpenCodePendingRequestSummary("frm_1", "ses_1")),
            OpenCodeServerProtocol.parsePendingRequests(
                """{"data":[{"id":"frm_1","sessionID":"ses_1","title":"Choose","fields":[]}]}""",
            ),
        )
    }

    @Test
    fun formRoutesFollowCliVersionAndKeepV1Questions() {
        assertEquals(
            OpenCodeServerProtocol.CLI_FORM_REQUEST_LIST_PATH,
            OpenCodeServerProtocol.cliFormListPath("2.0.3"),
        )
        assertEquals(
            OpenCodeServerProtocol.CLI_FORM_LIST_PATH,
            OpenCodeServerProtocol.cliFormListPath("2.0.4"),
        )
        assertEquals(
            OpenCodeServerProtocol.CLI_FORM_LIST_PATH,
            OpenCodeServerProtocol.cliFormListPath("2.5.1"),
        )
        assertEquals(
            OpenCodeServerProtocol.CLI_FORM_LIST_PATH,
            OpenCodeServerProtocol.cliFormListPath(null),
        )
    }

    @Test
    fun formParsingSkipsOnlyTheGlobalSentinel() {
        val mixed =
            """{"data":[{"id":"frm_global","sessionID":"global"},{"id":"frm_1","sessionID":"ses_1"}]}"""
        assertEquals(
            OpenCodeProtocolResult.Success(listOf(OpenCodePendingRequestSummary("frm_1", "ses_1"))),
            OpenCodeServerProtocol.parsePendingRequestsResult(mixed, allowGlobalForms = true),
        )
        assertEquals(
            OpenCodeProtocolResult.Success(emptyList<OpenCodePendingRequestSummary>()),
            OpenCodeServerProtocol.parsePendingRequestsResult(
                """{"data":[{"id":"frm_global","sessionID":"global"}]}""",
                allowGlobalForms = true,
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.parsePendingRequestsResult(mixed)
                is OpenCodeProtocolResult.Failure,
        )
        assertTrue(
            OpenCodeServerProtocol.parsePendingRequestsResult(
                """{"data":[{"id":"frm_global","sessionID":"global"},{"id":"bad/id","sessionID":"ses_1"}]}""",
                allowGlobalForms = true,
            ) is OpenCodeProtocolResult.Failure,
        )
        assertTrue(
            OpenCodeServerProtocol.parsePendingRequestsResult(
                """{"data":[{"id":"bad/id","sessionID":"global"}]}""",
                allowGlobalForms = true,
            ) is OpenCodeProtocolResult.Failure,
        )
    }

    @Test
    fun permissionNotificationRequiresSafeRecordIds() {
        val base =
            OpenCodeServerProtocol.SystemNotificationPayload(
                id = "id",
                directory = "/tmp",
                route = "/r",
                title = "t",
                body = "b",
                kind = "permission",
                sessionID = "ses_1",
                requestID = "per_1",
            )
        assertTrue(OpenCodeServerProtocol.isPermissionNotification(base))
        assertFalse(OpenCodeServerProtocol.isPermissionNotification(base.copy(kind = "session")))
        assertFalse(OpenCodeServerProtocol.isPermissionNotification(base.copy(requestID = "")))
        assertFalse(OpenCodeServerProtocol.isPermissionNotification(base.copy(requestID = "per_")))
        assertFalse(OpenCodeServerProtocol.isPermissionNotification(base.copy(requestID = "que_1")))
        assertFalse(
            OpenCodeServerProtocol.isPermissionNotification(base.copy(sessionID = "global")),
        )
        assertFalse(
            OpenCodeServerProtocol.isPermissionNotification(base.copy(sessionID = "ses/../evil")),
        )
    }

    @Test
    fun permissionAndQuestionNotificationsDismissByRequest() {
        val permission =
            OpenCodeServerProtocol.SystemNotificationPayload(
                id = "id",
                directory = "/tmp",
                route = "/r",
                title = "t",
                body = "b",
                kind = "permission",
                sessionID = "ses_1",
                requestID = "per_1",
            )
        assertEquals(
            listOf("request:per_1"),
            OpenCodeServerProtocol.notificationDismissKeys(permission),
        )
        assertEquals(
            listOf("request:que_1"),
            OpenCodeServerProtocol.notificationDismissKeys(
                permission.copy(kind = "question", requestID = "que_1"),
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.notificationDismissKeys(permission.copy(requestID = ""))
                .isEmpty(),
        )
    }

    @Test
    fun sessionNotificationsDismissBySession() {
        val session =
            OpenCodeServerProtocol.SystemNotificationPayload(
                id = "id",
                directory = "/tmp",
                route = "/r",
                title = "t",
                body = "b",
                kind = "session",
                sessionID = "ses_1",
                requestID = "",
            )
        assertEquals(
            listOf("session:ses_1"),
            OpenCodeServerProtocol.notificationDismissKeys(session),
        )
        assertTrue(
            OpenCodeServerProtocol.notificationDismissKeys(session.copy(sessionID = "")).isEmpty(),
        )
        assertTrue(
            OpenCodeServerProtocol.notificationDismissKeys(session.copy(sessionID = "ses/../evil"))
                .isEmpty(),
        )
    }

    @Test
    fun openFileLinkRequestParsesHref() {
        val url =
            "${OpenCodeServerProtocol.OPEN_FILE_LINK_SCHEME}://${OpenCodeServerProtocol.OPEN_FILE_LINK_HOST}?href=src%2FMain.kt&base=%2Ftmp%2Fproject"

        assertTrue(OpenCodeServerProtocol.isOpenFileLinkRequest(url))
        assertEquals("src/Main.kt", OpenCodeServerProtocol.openFileLinkHref(url))
        assertEquals("/tmp/project", OpenCodeServerProtocol.openFileLinkBase(url))
        assertFalse(OpenCodeServerProtocol.isOpenFileLinkRequest("https://example.com/src/Main.kt"))
    }

    @Test
    fun openFileLinkPayloadCarriesHrefAndBasePath() {
        val payload = OpenCodeServerProtocol.parseOpenFileLinkPayload("src/Main.kt\n/tmp/project")

        assertNotNull(payload)
        assertEquals("src/Main.kt", payload!!.href)
        assertEquals("/tmp/project", payload.basePath)
        assertNull(payload.partID)
        val withPart =
            OpenCodeServerProtocol.parseOpenFileLinkPayload("src/Main.kt\n/tmp/project\nprt_1")
        assertEquals("prt_1", withPart!!.partID)
        assertNull(OpenCodeServerProtocol.parseOpenFileLinkPayload(""))
    }

    @Test
    fun routeDirectoryFromUrlDecodesOpenCodeProjectRoute() {
        val directory = "/Users/sample/projects/demo"
        val url =
            "http://127.0.0.1:57099/${OpenCodeServerProtocol.encodeDirectory(directory)}/session/license.md"

        assertEquals(directory, OpenCodeServerProtocol.routeDirectoryFromUrl(url))
        // Directoryless 1.18 routes must not invent a project directory from the "server" segment.
        assertNull(
            OpenCodeServerProtocol.routeDirectoryFromUrl(
                "http://127.0.0.1:57099/server/aHR0cDovLzEyNy4wLjAuMTo1NzA5OQ/session/ses_1",
            ),
        )
        assertNull(
            OpenCodeServerProtocol.routeDirectoryFromUrl("http://127.0.0.1:57099/new-session"),
        )

        val uncDirectory = "\\\\server\\share\\project"
        val uncUrl =
            "http://127.0.0.1:57099/${OpenCodeServerProtocol.encodeDirectory(uncDirectory)}/session/ses_1"
        assertEquals(uncDirectory, OpenCodeServerProtocol.routeDirectoryFromUrl(uncUrl))
    }

    @Test
    fun isSameFilesystemPathTreatsWindowsSeparatorsAndDriveCaseAsEquivalent() {
        assertTrue(
            OpenCodeServerProtocol.isSameFilesystemPath(
                "C:\\Source\\Project",
                "c:/source/project/",
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.isSameFilesystemPath(
                "\\\\SERVER\\Share\\Project",
                "//server/share/project/",
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.isSameFilesystemPath("C:\\Source\\Project", "C:/Source/Other"),
        )
    }

    @Test
    fun posixDirectoryKeysKeepLiteralBackslashesInExistingAndMissingDirectories() {
        assumeFalse(com.intellij.openapi.util.SystemInfo.isWindows)
        val root = tempDir("opencode-directory-names").toRealPath()
        val nested = Files.createDirectories(root.resolve("one/two"))
        val literal = Files.createDirectory(root.resolve("one\\two"))
        assertFalse(
            OpenCodeServerProtocol.isSameFilesystemPath(nested.toString(), literal.toString()),
        )
        assertFalse(
            OpenCodeServerProtocol.isSameFilesystemPath(
                nested.resolve("missing").toString(),
                literal.resolve("missing").toString(),
            ),
        )
        assertTrue(OpenCodeServerProtocol.isSameFilesystemPath(literal.toString(), "$literal/"))
    }

    @Test
    fun isSameFilesystemPathResolvesSymlinkAliasesWhenAvailable() {
        val root = tempDir("opencode-path-alias")
        try {
            val target = Files.createDirectory(root.resolve("target"))
            val link = root.resolve("link")
            if (runCatching { Files.createSymbolicLink(link, target) }.isSuccess) {
                assertTrue(
                    OpenCodeServerProtocol.isSameFilesystemPath(link.toString(), target.toString()),
                )
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun rootLocationAndUnboundServerHaveDistinctKeys() {
        assertEquals("/", OpenCodeServerProtocol.directoryKey("/"))
        assertEquals("", OpenCodeServerProtocol.directoryKey(""))
    }

    @Test
    fun aRetargetedAliasCannotBorrowItsOldWorkspaceIdentityOrSandbox() {
        val root = tempDir("opencode-reassigned-link").toRealPath()
        try {
            val first = Files.createDirectory(root.resolve("first")).toString()
            val link = root.resolve("link")
            assumeTrue(
                runCatching { Files.createSymbolicLink(link, Path.of(first)) }.isSuccess,
            )
            val selected = link.toString()
            assertTrue(OpenCodeServerProtocol.isSameFilesystemPath(selected, first))
            val records = SbxSandboxRecordStore()
            records.save(first, SbxSandboxRecord("id-1", "first", "opencode", first))
            records.acknowledgeExposure(first, "reviewed")
            Files.delete(link)
            Files.createDirectory(link)
            assertFalse(OpenCodeServerProtocol.isSameFilesystemPath(selected, first))
            assertNull(records.recordFor(selected))
            assertFalse(records.isExposureAcknowledged(selected, "reviewed"))
            // A pinned path that later becomes a link to another workspace cannot adopt its VM.
            Files.delete(link)
            Files.createSymbolicLink(link, Path.of(first))
            assertNull(records.recordFor(selected))
            assertFalse(records.isExposureAcknowledged(selected, "reviewed"))
            assertEquals("id-1", records.recordFor(first)?.sandboxId)
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun canonicalOpenCodeDirectoryResolvesSymlinkAliases() {
        val root = tempDir("opencode-canonical-dir")
        try {
            val target = Files.createDirectory(root.resolve("target"))
            val link = root.resolve("link")
            if (runCatching { Files.createSymbolicLink(link, target) }.isSuccess) {
                assertEquals(
                    target.toRealPath().toString(),
                    OpenCodeServerProtocol.canonicalOpenCodeDirectory(link.toString()),
                )
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun canonicalOpenCodeDirectoryReturnsTheSamePathForResolvedAndIdentitySpellings() {
        val root = tempDir("opencode-canonical-cache")
        try {
            val first = OpenCodeServerProtocol.canonicalOpenCodeDirectory(root.toString())
            val second = OpenCodeServerProtocol.canonicalOpenCodeDirectory(root.toString())
            assertEquals(first, second)
            assertEquals(first, OpenCodeServerProtocol.canonicalOpenCodeDirectory(first))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun serverDirectoryPrefersTheServerSpellingOfTheSameHostWorkingDirectory() {
        val root = tempDir("opencode-adopt-dir")
        try {
            val target = Files.createDirectory(root.resolve("target"))
            val link = root.resolve("link")
            if (runCatching { Files.createSymbolicLink(link, target) }.isSuccess) {
                assertEquals(
                    target.toRealPath().toString(),
                    OpenCodeHostPaths.serverDirectory(
                        OpenCodeServerBackend.NATIVE_ID,
                        link.toString(),
                        target.toRealPath().toString(),
                    ),
                )
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun serverDirectoryRetainsTheConfiguredWorkingDirectoryWhenTheServerPathIsDifferent() {
        assertEquals(
            "/tmp/project/app",
            OpenCodeHostPaths.serverDirectory(
                OpenCodeServerBackend.NATIVE_ID,
                "/tmp/project/app",
                "/tmp/project",
            ),
        )
    }

    @Test
    fun resolveFileLinkPrefersOpenCodeRouteDirectoryForRelativeLinks() {
        val ideProjectDir = tempDir("opencode-ide-project")
        val openCodeDir = tempDir("opencode-route-project")
        val file = Files.writeString(openCodeDir.resolve("license.md"), "license")

        val target =
            OpenCodeServerProtocol.resolveFileLink(
                "license.md",
                ideProjectDir.toString(),
                openCodeDir.toString(),
            )

        assertNotNull(target)
        assertEquals(file.normalize(), target!!.path)
    }

    @Test
    fun resolveFileLinkChecksEveryExactBaseBeforeGuessing() {
        val guessBase = tempDir("opencode-guess-base")
        val exactBase = tempDir("opencode-exact-base")
        Files.createDirectories(guessBase.resolve("nested/src"))
        Files.writeString(guessBase.resolve("nested/src/Main.kt"), "guess")
        Files.createDirectories(exactBase.resolve("src"))
        val exact = Files.writeString(exactBase.resolve("src/Main.kt"), "exact")

        val target =
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                "src/Main.kt",
                listOf(guessBase.toString(), exactBase.toString()),
            )

        assertEquals(exact.normalize(), target?.path)
    }

    @Test
    fun resolveFileLinkSkipsIncompleteGuessWhenDisabled() {
        val guessBase = tempDir("opencode-no-guess")
        Files.createDirectories(guessBase.resolve("nested/src"))
        val guessed = Files.writeString(guessBase.resolve("nested/src/Main.kt"), "guess")
        val exactBase = tempDir("opencode-no-guess-exact")
        Files.createDirectories(exactBase.resolve("src"))
        val exact = Files.writeString(exactBase.resolve("src/Main.kt"), "exact")

        assertEquals(
            guessed.normalize(),
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "src/Main.kt",
                    listOf(guessBase.toString()),
                )
                ?.path,
        )
        assertNull(
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                "src/Main.kt",
                listOf(guessBase.toString()),
                guessIncomplete = false,
            ),
        )
        assertEquals(
            exact.normalize(),
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "src/Main.kt",
                    listOf(exactBase.toString()),
                    guessIncomplete = false,
                )
                ?.path,
        )
    }

    @Test
    fun resolveFileLinkAllowsDirectoriesOnlyWhenExplicitlyRequested() {
        val base = tempDir("opencode-directory-link")
        val directory = Files.createDirectory(base.resolve("toolkit"))
        val file = Files.writeString(base.resolve("notes.md"), "note")

        assertNull(
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                "toolkit/",
                listOf(base.toString()),
            ),
        )
        assertEquals(
            directory.normalize(),
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "toolkit/",
                    listOf(base.toString()),
                    guessIncomplete = false,
                    allowDirectory = true,
                )
                ?.path,
        )
        assertEquals(
            directory.normalize(),
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "/toolkit/",
                    listOf(base.toString()),
                    guessIncomplete = false,
                    allowDirectory = true,
                )
                ?.path,
        )
        assertEquals(
            file.normalize(),
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "notes.md",
                    listOf(base.toString()),
                    guessIncomplete = false,
                    allowDirectory = true,
                )
                ?.path,
        )
        assertNull(
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                "missing/",
                listOf(base.toString()),
                allowDirectory = true,
            ),
        )
    }

    @Test
    fun toolSourceUsesOnlyTheAssistantAndScriptFilesBoundToItsLiteralRow() {
        val json =
            """{"href":"src/100%, #?.kt","literal":true,"partID":"call_2,call_1",
            "messageByPart":{"call_1":"msg_a","call_2":"msg_b"},
            "scriptFiles":{"call_2":["src/100%, #?.kt","other.kt"]}}"""
        val payload = checkNotNull(OpenCodeServerProtocol.parseOpenFileLinkPayload(json))
        val tool = checkNotNull(payload.tool)
        assertEquals(listOf("msg_b", "msg_a"), tool.messageByPart.values.toList())
        assertEquals(listOf(payload.href, "other.kt"), tool.scriptFiles["call_2"])
        for (bad in
            listOf(
                json.replace("messageByPart", "ignored"),
                json.replace("msg_a", "../other"),
                json.replace("true", "false"),
                json.replace("call_2,call_1", ""),
                json.replace("call_2,call_1", "call_1,call_1"),
                json.replace(""""call_2":[""", """"call_3":["""),
                json.replace("other.kt", ""),
            )) assertNull(OpenCodeServerProtocol.parseOpenFileLinkPayload(bad))
        // Legacy scheme payloads carry no assistant, so they cannot trigger a tool read.
        assertNull(OpenCodeServerProtocol.parseOpenFileLinkPayload("src/A.kt\n/work\nprt_1")?.tool)
    }

    @Test
    fun markdownPayloadAllowsExactDirectoryWithoutSlashAndPreservesPositions() {
        val base = tempDir("opencode-markdown")
        val folder = Files.createDirectories(base.resolve("src/nested"))
        val payload =
            checkNotNull(
                OpenCodeServerProtocol.parseOpenFileLinkPayload(
                    """{"href":"src/nested","basePath":"a\nb","literal":false,"markdown":true}""",
                ),
            )
        assertEquals("a\nb", payload.basePath)
        assertTrue(payload.markdown)
        assertFalse(payload.literal)
        assertEquals(
            folder,
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    payload.href,
                    listOf(base.toString()),
                    allowDirectory = payload.markdown,
                )
                ?.path,
        )
        assertNull(
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                "nested",
                listOf(base.toString()),
                allowDirectory = true,
            ),
        )
        assertNull(
            OpenCodeServerProtocol.parseOpenFileLinkPayload("""{"href":[],"literal":true}"""),
        )
        assertNull(
            OpenCodeServerProtocol.parseOpenFileLinkPayload("""{"href":"x","literal":"yes"}"""),
        )
        for (invalid in listOf(""""basePath":{}""", """"partID":[]""", """"markdown":"true"""")) {
            assertNull(
                OpenCodeServerProtocol.parseOpenFileLinkPayload(
                    """{"href":"x","literal":true,$invalid}""",
                ),
            )
        }
        assertNull(OpenCodeServerProtocol.parseOpenFileLinkPayload("{broken"))
    }

    @Test
    fun escapedLocatorDelimiterIsFilenameDataEvenBeforeAnExplicitPosition() {
        assumeFalse(com.intellij.openapi.util.SystemInfo.isWindows)
        val base = tempDir("opencode-locator")
        val literal = Files.writeString(base.resolve("line.md:42"), "literal")
        Files.writeString(base.resolve("line.md"), "other")
        for (suffix in listOf("", ":7", "#L7", "(7)")) {
            val result =
                OpenCodeServerProtocol.resolveFileLink("line.md%3A42$suffix", base.toString())
            assertEquals(literal, result?.path)
            assertEquals(if (suffix.isEmpty()) null else 6, result?.line)
        }
    }

    @Test
    fun literalRowsResolveWithinTheSelectedMountAndRespectDirectoryIntent() {
        val root = tempDir("opencode-mounts")
        val other = Files.createDirectory(root.resolve("other"))
        val subdirectory = Files.createDirectory(root.resolve("src"))
        val file = Files.writeString(subdirectory.resolve("file.md"), "selected")
        Files.writeString(other.resolve("sibling.md"), "unrelated")
        val mappings = listOf("/other" to other.toString(), "/workspace" to root.toString())
        fun resolve(path: String) =
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                path,
                listOf("/workspace/src"),
                guestToHostPrefixes = mappings,
                allowDirectory = true,
            )
        assertEquals(file, resolve("file.md")?.path)
        assertNull(resolve("file.md/"))
        assertNull(resolve("sibling.md"))
    }

    @Test
    fun openFileLinkPayloadMarksLiteralFileBrowserPaths() {
        fun json(href: String) =
            JsonObject().apply {
                addProperty("href", href)
                addProperty("basePath", "/tmp/project")
                addProperty("partID", "")
                addProperty("literal", true)
            }

        val payload =
            OpenCodeServerProtocol.parseOpenFileLinkPayload(json("toolkit/100% #?:.md").toString())
        assertNotNull(payload)
        assertEquals("toolkit/100% #?:.md", payload!!.href)
        assertEquals("/tmp/project", payload.basePath)
        assertNull(payload.partID)
        assertTrue(payload.literal)

        val newlinePayload =
            OpenCodeServerProtocol.parseOpenFileLinkPayload(json("line\nbreak.md").toString())
        assertEquals("line\nbreak.md", newlinePayload!!.href)
        assertTrue(newlinePayload.literal)
        assertFalse(
            OpenCodeServerProtocol.parseOpenFileLinkPayload("notes.md\n/tmp/project")!!.literal,
        )
    }

    @Test
    fun resolveLiteralFileLinkPreservesPercentAndFragmentNames() {
        val base = tempDir("opencode-literal-percent")
        val directory = Files.createDirectory(base.resolve("toolkit"))
        val names = listOf("100%.md", "100%20.md", "notes#1.md", "percent%25.md", "\u202Enotes.md")
        val files = names.associateWith { Files.writeString(base.resolve(it), "literal") }
        Files.writeString(base.resolve("notes"), "wrong fragment target")
        Files.writeString(base.resolve("notes.md"), "wrong bidi target")

        for ((name, file) in files) {
            assertEquals(
                name,
                file.normalize(),
                OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                        name,
                        listOf(base.toString()),
                    )
                    ?.path,
            )
        }
        assertEquals(
            directory.normalize(),
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                    "toolkit/",
                    listOf(base.toString()),
                    allowDirectory = true,
                )
                ?.path,
        )
        assertNull(
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                "toolkit/",
                listOf(base.toString()),
            ),
        )
        assertNull(
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                "missing/100%.md",
                listOf(base.toString()),
            ),
        )
    }

    @Test
    fun runtimeDirectoryIdentityDistinguishesTrailingWhitespace() {
        assumeFalse(com.intellij.openapi.util.SystemInfo.isWindows)
        val root = tempDir("opencode-directory-identity").toRealPath()
        val plain = Files.createDirectory(root.resolve("work")).toString()
        val spaced = Files.createDirectory(root.resolve("work ")).toString()
        assertEquals(spaced, OpenCodeServerProtocol.canonicalOpenCodeDirectory(spaced))
        assertFalse(OpenCodeServerProtocol.isSameFilesystemPath(plain, spaced))
        assertTrue(OpenCodeServerProtocol.isSameFilesystemPath(spaced, "$spaced/"))
        assertFalse(
            OpenCodeServerBackend.nativeBackendId(plain) ==
                OpenCodeServerBackend.nativeBackendId(spaced),
        )
        val expected = Files.writeString(Path.of(spaced, "notes.md"), "selected")
        Files.writeString(Path.of(plain, "notes.md"), "other")
        assertEquals(expected, OpenCodeServerProtocol.resolveFileLink("notes.md", spaced)?.path)
        assertEquals(
            expected,
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "~/notes.md",
                    listOf(plain),
                    home = spaced,
                )
                ?.path,
        )
    }

    @Test
    fun resolveLiteralFileLinkPreservesWhitespaceInBasePaths() {
        assumeFalse(com.intellij.openapi.util.SystemInfo.isWindows)
        val root = tempDir("opencode-literal-bases")
        val trailingBase = Files.createDirectory(root.resolve("work "))
        val leadingBase = Files.createDirectory(root.resolve(" leading"))
        val trailingCollision = Files.createDirectory(root.resolve("work"))
        val leadingCollision = Files.createDirectory(root.resolve("leading"))
        val trailingFile = Files.writeString(trailingBase.resolve("notes.md"), "trailing")
        val leadingFile = Files.writeString(leadingBase.resolve("notes.md"), "leading")
        Files.writeString(trailingCollision.resolve("notes.md"), "wrong trailing base")
        Files.writeString(leadingCollision.resolve("notes.md"), "wrong leading base")

        assertEquals(
            trailingFile.normalize(),
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                    "notes.md",
                    listOf(trailingBase.toString()),
                )
                ?.path,
        )
        assertEquals(
            leadingFile.normalize(),
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                    "notes.md",
                    listOf(leadingBase.toString()),
                )
                ?.path,
        )
        assertEquals(
            trailingFile.normalize(),
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                    "notes.md",
                    emptyList(),
                    guestToHostPrefixes = listOf("/guest" to trailingBase.toString()),
                )
                ?.path,
        )
    }

    @Test
    fun resolveLiteralFileLinkPreservesUnixQueryAndLocatorNames() {
        assumeFalse(com.intellij.openapi.util.SystemInfo.isWindows)
        val base = tempDir("opencode-literal-unix")
        val directory = Files.createDirectory(base.resolve("toolkit"))
        val names = listOf("what?.md", "line.md:42", " notes.md ", "line\nbreak.md", "   ")
        val files = names.associateWith { Files.writeString(base.resolve(it), "literal") }
        val nested = Files.writeString(directory.resolve("100% #?:.md"), "nested literal")
        Files.writeString(base.resolve("what"), "wrong query target")
        Files.writeString(base.resolve("line.md"), "wrong locator target")
        Files.writeString(base.resolve("notes.md"), "wrong whitespace target")

        for ((name, file) in files) {
            assertEquals(
                name,
                file.normalize(),
                OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                        name,
                        listOf(base.toString()),
                    )
                    ?.path,
            )
        }
        assertEquals(
            nested.normalize(),
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                    "toolkit/100% #?:.md",
                    listOf(base.toString()),
                )
                ?.path,
        )
    }

    @Test
    fun resolveFileLinkGuessUsesCaseInsensitiveFilesystemSemanticsWhenRequested() {
        val base = tempDir("opencode-case-guess")
        Files.createDirectories(base.resolve("nested/src"))
        val actual = Files.writeString(base.resolve("nested/src/Main.kt"), "x")

        val target =
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                "SRC/main.kt",
                listOf(base.toString()),
                caseSensitive = false,
            )

        assertEquals(actual.normalize(), target?.path)
    }

    @Test
    fun resolveFileLinkDoesNotPruneCaseDistinctSourceDirectories() {
        val base = tempDir("opencode-case-prune")
        Files.createDirectories(base.resolve("Build/src"))
        val actual = Files.writeString(base.resolve("Build/src/Main.kt"), "x")

        val target =
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                "src/Main.kt",
                listOf(base.toString()),
                caseSensitive = true,
            )

        assertEquals(actual.normalize(), target?.path)
    }

    @Test
    fun resolveFileLinkDecodesPercentEncodedRelativeLinks() {
        // OpenCode renders markdown links through marked, which runs encodeURI on every href, so
        // any relative path with a space or non-ASCII character arrives percent-encoded. Plain
        // ASCII paths are untouched, which is why only *some* relative links used to fail.
        val base = tempDir("opencode-encoded")
        Files.createDirectories(base.resolve("docs"))
        val spaced = Files.writeString(base.resolve("docs/My File.md"), "x")
        val umlaut = Files.writeString(base.resolve("docs/Ümlaut.md"), "x")
        val plus = Files.writeString(base.resolve("docs/a+b.txt"), "x")

        assertEquals(
            spaced.normalize(),
            OpenCodeServerProtocol.resolveFileLink("docs/My%20File.md", base.toString(), null)
                ?.path,
        )
        assertEquals(
            umlaut.normalize(),
            OpenCodeServerProtocol.resolveFileLink("docs/%C3%9Cmlaut.md", base.toString(), null)
                ?.path,
        )
        // `+` is a literal in a path segment: both spellings must land on the same file.
        assertEquals(
            plus.normalize(),
            OpenCodeServerProtocol.resolveFileLink("docs/a+b.txt", base.toString(), null)?.path,
        )
        assertEquals(
            plus.normalize(),
            OpenCodeServerProtocol.resolveFileLink("docs/a%2Bb.txt", base.toString(), null)?.path,
        )
        // The raw spelling still wins for a name that really contains a percent escape.
        val literal = Files.writeString(base.resolve("docs/100%25.md"), "x")
        assertEquals(
            literal.normalize(),
            OpenCodeServerProtocol.resolveFileLink("docs/100%25.md", base.toString(), null)?.path,
        )
    }

    @Test
    fun resolveFileLinkReadsRelativeFileUrlsWithoutAuthority() {
        // `file:<relative>` is the exact spelling the panel writes for dropped files.
        val base = tempDir("opencode-file-scheme")
        Files.createDirectories(base.resolve("src"))
        val file = Files.writeString(base.resolve("src/Main.kt"), "x")

        assertEquals(
            file.normalize(),
            OpenCodeServerProtocol.resolveFileLink("file:src/Main.kt", base.toString(), null)?.path,
        )
        assertEquals(
            file.normalize(),
            OpenCodeServerProtocol.resolveFileLink("file://src/Main.kt", base.toString(), null)
                ?.path,
        )
    }

    @Test
    fun resolveFileLinkFallsBackToProjectRootForRootRelativeLinks() {
        // `/src/Main.kt` is absolute on Unix but is just as often meant project-relative, and on
        // Windows it is not absolute at all (resolve would drop the drive).
        val base = tempDir("opencode-root-relative")
        Files.createDirectories(base.resolve("src"))
        val file = Files.writeString(base.resolve("src/Main.kt"), "x")

        assertEquals(
            file.normalize(),
            OpenCodeServerProtocol.resolveFileLink("/src/Main.kt", base.toString(), null)?.path,
        )
        // A real absolute path still wins over the project-relative reading.
        val outside = tempDir("opencode-outside")
        val outsideFile = Files.writeString(outside.resolve("Other.kt"), "x")
        assertEquals(
            outsideFile.normalize(),
            OpenCodeServerProtocol.resolveFileLink(outsideFile.toString(), base.toString(), null)
                ?.path,
        )
    }

    @Test
    fun resolveFileLinkOpensRootRelativeWindowsDriveFromMarkdownOutsideTheProject() {
        assumeTrue("Windows drive paths only exist on Windows", File.separatorChar == '\\')
        val project = tempDir("opencode-drive-link-project")
        val outside = tempDir("opencode-drive-link-outside")
        val file = Files.writeString(outside.resolve("Überblick.md"), "x")
        val href = "/${file.toString().replace('\\', '/')}"
        val encoded = href.replace("Ü", "%C3%9C")

        val target =
            OpenCodeServerProtocol.resolveFileLink("$encoded#L12", project.toString(), null)
        assertEquals(file.normalize(), target?.path)
        assertEquals(11, target?.line)
        assertEquals(
            file.normalize(),
            OpenCodeServerProtocol.resolveFileLink(href, project.toString(), null)?.path,
        )
        assertEquals(
            file.normalize(),
            OpenCodeServerProtocol.resolveFileLink(encoded.drop(1), project.toString(), null)?.path,
        )
        assertEquals(
            file.normalize(),
            OpenCodeServerProtocol.resolveFileLink("file://$href", project.toString(), null)?.path,
        )
        assertEquals(
            file.normalize(),
            OpenCodeServerProtocol.resolveFileLink("file://$encoded", project.toString(), null)
                ?.path,
        )
    }

    @Test
    fun resolveFileLinkTrimsDecoratedHrefs() {
        val base = tempDir("opencode-decorated")
        Files.createDirectories(base.resolve("src"))
        val file = Files.writeString(base.resolve("src/Main.kt"), "x")

        for (href in listOf(" src/Main.kt", "src/Main.kt ", "\u202Asrc/Main.kt\u202C")) {
            assertEquals(
                "href $href",
                file.normalize(),
                OpenCodeServerProtocol.resolveFileLink(href, base.toString(), null)?.path,
            )
        }
    }

    @Test
    fun resolveFileLinkComposesRootRelativeLinksWithTrailingLineNumbers() {
        val base = tempDir("opencode-root-line")
        Files.createDirectories(base.resolve("src"))
        val file = Files.writeString(base.resolve("src/Main.kt"), "x")

        val target =
            OpenCodeServerProtocol.resolveFileLink("/src/Main.kt:42", base.toString(), null)
        assertEquals(file.normalize(), target?.path)
        assertEquals(41, target?.line)
    }

    @Test
    fun resolveFileLinkKeepsTrailingColonWhenItIsPartOfTheName() {
        assumeFalse("Windows filenames cannot contain a colon", File.separatorChar == '\\')
        val base = tempDir("opencode-colon")
        Files.createDirectories(base.resolve("src"))
        val literal = Files.writeString(base.resolve("src/Main.kt:42"), "x")

        // The whole spelling exists, so it wins and no line number leaks onto it.
        val target = OpenCodeServerProtocol.resolveFileLink("src/Main.kt:42", base.toString(), null)
        assertEquals(literal.normalize(), target?.path)
        assertNull(target?.line)

        // With the stripped file present too, the line reading wins — the common case.
        val stripped = Files.writeString(base.resolve("src/Main.kt"), "x")
        val lineTarget =
            OpenCodeServerProtocol.resolveFileLink("src/Main.kt:42", base.toString(), null)
        assertEquals(stripped.normalize(), lineTarget?.path)
        assertEquals(41, lineTarget?.line)
    }

    @Test
    fun resolveFileLinkUsesTrailingLineNumberWhenTheFileExists() {
        val base = tempDir("opencode-line-locator")
        Files.createDirectories(base.resolve("src"))
        val file = Files.writeString(base.resolve("src/Main.kt"), "x")

        val target = OpenCodeServerProtocol.resolveFileLink("src/Main.kt:42", base.toString(), null)
        assertEquals(file.normalize(), target?.path)
        assertEquals(41, target?.line)
    }

    @Test
    fun resolveFileLinkCarriesPositionsThroughEncodedSpellings() {
        val base = tempDir("opencode-encoded-line")
        Files.createDirectories(base.resolve("docs"))
        val file = Files.writeString(base.resolve("docs/My File.md"), "x")

        val fragment =
            OpenCodeServerProtocol.resolveFileLink("docs/My%20File.md#L12:5", base.toString(), null)
        assertEquals(file.normalize(), fragment?.path)
        assertEquals(11, fragment?.line)
        assertEquals(4, fragment?.column)

        val query =
            OpenCodeServerProtocol.resolveFileLink(
                "docs/My%20File.md?start=10",
                base.toString(),
                null,
            )
        assertEquals(file.normalize(), query?.path)
        assertEquals(9, query?.line)

        val trailing =
            OpenCodeServerProtocol.resolveFileLink("docs/My%20File.md:8", base.toString(), null)
        assertEquals(file.normalize(), trailing?.path)
        assertEquals(7, trailing?.line)
    }

    @Test
    fun resolveFileLinkSurvivesPathCharactersThatCannotBeParsed() {
        val base = tempDir("opencode-illegal")
        // Percent-decoding can produce characters that are illegal in a path (NUL everywhere,
        // `<>?*|"` on Windows). Those must fail closed, not throw out of the click handler.
        for (href in
            listOf(
                "docs/a%00b.md",
                "docs/a%00b.md:12",
                "src/%3Cname%3E.kt:10",
                "docs/a%zz.md",
                "docs/trailing%",
            )) {
            assertNull(
                "href $href",
                OpenCodeServerProtocol.resolveFileLink(href, base.toString(), null),
            )
        }
    }

    @Test
    fun resolveFileLinkGuessesIncompleteSubPaths() {
        val base = tempDir("opencode-guess")
        Files.createDirectories(base.resolve("packages/app/src"))
        val nested = Files.writeString(base.resolve("packages/app/src/Main.kt"), "x")

        // Reference is missing the leading segments the project actually has.
        assertEquals(
            nested.normalize(),
            OpenCodeServerProtocol.resolveFileLink("src/Main.kt", base.toString(), null)?.path,
        )
        assertEquals(
            nested.normalize(),
            OpenCodeServerProtocol.resolveFileLink("Main.kt", base.toString(), null)?.path,
        )
        // …and keeps the line number from the reference.
        val withLine =
            OpenCodeServerProtocol.resolveFileLink("src/Main.kt:7", base.toString(), null)
        assertEquals(nested.normalize(), withLine?.path)
        assertEquals(6, withLine?.line)

        // Reference is anchored above the panel's directory: the base already sits inside it.
        val inner = base.resolve("packages/app").toString()
        assertEquals(
            nested.normalize(),
            OpenCodeServerProtocol.resolveFileLink("packages/app/src/Main.kt", inner, null)?.path,
        )

        // An exact match always wins over a guess.
        Files.createDirectories(base.resolve("src"))
        val exact = Files.writeString(base.resolve("src/Main.kt"), "x")
        assertEquals(
            exact.normalize(),
            OpenCodeServerProtocol.resolveFileLink("src/Main.kt", base.toString(), null)?.path,
        )
    }

    @Test
    fun resolveFileLinkGuessPrefersTheMostSpecificMatch() {
        val base = tempDir("opencode-guess-rank")
        Files.createDirectories(base.resolve("a/src"))
        Files.createDirectories(base.resolve("b/other"))
        val wanted = Files.writeString(base.resolve("a/src/Main.kt"), "x")
        Files.writeString(base.resolve("b/other/Main.kt"), "x")

        // Both files share the name; only one also matches the `src` segment.
        assertEquals(
            wanted.normalize(),
            OpenCodeServerProtocol.resolveFileLink("src/Main.kt", base.toString(), null)?.path,
        )
    }

    @Test
    fun resolveFileLinkGuessRejectsEqualBestMatches() {
        val base = tempDir("opencode-guess-tie")
        Files.createDirectories(base.resolve("a/src"))
        Files.createDirectories(base.resolve("b/src"))
        Files.writeString(base.resolve("a/src/Main.kt"), "x")
        Files.writeString(base.resolve("b/src/Main.kt"), "x")

        assertNull(OpenCodeServerProtocol.resolveFileLink("src/Main.kt", base.toString(), null))
    }

    @Test
    fun resolveFileLinkGuessRejectsEqualBestMatchesAcrossBases() {
        val first = tempDir("opencode-guess-tie-first")
        val second = tempDir("opencode-guess-tie-second")
        Files.createDirectories(first.resolve("a/src"))
        Files.createDirectories(second.resolve("b/src"))
        Files.writeString(first.resolve("a/src/Main.kt"), "x")
        Files.writeString(second.resolve("b/src/Main.kt"), "x")

        assertNull(
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                "Main.kt",
                listOf(first.toString(), second.toString()),
                caseSensitive = true,
            ),
        )
    }

    @Test
    fun resolveFileLinkGuessRanksSpecificityAcrossBases() {
        val first = tempDir("opencode-guess-rank-first")
        val second = tempDir("opencode-guess-rank-second")
        Files.createDirectories(first.resolve("src"))
        Files.createDirectories(second.resolve("other/pkg/src"))
        Files.writeString(first.resolve("src/Main.kt"), "x")
        val wanted = Files.writeString(second.resolve("other/pkg/src/Main.kt"), "x")

        assertEquals(
            wanted.normalize(),
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "pkg/src/Main.kt",
                    listOf(first.toString(), second.toString()),
                    caseSensitive = true,
                )
                ?.path,
        )
    }

    @Test
    fun resolveFileLinkGuessSkipsBuildAndVcsDirectories() {
        val base = tempDir("opencode-guess-prune")
        Files.createDirectories(base.resolve("node_modules/pkg/src"))
        Files.createDirectories(base.resolve("build/generated"))
        Files.writeString(base.resolve("node_modules/pkg/src/Only.kt"), "x")
        Files.writeString(base.resolve("build/generated/Only.kt"), "x")

        assertNull(OpenCodeServerProtocol.resolveFileLink("Only.kt", base.toString(), null))
    }

    @Test
    fun resolveFileLinkDoesNotGuessForMissingFiles() {
        val base = tempDir("opencode-guess-miss")
        Files.createDirectories(base.resolve("src"))
        Files.writeString(base.resolve("src/Main.kt"), "x")

        assertNull(OpenCodeServerProtocol.resolveFileLink("src/Missing.kt", base.toString(), null))
        assertNull(OpenCodeServerProtocol.resolveFileLink("Missing.kt", base.toString(), null))
    }

    @Test
    fun resolveFileLinkIgnoresRootRelativeHrefWithoutAFileSuffix() {
        val base = tempDir("opencode-root-rel")
        Files.createDirectories(base.resolve("src"))
        Files.writeString(base.resolve("src/Main.kt"), "x")

        assertNull(
            OpenCodeServerProtocol.resolveFileLink("/future-spa-page", base.toString(), null),
        )
        assertEquals(
            base.resolve("src/Main.kt").normalize(),
            OpenCodeServerProtocol.resolveFileLink("/src/Main.kt", base.toString(), null)?.path,
        )
        assertTrue(OpenCodeServerProtocol.lastPathSegmentLooksLikeFile("/src/Main.kt"))
        assertFalse(
            OpenCodeServerProtocol.lastPathSegmentLooksLikeFile("/server/abc/session/ses_123"),
        )
    }

    @Test
    fun isOpenCodeSessionRouteHrefDetectsOpenCodeAppSessionRoutes() {
        val projectRoute =
            "/${OpenCodeServerProtocol.encodeDirectory("/tmp/project")}/session/session-id"
        val serverRoute = "/server/aHR0cDovLzEyNy4wLjAuMTo2MDQ4Mg/session/ses_child"

        assertTrue(OpenCodeServerProtocol.isOpenCodeSessionRouteHref(projectRoute))
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeSessionRouteHref(
                "http://127.0.0.1:60482$projectRoute",
            ),
        )
        assertTrue(OpenCodeServerProtocol.isOpenCodeSessionRouteHref(serverRoute))
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeSessionRouteHref("http://127.0.0.1:60482$serverRoute"),
        )
        assertTrue(OpenCodeServerProtocol.isOpenCodeSessionRouteHref("/new-session"))
        assertTrue(OpenCodeServerProtocol.isOpenCodeSessionRouteHref("/new-session?draftId=abc"))
        assertTrue(OpenCodeServerProtocol.isOpenCodeSessionRouteHref("/settings"))
        assertTrue(OpenCodeServerProtocol.isOpenCodeSessionRouteHref("/chat/123"))
        assertTrue(OpenCodeServerProtocol.isOpenCodeSessionRouteHref("/"))
        assertTrue(OpenCodeServerProtocol.isOpenCodeSessionRouteHref("/server/abc"))
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeSessionRouteHref(
                "/${OpenCodeServerProtocol.encodeDirectory("/tmp/project")}",
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeSessionRouteHref(
                "/${OpenCodeServerProtocol.encodeDirectory("\\\\server\\share\\project")}/session/ses_unc",
            ),
        )
        assertFalse(OpenCodeServerProtocol.isOpenCodeSessionRouteHref("/tmp/session/readme.md"))
        assertFalse(OpenCodeServerProtocol.isOpenCodeSessionRouteHref("license.md"))
        assertFalse(OpenCodeServerProtocol.isOpenCodeSessionRouteHref("/src/Main.kt"))
    }

    @Test
    fun resolveFileLinkIgnoresOpenCodeAppSessionRoutes() {
        val projectDir = tempDir("opencode-file-link-test")
        val route =
            "/${OpenCodeServerProtocol.encodeDirectory(projectDir.toString())}/session/session-id"
        val serverRoute = "/server/aHR0cDovLzEyNy4wLjAuMTo2MDQ4Mg/session/ses_child"

        assertNull(OpenCodeServerProtocol.resolveFileLink(route, projectDir.toString()))
        assertNull(OpenCodeServerProtocol.resolveFileLink(serverRoute, projectDir.toString()))
    }

    @Test
    fun resolveFileLinkUsesOpenCodeFileUrlStartQueryAsLine() {
        val projectDir = tempDir("opencode-file-link-test")
        val file = Files.writeString(projectDir.resolve("Main.kt"), "fun main() {}")

        val target =
            OpenCodeServerProtocol.resolveFileLink(
                "${file.toUri()}?start=10&end=20",
                projectDir.toString(),
            )

        assertNotNull(target)
        assertEquals(file.normalize(), target!!.path)
        assertEquals(9, target.line)
        assertNull(target.column)
    }

    @Test
    fun resolveFileLinkSupportsOpenCodeRelativeFileUrlTabs() {
        val projectDir = tempDir("opencode-file-link-test")
        val file = Files.createDirectories(projectDir.resolve("src")).resolve("Main.kt")
        Files.writeString(file, "fun main() {}")

        val target =
            OpenCodeServerProtocol.resolveFileLink(
                "file://src/Main.kt?start=3&end=4",
                projectDir.toString(),
            )

        assertNotNull(target)
        assertEquals(file.normalize(), target!!.path)
        assertEquals(2, target.line)
        assertNull(target.column)
    }

    @Test
    fun resolveFileLinkSupportsSandboxLinksByProjectFileName() {
        val projectDir = tempDir("opencode-file-link-test")
        val file = Files.writeString(projectDir.resolve("bcoca-reference-11.pdf"), "pdf")

        val target =
            OpenCodeServerProtocol.resolveFileLink(
                "sandbox:/mnt/data/bcoca-reference-11.pdf",
                projectDir.toString(),
            )

        assertNotNull(target)
        assertEquals(file.normalize(), target!!.path)
        assertNull(target.line)
        assertNull(target.column)
    }

    @Test
    fun windowsDriveGuestToHostDoesNotTreatUnixRootsAsDrives() {
        assertEquals(
            "C:/Users/me/project/src/Main.kt",
            OpenCodeServerProtocol.windowsDriveGuestToHost("/c/Users/me/project/src/Main.kt"),
        )
        assertEquals("C:/", OpenCodeServerProtocol.windowsDriveGuestToHost("/c"))
        assertEquals("C:/", OpenCodeServerProtocol.windowsDriveGuestToHost("/c/"))
        assertNull(OpenCodeServerProtocol.windowsDriveGuestToHost("/home/agent/src/Main.kt"))
        assertNull(OpenCodeServerProtocol.windowsDriveGuestToHost("/usr/bin/env"))
        assertNull(OpenCodeServerProtocol.windowsDriveGuestToHost("src/Main.kt"))
    }

    @Test
    fun applyGuestToHostPrefixesPrefersTheLongestGuestPrefix() {
        val prefixes =
            listOf(
                "/home/agent" to "/tmp/persist",
                "/home/agent/docs" to "/Users/me/docs",
            )
        assertEquals(
            "/Users/me/docs/guide.md",
            OpenCodeServerProtocol.applyGuestToHostPrefixes("/home/agent/docs/guide.md", prefixes),
        )
        assertEquals(
            "/tmp/persist/.local/share/opencode/sessions/x.json",
            OpenCodeServerProtocol.applyGuestToHostPrefixes(
                "/home/agent/.local/share/opencode/sessions/x.json",
                prefixes,
            ),
        )
        assertEquals(
            "src/Main.kt",
            OpenCodeServerProtocol.applyGuestToHostPrefixes("src/Main.kt", prefixes),
        )
    }

    @Test
    fun resolveFileLinkMapsSandboxGuestPathsOntoHostMounts() {
        val projectDir = tempDir("opencode-host-project")
        val extraHost = tempDir("opencode-extra-host")
        Files.createDirectories(projectDir.resolve("src"))
        val projectFile = Files.writeString(projectDir.resolve("src/Main.kt"), "x")
        val extraFile = Files.writeString(extraHost.resolve("guide.md"), "y")
        val prefixes =
            listOf(
                "/home/agent/docs" to extraHost.toString(),
                "/home/agent/project" to projectDir.toString(),
            )

        assertEquals(
            extraFile.normalize(),
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "/home/agent/docs/guide.md",
                    listOf(projectDir.toString()),
                    guestToHostPrefixes = prefixes,
                )
                ?.path,
        )
        assertEquals(
            extraFile.normalize(),
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "~/docs/guide.md",
                    listOf(projectDir.toString()),
                    guestToHostPrefixes = prefixes,
                    home = "/home/agent",
                )
                ?.path,
        )
        assertEquals(
            projectFile.normalize(),
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "/home/agent/project/src/Main.kt:42",
                    listOf(projectDir.toString()),
                    guestToHostPrefixes = prefixes,
                )
                ?.path,
        )
        assertEquals(
            41,
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "/home/agent/project/src/Main.kt:42",
                    listOf(projectDir.toString()),
                    guestToHostPrefixes = prefixes,
                )
                ?.line,
        )
        assertEquals(
            extraFile.normalize(),
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    "guide.md",
                    listOf(projectDir.toString()),
                    guestToHostPrefixes = prefixes,
                )
                ?.path,
        )
    }

    @Test
    fun explicitGuestMountWinsEvenWhenTheGuestPathExistsOnTheHost() {
        val project = tempDir("opencode-mount-project")
        val shadow = Files.createDirectory(project.resolve("docs"))
        val mounted = tempDir("opencode-mount-target")
        val expected = Files.writeString(mounted.resolve("guide.md"), "visible in guest")
        Files.writeString(shadow.resolve("guide.md"), "hidden by mount")
        Files.writeString(project.resolve("guide.md"), "unrelated search hit")
        val guest = SbxCli.guestBindPath(project.toString())
        val prefixes =
            SbxCli.guestToHostPathMappings(
                project.toString(),
                listOf(SbxExtraMount(mounted.toString(), "$guest/docs")),
            )
        val bases = listOf(guest)
        fun literal(path: String) =
            OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(
                    path,
                    bases,
                    prefixes,
                    home = guest,
                    allowDirectory = true,
                )
                ?.path
        fun href(path: String) =
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                path,
                bases,
                guestToHostPrefixes = prefixes,
                home = guest,
                includeMountRoots = false,
            )
        val paths =
            listOf(
                "$guest/docs/guide.md",
                "~/docs/guide.md",
                "/docs/guide.md",
                "docs/guide.md",
                "./docs/guide.md",
                "src/../docs/guide.md",
            )
        for (path in paths) {
            assertEquals(path, expected, literal(path))
            assertEquals(path, expected, href(path)?.path)
            assertEquals(path, expected, href("$path:42")?.path)
            assertEquals(path, 41, href("$path:42")?.line)
        }
        assertEquals(mounted, literal("$guest/docs/"))
        assertEquals(mounted, literal("docs/"))
        assertNull(literal("docs/guide.md/"))
        assertNull(href("docs/guide.md/"))
        assertNull(href("docs/guide.md/#L7"))
        assertNull(href("docs/guide.md%2F"))
        assertEquals(expected, href("sandbox:$guest/docs/guide.md")?.path)
        assertEquals(expected, href("docs%2Fguide.md#L7")?.path)
        assertEquals(6, href("docs%2Fguide.md#L7")?.line)
        Files.delete(expected)
        for (path in paths) {
            assertNull(path, literal(path))
            assertNull(path, href(path))
            assertNull(path, href("$path:42"))
        }
        assertNull(href("sandbox:$guest/docs/guide.md"))
        assertNull(href("docs%2Fguide.md#L7"))
    }

    @Test
    fun leavingANestedGuestMountResolvesAgainstTheGuestParent() {
        val project = tempDir("opencode-mount-parent")
        val extra = tempDir("opencode-extra-parent")
        val mounted = Files.createDirectory(extra.resolve("docs"))
        val expected = Files.writeString(project.resolve("Main.kt"), "guest parent")
        Files.writeString(extra.resolve("Main.kt"), "host parent")
        val guest = SbxCli.guestBindPath(project.toString())
        val prefixes =
            SbxCli.guestToHostPathMappings(
                project.toString(),
                listOf(SbxExtraMount(mounted.toString(), "$guest/docs")),
            )
        val bases = listOf("$guest/docs")
        for (path in listOf("../Main.kt", "$guest/docs/../Main.kt")) {
            assertEquals(
                path,
                expected,
                OpenCodeServerProtocol.resolveLiteralFileLinkWithBases(path, bases, prefixes)?.path,
            )
        }
        Files.delete(expected)
        for (path in listOf("../Main.kt", "$guest/docs/../Main.kt")) {
            assertNull(
                path,
                OpenCodeServerProtocol.resolveFileLinkWithBases(
                    path,
                    bases,
                    guestToHostPrefixes = prefixes,
                    includeMountRoots = false,
                ),
            )
        }
    }

    @Test
    fun incompleteReferencesIgnoreFilesHiddenByNestedGuestMounts() {
        val project = tempDir("opencode-mount-parent")
        val shadow = Files.createDirectory(project.resolve("src"))
        val mounted = tempDir("opencode-mount-overlay")
        Files.writeString(shadow.resolve("Hidden.kt"), "hidden")
        val visible =
            Files.writeString(
                Files.createDirectory(project.resolve("test")).resolve("Visible.kt"),
                "visible",
            )
        val prefixes =
            listOf("/workspace" to project.toString(), "/workspace/src" to mounted.toString())
        fun resolve(path: String) =
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    path,
                    listOf("/workspace"),
                    guestToHostPrefixes = prefixes,
                    includeMountRoots = false,
                )
                ?.path
        assertEquals(visible, resolve("Visible.kt"))
        assertNull(resolve("Hidden.kt"))
        assertNull(resolve("module/src/Hidden.kt"))
        assertNull(resolve("/src/Hidden.kt"))
        assertNull(resolve("src/Hidden.kt"))
        val visibleInMount = Files.writeString(mounted.resolve("Visible.kt"), "mounted")
        assertEquals(visibleInMount, resolve("/src/Visible.kt"))
        assertEquals(visibleInMount, resolve("src/Visible.kt"))
        if (runCatching { Files.createSymbolicLink(project.resolve("linked"), shadow) }.isSuccess) {
            assertNull(resolve("Hidden.kt"))
            assertNull(resolve("linked/Hidden.kt"))
            assertNull(resolve("/workspace/linked/Hidden.kt"))
        }
    }

    @Test
    fun windowsGuestMountMatchesDriveSpellingsWithoutFoldingUnixPaths() {
        val mounts =
            listOf("/c/Users/Me" to "C:/Users/Me", "/usr/data" to "/host", "/a/xyz" to "/other")
        assertEquals(
            "C:/Users/Me/MyFile.md",
            OpenCodeServerProtocol.applyGuestToHostPrefixes("/C/users/me/MyFile.md", mounts),
        )
        assertEquals(
            "/usr/Data/MyFile.md",
            OpenCodeServerProtocol.applyGuestToHostPrefixes("/usr/Data/MyFile.md", mounts),
        )
        assertEquals("/a/XYZ", OpenCodeServerProtocol.applyGuestToHostPrefixes("/a/XYZ", mounts))
        assertEquals(
            "C:/Users/Me/MyFile.md",
            OpenCodeHostPaths.explicitMountPath("C:\\USERS\\me\\MyFile.md", null, mounts, null),
        )
    }

    @Test
    fun verifiedSessionLinksResolveOnlyWithinTheSelectedMount() {
        val first = tempDir("opencode-first-mount")
        val second = tempDir("opencode-second-mount")
        val prefixes = listOf("/guest/a" to first.toString(), "/guest/b" to second.toString())
        val selected = Files.createDirectory(second.resolve("selected"))
        Files.writeString(first.resolve("doc.md"), "wrong")
        Files.writeString(second.resolve("doc.md"), "wrong")
        val expected = Files.writeString(selected.resolve("doc.md"), "right")
        fun resolve(href: String) =
            OpenCodeServerProtocol.resolveFileLinkWithBases(
                    href,
                    listOf("/guest/b/selected"),
                    guestToHostPrefixes = prefixes,
                    includeMountRoots = false,
                )
                ?.path
        assertEquals(expected, resolve("doc.md"))
        Files.delete(expected)
        assertNull(resolve("doc.md"))
        assertEquals(first.resolve("doc.md"), resolve("/guest/a/doc.md"))
    }

    @Test
    fun fileLinkPathAliasesIncludeWindowsDriveGuestAndTilde() {
        val aliases =
            OpenCodeServerProtocol.fileLinkPathAliases(
                "~/docs/guide.md",
                guestToHostPrefixes = listOf("/home/agent/docs" to "/Users/me/docs"),
                home = "/home/agent",
            )
        assertTrue(aliases.contains("~/docs/guide.md"))
        assertTrue(aliases.contains("/home/agent/docs/guide.md"))
        assertTrue(aliases.contains("/Users/me/docs/guide.md"))
        assertEquals(
            listOf("/c/Users/me/src/Main.kt", "C:/Users/me/src/Main.kt"),
            OpenCodeServerProtocol.fileLinkPathAliases("/c/Users/me/src/Main.kt"),
        )
    }

    @Test
    fun buildBasicAuthHeaderUsesOpenCodeUsername() {
        assertEquals(
            "Basic b3BlbmNvZGU6c2VjcmV0LXBhc3N3b3Jk",
            OpenCodeServerProtocol.buildBasicAuthHeader("secret-password"),
        )
    }

    @Test
    fun buildAuthTokenUsesOpenCodeUsername() {
        assertEquals(
            "b3BlbmNvZGU6c2VjcmV0LXBhc3N3b3Jk",
            OpenCodeServerProtocol.buildAuthToken("secret-password"),
        )
    }

    @Test
    fun shouldSendBasicAuthHeaderOnlyForOpenCodeServerRequests() {
        val serverUrl = "http://127.0.0.1:60482"

        assertTrue(
            OpenCodeServerProtocol.shouldSendBasicAuthHeader(serverUrl, "http://127.0.0.1:60482/"),
        )
        assertTrue(
            OpenCodeServerProtocol.shouldSendBasicAuthHeader(
                serverUrl,
                "http://127.0.0.1:60482/assets/index.js",
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.shouldSendBasicAuthHeader(
                "http://127.0.0.1",
                "http://127.0.0.1/global/config",
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.shouldSendBasicAuthHeader(serverUrl, "http://127.0.0.1:60483/"),
        )
        assertFalse(
            OpenCodeServerProtocol.shouldSendBasicAuthHeader(serverUrl, "http://localhost:60482/"),
        )
        assertFalse(
            OpenCodeServerProtocol.shouldSendBasicAuthHeader(serverUrl, "https://127.0.0.1:60482/"),
        )
        assertFalse(
            OpenCodeServerProtocol.shouldSendBasicAuthHeader(null, "http://127.0.0.1:60482/"),
        )
        assertFalse(OpenCodeServerProtocol.shouldSendBasicAuthHeader(serverUrl, null))
    }

    @Test
    fun isOpenCodeServerPageOnlyMatchesCurrentServer() {
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeServerPage(
                "http://127.0.0.1:60482",
                "http://127.0.0.1:60482/",
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeServerPage(
                "http://127.0.0.1:60482",
                "http://127.0.0.1:60482/foo/session",
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeServerPage(
                "http://127.0.0.1:60482",
                "http://127.0.0.1:60483/foo/session",
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeServerPage(null, "http://127.0.0.1:60482/foo/session"),
        )
        assertFalse(OpenCodeServerProtocol.isOpenCodeServerPage("http://127.0.0.1:60482", null))
    }

    @Test
    fun isOpenCodeRouteAlreadyOpenMatchesCurrentRoute() {
        val server = "http://127.0.0.1:60482"
        val session = OpenCodeServerProtocol.buildServerSessionUrl(server, "ses_123")
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                "http://127.0.0.1:60482",
                "http://127.0.0.1:60482/L3RtcC9wcm9qZWN0/session/ses_123",
                "/L3RtcC9wcm9qZWN0/session/ses_123",
            ),
        )
        // Same session under the 1.18 server route vs a legacy directory route is already open.
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                "http://127.0.0.1:60482",
                session,
                "/L3RtcC9wcm9qZWN0/session/ses_123",
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                "http://127.0.0.1:60482",
                session,
                OpenCodeServerProtocol.buildSessionRoute(server, "/tmp/project", "ses_123"),
            ),
        )
    }

    @Test
    fun isOpenCodeRouteAlreadyOpenRejectsDifferentRouteOrServer() {
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                "http://127.0.0.1:60482",
                "http://127.0.0.1:60482/L3RtcC9wcm9qZWN0/session/ses_123",
                "/L3RtcC9wcm9qZWN0/session/ses_456",
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                "http://127.0.0.1:60482",
                "http://127.0.0.1:60483/L3RtcC9wcm9qZWN0/session/ses_123",
                "/L3RtcC9wcm9qZWN0/session/ses_123",
            ),
        )
    }

    @Test
    fun isOpenCodeRouteAlreadyOpenIncludesQueryButIgnoresTrailingPathSlash() {
        val server = "http://127.0.0.1:60482"
        val path = OpenCodeServerProtocol.buildSessionRoute(server, "/tmp", "ses_123")
        assertTrue(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                "$server$path/?tab=ask",
                "$path?tab=ask",
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                "$server$path?tab=ask",
                "$path?tab=review",
            ),
        )
        // A trailing slash inside a query value is significant, not path noise.
        assertFalse(
            OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                server,
                "$server$path?tab=ask/",
                "$path?tab=ask",
            ),
        )
    }

    @Test
    fun encodeDirectoryMatchesOpenCodeUrlSafeBase64Format() {
        assertEquals("L3RtcC9wcm9qZWN0", OpenCodeServerProtocol.encodeDirectory("/tmp/project"))
        assertFalse(OpenCodeServerProtocol.encodeDirectory("/tmp/project").contains("="))
    }

    @Test
    fun shouldHandleBasicAuthChallengeOnlyForOpenCodeServer() {
        val serverUrl = "http://127.0.0.1:60482"

        assertTrue(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(
                serverUrl,
                false,
                "127.0.0.1",
                60482,
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(
                serverUrl,
                false,
                "localhost",
                60482,
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(serverUrl, false, "::1", 60482),
        )
        assertTrue(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(serverUrl, false, "[::1]", 60482),
        )
        assertTrue(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(
                "http://localhost:60482",
                false,
                "127.0.0.1",
                60482,
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(
                "http://127.0.0.1",
                false,
                "127.0.0.1",
                80,
            ),
        )
        assertTrue(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(
                "https://127.0.0.1",
                false,
                "127.0.0.1",
                443,
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(
                serverUrl,
                true,
                "127.0.0.1",
                60482,
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(
                serverUrl,
                false,
                "127.0.0.1",
                60483,
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(
                serverUrl,
                false,
                "example.com",
                60482,
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(
                "http://example.com:60482",
                false,
                "localhost",
                60482,
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.shouldHandleBasicAuthChallenge(null, false, "127.0.0.1", 60482),
        )
    }

    @Test
    fun unansweredLoopbackChallengeIsCancelledSoChromiumShowsNoLoginDialog() {
        val live = "http://127.0.0.1:4096"
        assertEquals(
            OpenCodeServerProtocol.BasicAuthChallengeReply.CONTINUE,
            OpenCodeServerProtocol.replyToBasicAuthChallenge(
                false,
                "127.0.0.1",
                4096,
                live,
                "secret",
                true,
            ),
        )
        assertEquals(
            OpenCodeServerProtocol.BasicAuthChallengeReply.CONTINUE,
            OpenCodeServerProtocol.replyToBasicAuthChallenge(
                false,
                "localhost",
                4096,
                live,
                "secret",
                true,
            ),
        )
        assertEquals(
            OpenCodeServerProtocol.BasicAuthChallengeReply.CANCEL,
            OpenCodeServerProtocol.replyToBasicAuthChallenge(
                false,
                "127.0.0.1",
                49262,
                live,
                "secret",
                true,
            ),
        )
        assertEquals(
            OpenCodeServerProtocol.BasicAuthChallengeReply.CANCEL,
            OpenCodeServerProtocol.replyToBasicAuthChallenge(
                false,
                "127.0.0.1",
                49262,
                null,
                null,
                false,
            ),
        )
        assertEquals(
            OpenCodeServerProtocol.BasicAuthChallengeReply.IGNORE,
            OpenCodeServerProtocol.replyToBasicAuthChallenge(
                true,
                "127.0.0.1",
                4096,
                live,
                "secret",
                true,
            ),
        )
    }

    @Test
    fun checkServerRespondingReturnsTrueForOpenCodeHealthResponse() {
        withSingleRequestHttpServer(body = "{\"healthy\":true}") { url ->
            assertTrue(
                OpenCodeServerProtocol.checkServerResponding(
                    url,
                    basicAuthHeader = "Basic test-token",
                    connectTimeoutMillis = 1000,
                    readTimeoutMillis = 1000,
                ),
            )
        }
    }

    @Test
    fun checkServerRespondingRejectsNonOpenCodeHealthResponse() {
        withSingleRequestHttpServer(body = "ok") { url ->
            assertFalse(
                OpenCodeServerProtocol.checkServerResponding(
                    url,
                    basicAuthHeader = "Basic test-token",
                    connectTimeoutMillis = 1000,
                    readTimeoutMillis = 1000,
                ),
            )
        }
    }

    @Test
    fun checkServerRespondingRequiresRootBooleanHealthField() {
        for (body in
            listOf(
                """{"meta":{"healthy":true}}""",
                """{"healthy":"true"}""",
                """[{"healthy":true}]""",
            )) {
            withSingleRequestHttpServer(body = body) { url ->
                assertFalse(OpenCodeServerProtocol.checkServerResponding(url))
            }
        }
    }

    @Test
    fun classifyWireProtocolUsesJsonOnlyBodies() {
        val v1 = OpenCodeProtocolResult.Success("""{"healthy":true,"version":"1.18.31"}""")
        val cli =
            OpenCodeProtocolResult.Success(
                """{"version":"2.0.5","pid":47000,"urls":["http://127.0.0.1:18732"]}""",
            )
        val embeddedV2 = OpenCodeProtocolResult.Success("""{"pid":12}""")
        val html = OpenCodeProtocolResult.Success("<!doctype html><html lang=\"en\"></html>")
        val notFound = OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 404)
        val timeout = OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.TIMEOUT)

        assertEquals(
            OpenCodeWireProtocol.V1_18,
            OpenCodeServerProtocol.classifyWireProtocolForTest(v1, null, null),
        )
        assertEquals(
            OpenCodeWireProtocol.V1_18,
            OpenCodeServerProtocol.classifyWireProtocolForTest(notFound, null, v1),
        )
        assertEquals(
            OpenCodeWireProtocol.V2_CLI,
            OpenCodeServerProtocol.classifyWireProtocolForTest(html, cli, notFound),
        )
        assertEquals(
            OpenCodeWireProtocol.V1_18_EMBEDDED_V2,
            OpenCodeServerProtocol.classifyWireProtocolForTest(notFound, notFound, embeddedV2),
        )
        assertEquals(
            OpenCodeWireProtocol.UNKNOWN,
            OpenCodeServerProtocol.classifyWireProtocolForTest(html, notFound, notFound),
        )
        assertEquals(
            OpenCodeWireProtocol.UNKNOWN,
            OpenCodeServerProtocol.classifyWireProtocolForTest(timeout, timeout, timeout),
        )
        assertEquals(
            OpenCodeWireProtocol.UNKNOWN,
            OpenCodeServerProtocol.classifyWireProtocolForTest(timeout, null, null),
        )
        assertEquals(
            OpenCodeWireProtocol.UNKNOWN,
            OpenCodeServerProtocol.classifyWireProtocolForTest(
                html,
                OpenCodeProtocolResult.Success("""{"pid":1}"""),
                notFound,
            ),
        )
    }

    @Test
    fun classifyWireProtocolPrefersEarlyCliVersionEvidence() {
        val html = OpenCodeProtocolResult.Success("<!doctype html><html lang=\"en\"></html>")
        val notFound = OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 404)
        val earlyCli =
            OpenCodeProtocolResult.Success("""{"healthy":true,"version":"2.0.3","pid":31649}""")
        val v1WithPid =
            OpenCodeProtocolResult.Success("""{"healthy":true,"version":"1.18.31","pid":42}""")

        assertEquals(
            OpenCodeWireProtocol.V2_CLI,
            OpenCodeServerProtocol.classifyWireProtocolForTest(html, notFound, earlyCli),
        )
        assertEquals(
            OpenCodeWireProtocol.V2_CLI,
            OpenCodeServerProtocol.classifyWireProtocolForTest(earlyCli, notFound, notFound),
        )
        assertEquals(
            OpenCodeWireProtocol.V1_18,
            OpenCodeServerProtocol.classifyWireProtocolForTest(notFound, notFound, v1WithPid),
        )
    }

    @Test
    fun fetchServerVersionRequiresRootStringField() {
        withSingleRequestHttpServer(
            body = """{"healthy":true,"version":"1.18.2"}""",
            expectedRequestLine = "GET ${OpenCodeServerProtocol.GLOBAL_HEALTH_PATH} HTTP/1.1",
        ) { url ->
            assertEquals("1.18.2", OpenCodeServerProtocol.fetchServerVersion(url, null))
        }
        withSingleRequestHttpServer(
            body = """{"metadata":{"version":"9.9.9"}}""",
            expectedRequestLine = "GET ${OpenCodeServerProtocol.GLOBAL_HEALTH_PATH} HTTP/1.1",
        ) { url ->
            assertNull(OpenCodeServerProtocol.fetchServerVersion(url, null))
        }
    }

    @Test
    fun fetchServerLocationReadsTheAuthenticatedWorkingDirectoryAndItsProject() {
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader("location-test")
        val body = """{"directory":"/project/app","project":{"id":"test","canonical":"/project"}}"""
        withSingleRequestHttpServer(
            body = body,
            expectedRequestLine = "GET /api/location HTTP/1.1",
            expectedAuthorization = auth,
        ) { url ->
            assertEquals(
                OpenCodeServerProtocol.ServerLocation("/project/app", "test", "/project"),
                OpenCodeServerProtocol.fetchLocation(url, auth),
            )
        }
        listOf("<!doctype html>", """{"directory":"relative"}""", """{"directory":5}""").forEach {
            invalid ->
            withSingleRequestHttpServer(
                body = invalid,
                expectedRequestLine = "GET /api/location HTTP/1.1",
                expectedAuthorization = auth,
            ) { url ->
                assertNull(OpenCodeServerProtocol.fetchLocation(url, auth))
            }
        }
    }

    @Test
    fun ownedProbesRetainTheExactLocationAndItsProjectForPersonalCommands() {
        withCliDualStackHttpServer(
            locationBody =
                """{"directory":"/repo/app","project":{"id":"fixture","canonical":"/repo"}}""",
        ) { url ->
            val original =
                OpenCodeServerConnection(
                    url,
                    "fixture",
                    null,
                    OpenCodeWireProtocol.UNKNOWN,
                    1,
                    0,
                    sandboxSharedConfig = "/config",
                    sandboxShadowedRoots = listOf(java.nio.file.Path.of("/repo/hidden")),
                    sandboxMounts = listOf("/repo" to "/repo", "/repo/hidden" to "/external"),
                )
            val result = OpenCodeServerProtocol.probeServerConnection(original)
            assertEquals(OpenCodeWireProtocol.V2_CLI, result.wireProtocol)
            assertEquals(
                OpenCodeServerProtocol.ServerLocation("/repo/app", "fixture", "/repo"),
                result.location,
            )
            assertEquals(original.sandboxSharedConfig, result.sandboxSharedConfig)
            assertEquals(original.sandboxShadowedRoots, result.sandboxShadowedRoots)
            assertEquals(original.sandboxMounts, result.sandboxMounts)
        }
    }

    @Test
    fun ownedServerWaitsForColdLocationRegistrationAfterHealthSucceeds() {
        withCliDualStackHttpServer(
            locationBody = """{"directory":"/repo/app","project":{"id":"fixture"}}""",
            locationDelayMillis = 2_300,
        ) { url ->
            val initial =
                OpenCodeServerConnection(url, "fixture", null, OpenCodeWireProtocol.UNKNOWN, 1, 0)
            val result = OpenCodeServerProtocol.probeServerConnection(initial)
            assertEquals(OpenCodeWireProtocol.V2_CLI, result.wireProtocol)
            assertEquals("/repo/app", result.locationDirectory)
            assertEquals("fixture", result.projectID)
        }
    }

    @Test
    fun checkServerRespondingAcceptsCliStatusWhenHealthIsMissing() {
        withCliDualStackHttpServer { url ->
            assertTrue(
                OpenCodeServerProtocol.checkServerResponding(
                    url,
                    connectTimeoutMillis = 1000,
                    readTimeoutMillis = 1000,
                ),
            )
        }
    }

    @Test
    fun checkServerRespondingAcceptsCliInfoWhenHealthAndStatusAreMissing() {
        withCliDualStackHttpServer(
            identityPath = OpenCodeServerProtocol.INFO_PATH,
            identityBody = wireFixture("v2_cli/api-info.json"),
        ) { url ->
            assertTrue(
                OpenCodeServerProtocol.checkServerResponding(
                    url,
                    connectTimeoutMillis = 1000,
                    readTimeoutMillis = 1000,
                ),
            )
        }
    }

    @Test
    fun fetchServerVersionReadsCliStatusWhenGlobalHealthIsHtml() {
        withCliDualStackHttpServer { url ->
            assertEquals("2.0.5", OpenCodeServerProtocol.fetchServerVersion(url, null))
        }
    }

    @Test
    fun fetchServerVersionFallsBackToEarlyCliHealth() {
        withCliDualStackHttpServer(
            identityPath = OpenCodeServerProtocol.INFO_PATH,
            identityStatus = 404,
            apiHealthBody = """{"healthy":true,"version":"2.0.3","pid":31649}""",
        ) { url ->
            assertEquals("2.0.3", OpenCodeServerProtocol.fetchServerVersion(url, null))
            assertEquals(
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeServerProtocol.detectWireProtocol(url, null),
            )
        }
    }

    @Test
    fun fetchServerVersionReadsCliInfoWhenStatusIsMissing() {
        withCliDualStackHttpServer(
            identityPath = OpenCodeServerProtocol.INFO_PATH,
            identityBody = wireFixture("v2_cli/api-info.json"),
        ) { url ->
            assertEquals("2.0.8", OpenCodeServerProtocol.fetchServerVersion(url, null))
        }
    }

    @Test
    fun detectWireProtocolClassifiesCliTwoFromLiveStatusJson() {
        withCliDualStackHttpServer { url ->
            assertEquals(
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeServerProtocol.detectWireProtocol(url, null),
            )
        }
    }

    @Test
    fun detectWireProtocolClassifiesCliTwoFromLiveInfoJson() {
        withCliDualStackHttpServer(
            identityPath = OpenCodeServerProtocol.INFO_PATH,
            identityBody = wireFixture("v2_cli/api-info.json"),
        ) { url ->
            assertEquals(
                OpenCodeWireProtocol.V2_CLI,
                OpenCodeServerProtocol.detectWireProtocol(url, null),
            )
        }
    }

    @Test
    fun detectWireProtocolStaysUnknownWhenGlobalHealthIsHtmlAndStatusTimesOut() {
        val html = "<!doctype html><html><title>OpenCode</title></html>"
        withSingleRequestHttpServer(
            body = html,
            expectedRequestLine = "GET ${OpenCodeServerProtocol.GLOBAL_HEALTH_PATH} HTTP/1.1",
        ) { url ->
            assertEquals(
                OpenCodeWireProtocol.UNKNOWN,
                OpenCodeServerProtocol.detectWireProtocol(url, null, 200, 200),
            )
        }
    }

    @Test
    fun classifyWireProtocolMatchesCapturedFixtures() {
        val v1 = OpenCodeProtocolResult.Success(wireFixture("v1_18/global-health.json"))
        val cli = OpenCodeProtocolResult.Success(wireFixture("v2_cli/api-status.json"))
        val html = OpenCodeProtocolResult.Success("<!doctype html><html lang=\"en\"></html>")
        val notFound = OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.HTTP, 404)
        assertEquals(
            OpenCodeWireProtocol.V1_18,
            OpenCodeServerProtocol.classifyWireProtocolForTest(v1, null, null),
        )
        assertEquals(
            OpenCodeWireProtocol.V2_CLI,
            OpenCodeServerProtocol.classifyWireProtocolForTest(html, cli, notFound),
        )
        val info = OpenCodeProtocolResult.Success(wireFixture("v2_cli/api-info.json"))
        assertEquals(
            OpenCodeWireProtocol.V2_CLI,
            OpenCodeServerProtocol.classifyWireProtocolForTest(html, info, notFound),
        )
    }

    @Test
    fun checkServerRespondingReturnsFalseForInvalidUrl() {
        assertFalse(
            OpenCodeServerProtocol.checkServerResponding(
                "not-a-url",
                connectTimeoutMillis = 100,
                readTimeoutMillis = 100,
            ),
        )
    }

    @Test
    fun readBoundedAcceptsBodiesWithinLimitAndRejectsOversized() {
        assertEquals("hello", OpenCodeServerProtocol.readBoundedForTest("hello", 10))
        assertEquals("exact", OpenCodeServerProtocol.readBoundedForTest("exact", 5))
        assertNull(OpenCodeServerProtocol.readBoundedForTest("too-long", 4))
    }

    @Test
    fun disposeServerPostsAuthenticatedGlobalDisposeRequest() {
        withSingleRequestHttpServer(
            expectedRequestLine = "POST ${OpenCodeServerProtocol.DISPOSE_PATH} HTTP/1.1",
            expectedAuthorization = "Basic test-token",
            body = "true",
        ) { url ->
            assertTrue(
                OpenCodeServerProtocol.disposeServer(
                    url,
                    basicAuthHeader = "Basic test-token",
                    connectTimeoutMillis = 1000,
                    readTimeoutMillis = 1000,
                ),
            )
        }
    }

    @Test
    fun disposeServerSkipsCliTwoWithoutHttp() {
        assertTrue(
            OpenCodeServerProtocol.disposeServer(
                "http://127.0.0.1:1",
                basicAuthHeader = "Basic test-token",
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
            ),
        )
    }

    @Test
    fun disposeServerReturnsFalseForInvalidUrl() {
        assertFalse(
            OpenCodeServerProtocol.disposeServer(
                "not-a-url",
                basicAuthHeader = "Basic test-token",
                connectTimeoutMillis = 100,
                readTimeoutMillis = 100,
            ),
        )
    }

    @Test
    fun startFailureBackoffUsesExponentialDelayWithCap() {
        assertEquals(5_000L, OpenCodeServerProtocol.startFailureBackoffMillis(1))
        assertEquals(10_000L, OpenCodeServerProtocol.startFailureBackoffMillis(2))
        assertEquals(20_000L, OpenCodeServerProtocol.startFailureBackoffMillis(3))
        assertEquals(60_000L, OpenCodeServerProtocol.startFailureBackoffMillis(10))
    }

    private fun wireFixture(name: String): String {
        return javaClass.getResource("/de/moritzf/opencodewebpanel/server/wire/$name")!!.readText()
    }

    private fun withCliDualStackHttpServer(
        identityPath: String = OpenCodeServerProtocol.STATUS_PATH,
        identityBody: String =
            """{"version":"2.0.5","pid":47000,"urls":["http://127.0.0.1:18732"]}""",
        identityStatus: Int = 200,
        apiHealthBody: String? = null,
        locationBody: String? = null,
        locationDelayMillis: Long = 0,
        block: (String) -> Unit,
    ) {
        val html = "<!doctype html><html lang=\"en\"><title>OpenCode</title></html>"
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        if (locationBody != null)
            server.createContext("/api/location") { exchange ->
                if (locationDelayMillis > 0) Thread.sleep(locationDelayMillis)
                val bytes = locationBody.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        server.createContext("/global/health") { exchange ->
            val bytes = html.toByteArray()
            exchange.responseHeaders.add("Content-Type", "text/html")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/api/health") { exchange ->
            if (apiHealthBody == null) {
                exchange.sendResponseHeaders(404, -1)
                exchange.responseBody.close()
            } else {
                val bytes = apiHealthBody.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.createContext(identityPath) { exchange ->
            if (identityStatus != 200) {
                exchange.sendResponseHeaders(identityStatus, -1)
                exchange.responseBody.close()
            } else {
                val bytes = identityBody.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}")
        } finally {
            server.stop(0)
        }
    }

    private fun withSingleRequestHttpServer(
        body: String,
        expectedRequestLine: String = "GET ${OpenCodeServerProtocol.HEALTH_PATH} HTTP/1.1",
        expectedAuthorization: String? = null,
        block: (String) -> Unit,
    ) {
        val serverSocket = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val executor = Executors.newSingleThreadExecutor()
        val responseFuture = executor.submit {
            try {
                serverSocket.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    val requestLine = reader.readLine()
                    if (requestLine != expectedRequestLine) {
                        throw AssertionError("Unexpected request line: $requestLine")
                    }
                    var authorization: String? = null
                    while (true) {
                        val header = reader.readLine() ?: break
                        if (header.isEmpty()) break
                        if (header.startsWith("Authorization:", ignoreCase = true)) {
                            authorization = header.substringAfter(':').trim()
                        }
                    }
                    if (expectedAuthorization != null && authorization != expectedAuthorization) {
                        throw AssertionError("Unexpected Authorization header: $authorization")
                    }
                    socket
                        .getOutputStream()
                        .write(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
                                .toByteArray(Charsets.UTF_8),
                        )
                    socket.getOutputStream().flush()
                }
            } catch (_: SocketException) {
                // Closing the server socket during cleanup is expected if the assertion fails
                // early.
            }
        }

        try {
            block("http://127.0.0.1:${serverSocket.localPort}")
            responseFuture.get(5, TimeUnit.SECONDS)
        } finally {
            serverSocket.close()
            executor.shutdownNow()
        }
    }

    // ─── Interrupted-session detection ──────────────────────────────────────────

    private fun interrupted(json: String, startedAt: Long = Long.MAX_VALUE) =
        recoveryMessageFixture(json)?.interruptedByRestart(startedAt) == true

    @Test
    fun userStoppedMessageWithErrorFieldIsNotInterrupted() {
        val json =
            """{"type":"assistant","error":{"type":"unknown","message":"Provider turn interrupted"},"time":{"created":12345}}"""
        assertFalse(interrupted(json))
    }

    @Test
    fun interruptedMessageWithoutCompletedTimeIsDetected() {
        val json = """{"type":"assistant","time":{"created":12345}}"""
        assertTrue(interrupted(json))
    }

    @Test
    fun interruptedMessageWithPendingToolIsDetected() {
        val json =
            """{"type":"assistant","time":{"created":12345,"completed":12346},"content":[{"type":"tool","state":{"status":"pending","input":"{}"}}]}"""
        assertTrue(interrupted(json))
    }

    @Test
    fun interruptedMessageWithRunningToolIsDetected() {
        val json =
            """{"type":"assistant","time":{"created":12345,"completed":12346},"content":[{"type":"tool","state":{"status":"running","input":{},"structured":{},"content":[]}}]}"""
        assertTrue(interrupted(json))
    }

    @Test
    fun completedAssistantMessageIsNotInterrupted() {
        val json =
            """{"type":"assistant","time":{"created":12345,"completed":12346},"content":[{"type":"tool","state":{"status":"completed","input":{},"content":[],"structured":{}}}]}"""
        assertFalse(interrupted(json))
    }

    @Test
    fun unansweredUserMessageIsInterrupted() {
        // A killed 2.5/2.6 server can leave just the user prompt in the projected history.
        val json =
            """{"id":"msg_user","time":{"created":12345},"text":"Explain this","type":"user"}"""
        assertTrue(interrupted(json))
    }

    @Test
    fun nonUserNonAssistantMessageIsNotInterrupted() {
        val json = """{"type":"compaction","time":{"created":12345}}"""
        assertFalse(interrupted(json))
    }

    @Test
    fun emptyMessageIsNotInterrupted() {
        assertFalse(interrupted(""))
    }

    @Test
    fun completedMessageMentioningRunningStatusInTextIsNotInterrupted() {
        val json =
            """{"type":"assistant","time":{"created":1,"completed":2},"content":[{"type":"text","id":"text-0","text":"the part was {\"status\":\"running\"} earlier"}]}"""
        assertFalse(interrupted(json))
    }

    @Test
    fun persistedPartialReplyIsInterrupted() {
        val json =
            """{"id":"msg_partial","time":{"created":12345},"type":"assistant","agent":"build","model":{"id":"fixture","providerID":"test"},"content":[{"type":"text","id":"text-0","text":""}]}"""
        assertTrue(interrupted(json))
    }

    @Test
    fun stoppedAndMalformedTurnsNeverAuthorizeRestartPrompts() {
        val pending = """"content":[{"type":"tool","state":{"status":"running"}}]"""
        for (json in
            listOf(
                """{"id":"msg_stop","type":"idle","time":{"created":1},"outcome":"interrupted"}""",
                """{"type":"assistant","time":{"created":1},"error":{"name":"MessageAbortedError"}}""",
                """{"type":"assistant","time":{"created":1},"finish":"stop"}""",
                """{"type":"assistant","time":{"created":1},"outcome":"interrupted"}""",
                """{"type":"assistant","time":{"created":1},"retry":{"attempt":2}}""",
                """{"type":"assistant","time":{"created":1},"finish":"tool-calls","error":{"name":"MessageAbortedError"},$pending}""",
                """{"type":"assistant","time":{"created":2,"completed":1},$pending}""",
                """{"type":"assistant","time":{"created":2,"completed":null},$pending}""",
                """{"type":"assistant","time":{"created":2,"completed":101},$pending}""",
                """{"type":"user","time":{"created":1,"completed":2}}""",
                """{"type":"user","time":{"created":18446744073709551617}}""",
                """{"type":"user","time":{"created":1.5}}""",
                """{type:"user",time:{created:1}}""",
            )) assertFalse(json, interrupted(json, 100L))
    }

    @Test
    fun nestedErrorObjectDoesNotMaskAnInterruptedMessage() {
        val json =
            """{"type":"assistant","time":{"created":1},"content":[{"type":"tool","state":{"status":"running","input":{}},"metadata":{"error":{"type":"x"}}}]}"""
        assertTrue(interrupted(json))
    }

    @Test
    fun userMessageCreatedOnLiveServerIsNotInterrupted() {
        // A prompt sent after the current server launched is an in-flight turn, not a
        // restart casualty; continuing it would steer a spurious prompt into a live turn.
        val json = """{"type":"user","time":{"created":2000},"text":"hi"}"""
        assertFalse(interrupted(json, 1000L))
    }

    @Test
    fun userMessageCreatedBeforeServerStartIsInterruptedWhenBounded() {
        val json = """{"type":"user","time":{"created":500},"text":"hi"}"""
        assertTrue(interrupted(json, 1000L))
    }

    @Test
    fun streamingAssistantMessageCreatedOnLiveServerIsNotInterrupted() {
        val json = """{"type":"assistant","time":{"created":2000}}"""
        assertFalse(interrupted(json, 1000L))
    }

    @Test
    fun messageWithoutCreationTimeIsNotInterruptedWhenBounded() {
        // Without a timestamp the pre-restart origin cannot be proven; stay conservative.
        val json = """{"type":"user","text":"hi"}"""
        assertFalse(interrupted(json, 1000L))
    }

    // ─── Suspend/resume detection ────────────────────────────────────────────────

    private fun severed(json: String) =
        recoveryMessageFixture(json)?.severedBySuspend(1_000_000L, 1_900_000L) == true

    @Test
    fun schedulerJitterGapIsNotASuspend() {
        assertNull(OpenCodeServerProtocol.detectSuspendGapMillis(1_000L, 1_000L + 89_000L, 30_000L))
    }

    @Test
    fun oversizedWallClockGapIsASuspend() {
        assertEquals(
            600_000L,
            OpenCodeServerProtocol.detectSuspendGapMillis(1_000L, 601_000L, 30_000L),
        )
    }

    @Test
    fun firstPeriodicRunNeverReportsASuspend() {
        assertNull(OpenCodeServerProtocol.detectSuspendGapMillis(0L, 10_000_000L, 30_000L))
    }

    @Test
    fun errorSettledTurnSpanningTheSuspendIsSevered() {
        // Same shape as the captured user-stop message; created before the sleep and
        // error-settled after the wake is the suspend-severed signature.
        val json =
            """{"id":"msg_1","time":{"created":900000,"completed":2000000},"type":"assistant","agent":"build","content":[{"type":"text","id":"text-0","text":"partial"}],"finish":"error","error":{"type":"unknown","message":"fetch failed"}}"""
        assertTrue(severed(json))
    }

    @Test
    fun turnStoppedByTheUserBeforeTheSuspendIsNotSevered() {
        val json =
            """{"id":"msg_1","time":{"created":900000,"completed":950000},"type":"assistant","finish":"error","error":{"type":"unknown","message":"Provider turn interrupted"}}"""
        assertFalse(severed(json))
    }

    @Test
    fun explicitAbortAfterWakingDoesNotTriggerAContinuation() {
        for (error in
            listOf(
                """{"type":"aborted"}""",
                """{"name":"MessageAbortedError"}""",
                """{"type":"unknown","message":"Provider turn interrupted"}""",
                """{"name":"UnknownError","data":{"message":"Provider turn interrupted"}}""",
                """{"type":"unknown","name":"MessageAbortedError"}""",
                """{"type":"interrupted"}""",
                "{}",
            )) {
            val message =
                """{"type":"assistant","time":{"created":900000,"completed":2000000},"error":$error}"""
            assertFalse(severed(message))
        }
    }

    @Test
    fun conflictingCompletionOrRetryMarkersBlockWakeRecovery() {
        for (marker in
            listOf(
                """"finish":"stop"""",
                """"finish":"tool-calls"""",
                """"finish":false""",
                """"outcome":"interrupted"""",
                """"retry":{"attempt":1}""",
            )) {
            val message =
                """{"type":"assistant","time":{"created":900000,"completed":2000000},"error":{"type":"provider.internal"},$marker}"""
            assertFalse(marker, severed(message))
            assertFalse(marker, interrupted(message))
        }
    }

    @Test
    fun turnStartedAfterTheResumeIsNotSevered() {
        val json =
            """{"id":"msg_1","time":{"created":1950000,"completed":1960000},"type":"assistant","finish":"error","error":{"type":"unknown","message":"whatever"}}"""
        assertFalse(severed(json))
    }

    @Test
    fun cleanlyCompletedTurnSpanningTheSuspendIsNotSevered() {
        val json =
            """{"id":"msg_1","time":{"created":900000,"completed":2000000},"type":"assistant","content":[{"type":"text","id":"text-0","text":"done"}]}"""
        assertFalse(severed(json))
    }

    @Test
    fun unsettledTurnIsNotSeveredYet() {
        val json = """{"id":"msg_1","time":{"created":900000},"type":"assistant"}"""
        assertFalse(severed(json))
    }

    @Test
    fun userMessageIsNotSevered() {
        val json = """{"id":"msg_1","time":{"created":900000},"type":"user","text":"prompt"}"""
        assertFalse(severed(json))
    }

    @Test
    fun unsettledTurnFromBeforeTheSleepIsAPollingCandidate() {
        val json = """{"id":"msg_1","time":{"created":900000},"type":"assistant"}"""
        assertTrue(checkNotNull(recoveryMessageFixture(json)).streamingBefore(1_000_000L))
    }

    @Test
    fun unsettledTurnStartedAfterTheSleepIsNotAPollingCandidate() {
        val json = """{"id":"msg_1","time":{"created":1950000},"type":"assistant"}"""
        assertFalse(checkNotNull(recoveryMessageFixture(json)).streamingBefore(1_000_000L))
    }

    @Test
    fun settledTurnIsNotAPollingCandidate() {
        val json =
            """{"id":"msg_1","time":{"created":900000,"completed":950000},"type":"assistant"}"""
        assertFalse(checkNotNull(recoveryMessageFixture(json)).streamingBefore(1_000_000L))
    }

    @Test
    fun userMessageIsNotAPollingCandidate() {
        val json = """{"id":"msg_1","time":{"created":900000},"type":"user","text":"prompt"}"""
        assertFalse(checkNotNull(recoveryMessageFixture(json)).streamingBefore(1_000_000L))
    }

    @Test
    fun recoverySkipsAmbiguousParentsAndArchivedOrRevertedHistory() {
        val entries =
            listOf(
                """{"id":"ses_bad","time":{"updated":1},"parentID":false}""",
                """{"id":"ses_blank","time":{"updated":1},"parentID":""}""",
                """{"id":"ses_archived","time":{"updated":1,"archived":1}}""",
                """{"id":"ses_reverted","time":{"updated":1},"revert":{"messageID":"msg_2"}}""",
                """{"id":"ses_stopped","time":{"updated":1},"outcome":"interrupted"}""",
                """{"id":"ses_future","time":{"updated":12}}""",
                """{"id":"ses_ok","time":{"updated":1},"parentID":null}""",
            )
        val json = """{"data":[${entries.joinToString()}]}"""
        assertEquals(
            listOf("ses_ok"),
            OpenCodeServerProtocol.parseSessionList(json, 10, 10).map { it.id },
        )
        assertNull(OpenCodeSessionApi.parseSessionInfo(entries.first(), OpenCodeWireProtocol.V1_18))
    }

    @Test
    fun parseSessionListFiltersByRecency() {
        val now = System.currentTimeMillis()
        val json =
            """{"data":[
            {"id":"ses_recent","time":{"created":${now - 60000},"updated":${now - 60000}}},
            {"id":"ses_old","time":{"created":${now - 600000},"updated":${now - 600000}}}]}"""
        val sessions =
            OpenCodeServerProtocol.parseSessionList(json, maxAgeMillis = 300_000, nowMillis = now)
        assertEquals(1, sessions.size)
        assertEquals("ses_recent", sessions[0].id)
    }

    @Test
    fun parseSessionListParsesMultipleSessions() {
        val now = System.currentTimeMillis()
        val recent = now - 10000
        val json =
            """{"data":[
            {"id":"ses_a","time":{"created":$recent,"updated":$recent}},
            {"id":"ses_b","time":{"created":$recent,"updated":$recent}}]}"""
        val sessions =
            OpenCodeServerProtocol.parseSessionList(json, maxAgeMillis = 300_000, nowMillis = now)
        assertEquals(2, sessions.size)
        assertTrue(sessions.map { it.id }.containsAll(listOf("ses_a", "ses_b")))
    }

    @Test
    fun parseSessionListReturnsEmptyForEmptyData() {
        val sessions =
            OpenCodeServerProtocol.parseSessionList(
                """{"data":[]}""",
                maxAgeMillis = 300_000,
                nowMillis = System.currentTimeMillis(),
            )
        assertTrue(sessions.isEmpty())
    }

    @Test
    fun parseSessionListDeduplicatesById() {
        val now = System.currentTimeMillis()
        val recent = now - 1000
        val json =
            """{"data":[
            {"id":"ses_dup","time":{"created":$recent,"updated":$recent}},
            {"id":"ses_dup","time":{"created":$recent,"updated":$recent}}]}"""
        val sessions =
            OpenCodeServerProtocol.parseSessionList(json, maxAgeMillis = 300_000, nowMillis = now)
        assertEquals(1, sessions.size)
    }

    @Test
    fun parseSessionListExposesParentIdOfChildSessions() {
        val now = System.currentTimeMillis()
        val recent = now - 1000
        val json =
            """{"data":[
            {"id":"ses_top","time":{"created":$recent,"updated":$recent}},
            {"id":"ses_child","parentID":"ses_top","time":{"created":$recent,"updated":$recent}}]}"""
        val sessions =
            OpenCodeServerProtocol.parseSessionList(json, maxAgeMillis = 300_000, nowMillis = now)
        assertEquals(listOf(null, "ses_top"), sessions.map { it.parentID })
    }

    @Test
    fun parseSessionListReadsV2LocationDirectory() {
        val now = System.currentTimeMillis()
        val recent = now - 1000
        val json =
            """{"data":[
            {"id":"ses_loc","time":{"created":$recent,"updated":$recent},
             "location":{"directory":"/private/tmp/project"}}]}"""
        val sessions =
            OpenCodeServerProtocol.parseSessionList(json, maxAgeMillis = 300_000, nowMillis = now)
        assertEquals(listOf("/private/tmp/project"), sessions.map { it.directory })
    }

    @Test
    fun parseSessionListReadsLegacyDirectoryField() {
        val now = System.currentTimeMillis()
        val recent = now - 1000
        val json =
            """{"data":[
            {"id":"ses_dir","directory":"/Users/me/project","time":{"created":$recent,"updated":$recent}}]}"""
        val sessions =
            OpenCodeServerProtocol.parseSessionList(json, maxAgeMillis = 300_000, nowMillis = now)
        assertEquals(listOf("/Users/me/project"), sessions.map { it.directory })
    }

    @Test
    fun malformedLocationsAndEnvelopesCannotFallBackToALegacyDirectory() {
        for (location in
            listOf(
                "null",
                "{}",
                "false",
                """{"directory":" "}""",
                """{"directory":12}""",
                """{"directory":"relative"}""",
                """{"directory":"/invalid\u0000dir"}""",
            )) {
            val session = """{"id":"ses_1","directory":"/stale","location":$location}"""
            assertNull(
                OpenCodeSessionApi.parseSessionInfo(
                    """{"data":$session}""",
                    OpenCodeWireProtocol.V2_CLI,
                ),
            )
        }
        val malformed = """{"data":null,"id":"ses_1","directory":"/stale"}"""
        assertNull(OpenCodeSessionApi.parseSessionInfo(malformed, OpenCodeWireProtocol.V1_18))
        assertNull(OpenCodeSessionApi.parseSessionInfo(malformed, OpenCodeWireProtocol.V2_CLI))
    }

    @Test
    fun parseSessionListDoesNotPairIdWithNextSessionsTimestamp() {
        val now = System.currentTimeMillis()
        val recent = now - 1000
        val json =
            """{"data":[
            {"id":"ses_no_time"},
            {"id":"ses_recent","time":{"created":$recent,"updated":$recent}}]}"""
        val sessions =
            OpenCodeServerProtocol.parseSessionList(json, maxAgeMillis = 300_000, nowMillis = now)
        assertEquals(listOf("ses_recent"), sessions.map { it.id })
    }

    @Test
    fun recoveryRetainsMessageIdentityAndEscapedTextFromTheSelectedStore() {
        val text = """fun main() { println(\"}\") }"""
        val part = """{"type":"text","text":"$text"}"""
        val cli = """{"type":"user","id":"msg_a","time":{"created":1},"text":"$text"}"""
        val classic =
            """{"info":{"id":"msg_a","sessionID":"ses_x","role":"user","time":{"created":1}},"parts":[$part]}"""
        for ((body, isCli) in
            listOf("""{"data":[$cli],"cursor":{}}""" to true, "[$classic]" to false)) {
            fun read(json: String) =
                checkNotNull(
                    (OpenCodeSessionApi.parseLastMessageResponse(json, isCli, "ses_x")
                            as OpenCodeProtocolResult.Success)
                        .value,
                )
            val original = read(body)
            assertEquals("msg_a", original.id)
            assertEquals(OpenCodeRecoveryMessage.State.UNANSWERED, original.state)
            assertEquals(original, read(body))
            assertFalse(original == read(body.replace(text, "Changed")))
            assertFalse(original.toString().contains("println"))
        }
    }

    @Test
    fun fetchRecentSessionsReportsConnectionError() {
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader("test")
        val result =
            OpenCodeServerProtocol.fetchRecentSessionsResult(
                "http://127.0.0.1:1",
                auth,
                "/tmp/project",
                connectTimeoutMillis = 100,
                readTimeoutMillis = 100,
            )
        assertTrue(result is OpenCodeProtocolResult.Failure)
    }

    @Test
    fun fetchRecentSessionsFollowsCursorPages() {
        val requests = AtomicInteger()
        val queries = java.util.Collections.synchronizedList(mutableListOf<String>())
        val now = System.currentTimeMillis()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/session") { exchange ->
            val request = requests.incrementAndGet()
            queries.add(exchange.requestURI.rawQuery.orEmpty())
            val body =
                if (exchange.requestURI.rawQuery.orEmpty().contains("cursor=")) {
                    """{"data":[{"id":"ses_page2","time":{"updated":${now - 1}}}],"cursor":{}}"""
                } else {
                    """{"data":[{"id":"ses_page1","time":{"updated":${now - 2}}}],"cursor":{"next":"page-2"}}"""
                }
            exchange.sendResponseHeaders(200, body.toByteArray().size.toLong())
            exchange.responseBody.use { it.write(body.toByteArray()) }
            assertTrue(request <= 2)
        }
        server.start()
        try {
            val result =
                OpenCodeServerProtocol.fetchRecentSessionsResult(
                    "http://127.0.0.1:${server.address.port}",
                    OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                    "/tmp/project",
                    maxAgeMillis = Long.MAX_VALUE,
                    nowMillis = now,
                )
            assertTrue(result is OpenCodeProtocolResult.Success)
            assertEquals(
                listOf("ses_page1", "ses_page2"),
                (result as OpenCodeProtocolResult.Success).value.map { it.id },
            )
            assertEquals(2, requests.get())
            assertTrue(queries[0].contains("directory="))
            assertTrue(queries[0].contains("order=desc"))
            assertTrue(queries[1].contains("limit=20"))
            assertTrue(queries[1].contains("directory="))
            assertTrue(queries[1].contains("order=desc"))
            assertTrue(queries[1].contains("cursor="))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun classicMessageUsesInfoForCompletionAndPartsForPendingTools() {
        fun classic(info: String, parts: String = "[]"): OpenCodeRecoveryMessage {
            val body = """[{"info":{"id":"msg_1","sessionID":"ses_x",$info},"parts":$parts}]"""
            return checkNotNull(
                (OpenCodeSessionApi.parseLastMessageResponse(body, false, "ses_x")
                        as OpenCodeProtocolResult.Success)
                    .value,
            )
        }
        val assistant = """"role":"assistant","time":{"created":100,"completed":2000}"""
        val failed = classic("""$assistant,"error":{"name":"FetchError"}""")
        assertTrue(failed.severedBySuspend(200, 1900))
        assertFalse(failed.interruptedByRestart(3000))
        val stopped = classic("""$assistant,"error":{"name":"MessageAbortedError"}""")
        assertFalse(stopped.severedBySuspend(200, 1900))
        val running = """[{"type":"tool","state":{"status":"running"}}]"""
        assertTrue(classic(assistant, running).interruptedByRestart(3000))
        assertFalse(classic("""$assistant,"finish":"stop"""", running).interruptedByRestart(3000))
        assertTrue(
            classic(
                    """"role":"user","time":{"created":50}""",
                    """[{"type":"text","text":"Hello"}]""",
                )
                .interruptedByRestart(100),
        )
    }

    @Test
    fun fetchLastMessageJsonUsesOnlyTheWebPanelsV1Store() {
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/session") { exchange ->
            seen.add(exchange.requestURI.path + "?" + exchange.requestURI.rawQuery.orEmpty())
            val body =
                """[{"info":{"role":"assistant","id":"msg_turn","sessionID":"ses_abc123","time":{"created":99}},"parts":[]}]"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.createContext("/api/session") { exchange ->
            seen.add("v2:" + exchange.requestURI.path)
            val body = """{"data":[{"type":"user","time":{"created":1}}],"cursor":{}}"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val result =
                OpenCodeServerProtocol.fetchLastMessageResult(
                    "http://127.0.0.1:${server.address.port}",
                    OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                    "/tmp/project",
                    "ses_abc123",
                )
            val msg = (result as OpenCodeProtocolResult.Success).value
            assertNotNull(msg)
            assertEquals(OpenCodeRecoveryMessage.State.STREAMING, msg!!.state)
            assertEquals("msg_turn", msg.id)
            assertTrue(msg.interruptedByRestart(100))
            // v1 answered → v2 must not be consulted.
            assertTrue(seen.any { it.startsWith("/session/ses_abc123/message?") })
            assertTrue(seen.none { it.startsWith("v2:") })
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun emptyWebHistoryNeverBorrowsAnUnansweredTurnFromTheEmbeddedV2Store() {
        val embeddedRequests = java.util.concurrent.atomic.AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/session") { exchange ->
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.use { it.write("[]".toByteArray()) }
        }
        server.createContext("/api/session") { exchange ->
            embeddedRequests.incrementAndGet()
            val body = """{"data":[{"type":"assistant","time":{"created":12345}}],"cursor":{}}"""
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val result =
                OpenCodeServerProtocol.fetchLastMessageResult(
                    "http://127.0.0.1:${server.address.port}",
                    OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                    "/tmp/project",
                    "ses_abc123",
                )
            assertEquals(OpenCodeProtocolResult.Success(null), result)
            assertEquals(0, embeddedRequests.get())
        } finally {
            server.stop(0)
        }
    }

    private data class CapturedHttpRequest(
        val method: String,
        val target: String,
        val body: String,
    )

    private fun <T> withCapturedHttpRequest(
        status: Int = 200,
        responseBody: String = "",
        block: (baseUrl: String) -> T,
    ): Pair<T, CapturedHttpRequest> {
        val captured = java.util.concurrent.CompletableFuture<CapturedHttpRequest>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val query = exchange.requestURI.rawQuery
            val target = exchange.requestURI.rawPath + if (query.isNullOrEmpty()) "" else "?$query"
            captured.complete(CapturedHttpRequest(exchange.requestMethod, target, body))
            val bytes = responseBody.toByteArray(Charsets.UTF_8)
            if (bytes.isEmpty()) {
                exchange.sendResponseHeaders(status, -1)
                exchange.close()
            } else {
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            val result = block("http://127.0.0.1:${server.address.port}")
            return result to captured.get(5, TimeUnit.SECONDS)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun replyToPermissionReturnsFalseForInvalidIds() {
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader("test")
        assertFalse(
            OpenCodeServerProtocol.replyToPermission(
                "http://127.0.0.1:1",
                auth,
                "/tmp",
                "invalid",
                "per_1",
                OpenCodePermissionResponse.ONCE,
            ),
        )
        assertFalse(
            OpenCodeServerProtocol.replyToPermission(
                "http://127.0.0.1:1",
                auth,
                "/tmp",
                "ses_1",
                "not a valid id",
                OpenCodePermissionResponse.ONCE,
            ),
        )
    }

    @Test
    fun replyToPermissionPostsToNonDeprecatedReplyEndpoint() {
        val (accepted, request) =
            withCapturedHttpRequest { base ->
                OpenCodeServerProtocol.replyToPermission(
                    base,
                    OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                    "/tmp/project",
                    "ses_abc123",
                    "per_abc123",
                    OpenCodePermissionResponse.ONCE,
                )
            }
        assertTrue(accepted)
        // Non-deprecated successor: POST /permission/{requestID}/reply, not the deprecated
        // POST /session/{id}/permissions/{id} form.
        assertEquals("POST", request.method)
        assertTrue(request.target.startsWith("/permission/per_abc123/reply?directory="))
        assertFalse(request.target.contains("/permissions/"))
        assertEquals("{\"reply\":\"once\"}", request.body)
    }

    @Test
    fun replyToPermissionOnCliTwoPostsDecision() {
        val (accepted, request) =
            withCapturedHttpRequest(status = 204) { base ->
                OpenCodeServerProtocol.replyToPermission(
                    base,
                    OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                    "/tmp/project",
                    "ses_abc123",
                    "per_abc123",
                    OpenCodePermissionResponse.ONCE,
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                )
            }
        assertTrue(accepted)
        assertEquals("POST", request.method)
        assertEquals("/api/session/ses_abc123/permission/per_abc123/reply", request.target)
        assertEquals("{\"decision\":\"once\"}", request.body)
    }

    @Test
    fun parseSessionDiffParsesFileEntries() {
        val json =
            """
            [
              {"file":"src/Foo.kt","patch":"@@ -1 +1 @@\n-a\n+b","additions":1,"deletions":1,"status":"modified"},
              {"file":"new.txt","patch":"@@ -0,0 +1 @@\n+x","additions":1,"deletions":0,"status":"added"},
              {"file":"empty.txt","additions":0,"deletions":0}
            ]
            """
                .trimIndent()
        val diffs = OpenCodeServerProtocol.parseSessionDiff(json, OpenCodeWireProtocol.V1_18)
        assertEquals(3, diffs.size)
        assertEquals("src/Foo.kt", diffs[0].file)
        assertEquals("@@ -1 +1 @@\n-a\n+b", diffs[0].patch)
        assertEquals(1L, diffs[0].additions)
        assertEquals(1L, diffs[0].deletions)
        assertEquals("modified", diffs[0].status)
        assertEquals("added", diffs[1].status)
        assertEquals("empty.txt", diffs[2].file)
        assertNull(diffs[2].patch)
        assertNull(diffs[2].status)
        assertEquals(0L, diffs[2].additions)
        assertTrue(
            OpenCodeServerProtocol.parseSessionDiff(
                    json.replace(
                        """{"file":"empty.txt","additions":0,"deletions":0}""",
                        """{"file":"empty.txt","deletions":0}""",
                    ),
                    OpenCodeWireProtocol.V1_18,
                )
                .isEmpty(),
        )
        // optionalKey permits an absent status, not an explicit JSON null.
        assertTrue(
            OpenCodeServerProtocol.parseSessionDiff(
                    json.replace(
                        """{"file":"empty.txt","additions":0,"deletions":0}""",
                        """{"file":"empty.txt","additions":0,"deletions":0,"status":null}""",
                    ),
                    OpenCodeWireProtocol.V1_18,
                )
                .isEmpty(),
        )
    }

    @Test
    fun parseSessionDiffReturnsEmptyForNonArray() {
        assertTrue(
            OpenCodeServerProtocol.parseSessionDiff("{}", OpenCodeWireProtocol.V1_18).isEmpty(),
        )
        assertTrue(
            OpenCodeServerProtocol.parseSessionDiff("", OpenCodeWireProtocol.V1_18).isEmpty(),
        )
        assertTrue(
            OpenCodeServerProtocol.parseSessionDiff("not json", OpenCodeWireProtocol.V1_18)
                .isEmpty(),
        )
    }

    @Test
    fun parseSessionDiffUnwrapsCliDataEnvelope() {
        val json =
            """{"data":[{"file":"src/Foo.kt","patch":"@@ -1 +1 @@\n-a\n+b","additions":1,"deletions":1,"status":"modified"}]}"""
        val diffs = OpenCodeServerProtocol.parseSessionDiff(json, OpenCodeWireProtocol.V2_CLI)
        assertEquals(1, diffs.size)
        assertEquals("src/Foo.kt", diffs[0].file)
        assertTrue(
            OpenCodeServerProtocol.parseSessionDiff(
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                    json = wireFixture("v2_cli/session-diff-empty.json"),
                )
                .isEmpty(),
        )
        val live =
            OpenCodeServerProtocol.parseSessionDiff(
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
                json = wireFixture("v2_cli/session-diff-added.json"),
            )
        assertEquals(1, live.size)
        assertEquals(
            "src/test/resources/de/moritzf/opencodewebpanel/server/wire/v2_cli/cli2-diff-probe.txt",
            live[0].file,
        )
        assertEquals("added", live[0].status)
        assertEquals(1L, live[0].additions)
        assertTrue(live[0].patch!!.contains("CLI2_DIFF_PROBE_EDITED"))
        val vcs =
            OpenCodeServerProtocol.parseSessionDiff(
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
                json = wireFixture("v2_cli/vcs-diff-working.json"),
            )
        assertEquals("fragility.md", vcs.single().file)
        assertEquals("added", vcs.single().status)
    }

    @Test
    fun fetchVcsDiffResultRequestsWorkingModeOnCli() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        server.createContext("/api/vcs/diff") { exchange ->
            seen.add(exchange.requestURI.rawQuery.orEmpty())
            val body = wireFixture("v2_cli/vcs-diff-working.json").toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val result =
                OpenCodeServerProtocol.fetchVcsDiffResult(
                    "http://127.0.0.1:${server.address.port}",
                    OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                    "/proj",
                    "working",
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                )
            assertTrue(result is OpenCodeProtocolResult.Success)
            assertEquals(
                "fragility.md",
                (result as OpenCodeProtocolResult.Success).value.single().file,
            )
            assertTrue(seen.single().contains("mode=working"))
            assertTrue(seen.single().contains("location%5Bdirectory%5D=%2Fproj"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun classicVcsDiffUsesTheDirectoryAndTheNativeGitAndBranchModes() {
        for (protocol in
            listOf(OpenCodeWireProtocol.V1_18, OpenCodeWireProtocol.V1_18_EMBEDDED_V2)) {
            for ((mode, query) in listOf("working" to "git", "branch" to "branch")) {
                val (result, request) =
                    withCapturedHttpRequest(
                        responseBody =
                            """[{"file":" notes #1.md ","patch":"diff","additions":0,"deletions":0}]""",
                    ) { base ->
                        OpenCodeServerProtocol.fetchVcsDiffResult(
                            base,
                            "",
                            "/repo #1 ",
                            mode,
                            wireProtocol = protocol,
                        )
                    }
                assertEquals("/vcs/diff?mode=$query&directory=%2Frepo+%231+", request.target)
                assertEquals(
                    " notes #1.md ",
                    (result as OpenCodeProtocolResult.Success).value.single().file,
                )
            }
        }
        for (body in listOf("""{"data":[]}""", """[{"file":null}]""", "<html>")) {
            val (result, _) =
                withCapturedHttpRequest(responseBody = body) { base ->
                    OpenCodeServerProtocol.fetchVcsDiffResult(base, "", "/repo", "working")
                }
            assertEquals(
                OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                (result as OpenCodeProtocolResult.Failure).kind,
            )
        }
    }

    @Test
    fun fetchVcsDiffResultSkippedOnUnknownProtocol() {
        val result =
            OpenCodeServerProtocol.fetchVcsDiffResult(
                "http://127.0.0.1:1",
                OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                "/proj",
                "working",
                wireProtocol = OpenCodeWireProtocol.UNKNOWN,
            )
        assertEquals(
            OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
            (result as OpenCodeProtocolResult.Failure).kind,
        )
    }

    @Test
    fun fetchVcsDiffResultRejectsUnknownMode() {
        val result =
            OpenCodeServerProtocol.fetchVcsDiffResult(
                "http://127.0.0.1:1",
                OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                "/proj",
                "committed",
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
            )
        assertEquals(
            OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            (result as OpenCodeProtocolResult.Failure).kind,
        )
    }

    @Test
    fun parseToolPartChangeReadsEditFilediff() {
        val json =
            """
            {"id":"prt_edit","type":"tool","tool":"edit","state":{"status":"completed",
             "input":{"filePath":"/proj/src/A.kt"},
             "metadata":{"filediff":{"file":"/proj/src/A.kt","patch":"@@ -1 +1 @@\n-a\n+b","additions":1,"deletions":1}}}}
            """
                .trimIndent()
        val change = OpenCodeServerProtocol.parseToolPartChange(json)
        assertEquals(1, change.diffs.size)
        assertEquals("/proj/src/A.kt", change.diffs[0].file)
        assertEquals("@@ -1 +1 @@\n-a\n+b", change.diffs[0].patch)
        assertNull(change.fileHint)
        val conflictingAlias =
            json.replace(
                """"file":"/proj/src/A.kt"""",
                """"file":"/proj/src/A.kt","relativePath":"wrong.kt","filePath":"wrong.kt"""",
            )
        assertEquals(
            "/proj/src/A.kt",
            OpenCodeServerProtocol.parseToolPartChange(conflictingAlias).diffs.single().file,
        )
    }

    @Test
    fun parseToolPartChangeReadsApplyPatchFiles() {
        val json =
            """
            {"id":"prt_patch","type":"tool","tool":"apply_patch","state":{"status":"completed","metadata":{"files":[
              {"filePath":"/proj/src/A.kt","relativePath":"src/A.kt","type":"update","patch":"@@ -1 +1 @@\n-a\n+b","additions":1,"deletions":1},
              {"filePath":"/proj/src/B.kt","relativePath":"src/B.kt","type":"add","patch":"@@ -0,0 +1 @@\n+n","additions":1,"deletions":0}
            ]}}}
            """
                .trimIndent()
        val change = OpenCodeServerProtocol.parseToolPartChange(json)
        assertEquals(listOf("src/A.kt", "src/B.kt"), change.diffs.map { it.file })
        assertEquals("added", change.diffs[1].status)
        assertNull(change.fileHint)
    }

    @Test
    fun parseToolPartChangeReadsCliEditFilesField() {
        val change =
            OpenCodeServerProtocol.parseToolPartChange(wireFixture("v2_cli/tool-part-edit.json"))
        assertEquals(1, change.diffs.size)
        assertEquals(
            "src/test/resources/de/moritzf/opencodewebpanel/server/wire/v2_cli/cli2-diff-probe.txt",
            change.diffs[0].file,
        )
        assertEquals("modified", change.diffs[0].status)
        assertEquals(1L, change.diffs[0].additions)
        assertEquals(1L, change.diffs[0].deletions)
        assertTrue(change.diffs[0].patch!!.contains("-CLI2_DIFF_PROBE"))
        assertNull(change.fileHint)
    }

    @Test
    fun parseToolPartChangeCliWriteYieldsPathHint() {
        val change =
            OpenCodeServerProtocol.parseToolPartChange(wireFixture("v2_cli/tool-part-write.json"))
        assertTrue(change.diffs.isEmpty())
        assertTrue(change.fileHint!!.endsWith("cli2-diff-probe.txt"))
    }

    @Test
    fun parseToolPartChangeWriteYieldsFileHint() {
        val json =
            """
            {"id":"prt_write","type":"tool","tool":"write","state":{"status":"completed",
             "input":{"filePath":"/proj/src/New.kt","content":"hi"},
             "metadata":{"filepath":"/proj/src/New.kt","exists":false}}}
            """
                .trimIndent()
        val change = OpenCodeServerProtocol.parseToolPartChange(json)
        assertTrue(change.diffs.isEmpty())
        assertEquals("/proj/src/New.kt", change.fileHint)
        assertNull(
            OpenCodeServerProtocol.parseToolPartChange(json.replace("write", "read")).fileHint,
        )
        assertNull(
            OpenCodeServerProtocol.parseToolPartChange(json.replace("completed", "error")).fileHint,
        )
    }

    @Test
    fun classicToolGroupPagesToTheEarlierAssistantAndPreservesRowOrder() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        server.createContext("/session/ses_abc123/message") { exchange ->
            val query = exchange.requestURI.rawQuery.orEmpty()
            seen.add(query)
            val (body, cursor) =
                if (!query.contains("before=")) {
                    """[{"info":{"id":"msg_1","role":"assistant","sessionID":"ses_abc123"},"parts":[
                    {"id":"prt_write","type":"tool","tool":"write","sessionID":"ses_abc123","messageID":"msg_1",
                      "state":{"status":"completed","input":{"filePath":"B.kt"}}}
                    ]}]""" to
                        "cursor1 +&"
                } else {
                    """[{"info":{"id":"msg_2","role":"assistant","sessionID":"ses_abc123"},"parts":[
                  {"id":"prt_other","type":"text","text":"x"},
                  {"id":"prt_edit","type":"tool","tool":"edit","messageID":"msg_2","sessionID":"ses_abc123","state":{"status":"completed",
                   "metadata":{"filediff":{"file":"A.kt","patch":"@@ -1 +1 @@\n-a\n+b","additions":1,"deletions":1}}}}
                ]}]""" to
                        null
                }
            val bytes = body.toByteArray()
            if (cursor != null) exchange.responseHeaders.add("X-Next-Cursor", cursor)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val result =
                OpenCodeServerProtocol.fetchToolPartChanges(
                    "http://127.0.0.1:${server.address.port}",
                    OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                    "/tmp/project",
                    "ses_abc123",
                    OpenCodeToolSelection(mapOf("prt_edit" to "msg_2", "prt_write" to "msg_1")),
                )
            assertTrue(result is OpenCodeProtocolResult.Success)
            val change = (result as OpenCodeProtocolResult.Success).value
            assertEquals("A.kt", change.first().diffs.single().file)
            assertEquals("B.kt", change.last().fileHint)
            assertTrue(seen[0].contains("limit=50"))
            assertFalse(seen[0].contains("before="))
            assertTrue(seen[1].contains("before=cursor1+%2B%26"))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun cliToolGroupPagesPastAReusedIdAndPreservesRowOrder() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seen = java.util.Collections.synchronizedList(mutableListOf<String>())
        server.createContext("/api/session/ses_abc123/message") { exchange ->
            seen.add(exchange.requestURI.rawQuery.orEmpty())
            val body =
                if (exchange.requestURI.rawQuery.contains("cursor=")) {
                    """{"data":[{"id":"msg_asst","type":"assistant","content":[
                  {"id":"call-b","name":"edit","type":"tool","state":{"status":"completed","metadata":{"files":[{"file":"B.kt","patch":"b","additions":1,"deletions":0}]}}}
                ]}],"cursor":{"next":"older"}}"""
                } else {
                    """{"data":[{"id":"msg_new","type":"assistant","content":[
                  {"id":"call-a","name":"edit","type":"tool","state":{"status":"completed","metadata":{"files":[{"file":"A.kt","patch":"a","additions":1,"deletions":0}]}}},
                  {"id":"call-b","name":"edit","type":"tool","state":{"status":"completed","metadata":{"files":[{"file":"wrong.kt","patch":"wrong"}]}}}
                ]}],"cursor":{"next":"next +&"}}"""
                }
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val result =
                OpenCodeServerProtocol.fetchToolPartChanges(
                    "http://127.0.0.1:${server.address.port}",
                    OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                    "/tmp/project",
                    "ses_abc123",
                    OpenCodeToolSelection(mapOf("call-b" to "msg_asst", "call-a" to "msg_new")),
                    wireProtocol = OpenCodeWireProtocol.V2_CLI,
                )
            assertTrue(result is OpenCodeProtocolResult.Success)
            val changes = (result as OpenCodeProtocolResult.Success).value
            assertEquals(listOf("B.kt", "A.kt"), changes.map { it.diffs.single().file })
            assertEquals(listOf("limit=50", "limit=50&cursor=next+%2B%26"), seen)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun fetchToolPartChangeRejectsInvalidPartId() {
        val result =
            OpenCodeServerProtocol.fetchToolPartChanges(
                "http://127.0.0.1:1",
                OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                "/tmp",
                "ses_abc123",
                OpenCodeToolSelection(mapOf("msg_not_a_part" to "msg_asst")),
            )
        assertEquals(
            OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
            (result as OpenCodeProtocolResult.Failure).kind,
        )
    }

    @Test
    fun fetchSessionDiffRejectsInvalidIdentifiers() {
        val auth = OpenCodeServerProtocol.buildBasicAuthHeader("test")
        assertEquals(
            OpenCodeProtocolResult.Failure(OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER),
            OpenCodeServerProtocol.fetchSessionDiffResult(
                "http://127.0.0.1:1",
                auth,
                "/tmp",
                "invalid",
            ),
        )
        for (message in listOf("ses_wrong_kind", "msg_", "", " ")) {
            val invalidMessage =
                OpenCodeServerProtocol.fetchSessionDiffResult(
                    "http://127.0.0.1:1",
                    auth,
                    "/tmp",
                    "ses_valid",
                    message,
                )
            assertEquals(
                OpenCodeProtocolResult.Failure.Kind.INVALID_IDENTIFIER,
                (invalidMessage as OpenCodeProtocolResult.Failure).kind,
            )
        }
    }

    @Test
    fun fetchSessionDiffDistinguishesEmptyHttpFailureAndInvalidBody() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/session/ses_test/diff") { exchange ->
            val query = exchange.requestURI.rawQuery.orEmpty()
            when {
                query.contains("directory=fail") -> exchange.sendResponseHeaders(503, -1)
                query.contains("directory=invalid") -> {
                    val body = "{}"
                    exchange.sendResponseHeaders(200, body.length.toLong())
                    exchange.responseBody.use { it.write(body.toByteArray()) }
                }
                else -> {
                    val body = "[]"
                    exchange.sendResponseHeaders(200, body.length.toLong())
                    exchange.responseBody.use { it.write(body.toByteArray()) }
                }
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val auth = OpenCodeServerProtocol.buildBasicAuthHeader("test")
            val empty = OpenCodeServerProtocol.fetchSessionDiffResult(base, auth, "ok", "ses_test")
            assertTrue(empty is OpenCodeProtocolResult.Success && empty.value.isEmpty())

            val failed =
                OpenCodeServerProtocol.fetchSessionDiffResult(base, auth, "fail", "ses_test")
            assertEquals(
                OpenCodeProtocolResult.Failure.Kind.HTTP,
                (failed as OpenCodeProtocolResult.Failure).kind,
            )
            assertEquals(503, failed.statusCode)

            val invalid =
                OpenCodeServerProtocol.fetchSessionDiffResult(base, auth, "invalid", "ses_test")
            assertEquals(
                OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                (invalid as OpenCodeProtocolResult.Failure).kind,
            )
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun sessionDiffAcceptsOnlyTheActiveProtocolsResponseShape() {
        val classic = "[]"
        val cli = """{"data":[]}"""
        for (protocol in
            listOf(
                OpenCodeWireProtocol.V1_18,
                OpenCodeWireProtocol.V1_18_EMBEDDED_V2,
                OpenCodeWireProtocol.V2_CLI,
            )) {
            for (body in listOf(classic, cli)) {
                val (response, _) =
                    withCapturedHttpRequest(responseBody = body) { base ->
                        OpenCodeServerProtocol.fetchSessionDiffResult(
                            base,
                            "",
                            "/project",
                            "ses_one",
                            "msg_first",
                            wireProtocol = protocol,
                        )
                    }
                if ((protocol == OpenCodeWireProtocol.V2_CLI) == (body == cli)) {
                    assertEquals(
                        OpenCodeProtocolResult.Success(emptyList<OpenCodeSnapshotFileDiff>()),
                        response,
                    )
                } else {
                    assertEquals(
                        OpenCodeProtocolResult.Failure(
                            OpenCodeProtocolResult.Failure.Kind.INVALID_BODY,
                        ),
                        response,
                    )
                }
            }
        }
    }

    @Test
    fun fetchSessionDiffRequestsDiffUrlAndParsesResult() {
        val body =
            """[{"file":"src/Foo.kt","patch":"@@ -1 +1 @@\n-a\n+b","additions":1,"deletions":1,"status":"modified"}]"""
        val (result, request) =
            withCapturedHttpRequest(responseBody = body) { base ->
                OpenCodeServerProtocol.fetchSessionDiffResult(
                    base,
                    OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                    "/tmp/project",
                    "ses_abc123",
                )
            }
        assertEquals("GET", request.method)
        assertTrue(request.target.startsWith("/session/ses_abc123/diff?directory="))
        assertFalse(request.target.contains("messageID"))
        val diffs = (result as OpenCodeProtocolResult.Success).value
        assertEquals(1, diffs.size)
        assertEquals("src/Foo.kt", diffs[0].file)
    }

    @Test
    fun cliSessionIdRoutesUseTheirOwnLocationAndDiffFromMessage() {
        val protocol = OpenCodeWireProtocol.V2_CLI
        val (_, info) =
            withCapturedHttpRequest(responseBody = """{"data":{"id":"ses_1"}}""") { base ->
                OpenCodeServerProtocol.fetchSessionInfo(
                    base,
                    "",
                    "/project",
                    "ses_1",
                    wireProtocol = protocol,
                )
            }
        assertEquals("/api/session/ses_1", info.target)
        val (_, diff) =
            withCapturedHttpRequest(responseBody = """{"data":[]}""") { base ->
                OpenCodeServerProtocol.fetchSessionDiffResult(
                    base,
                    "",
                    "/project",
                    "ses_1",
                    "msg_first",
                    wireProtocol = protocol,
                )
            }
        assertEquals("/api/session/ses_1/diff?from=msg_first", diff.target)
        val (_, last) =
            withCapturedHttpRequest(responseBody = """{"data":[]}""") { base ->
                OpenCodeServerProtocol.fetchLastMessageResult(
                    base,
                    "",
                    "/project",
                    "ses_1",
                    wireProtocol = protocol,
                )
            }
        assertEquals("/api/session/ses_1/message?order=desc&limit=1", last.target)
    }

    @Test
    fun fetchSessionDiffAppendsMessageIdParam() {
        val (_, request) =
            withCapturedHttpRequest(responseBody = "[]") { base ->
                OpenCodeServerProtocol.fetchSessionDiffResult(
                    base,
                    OpenCodeServerProtocol.buildBasicAuthHeader("test"),
                    "/tmp/project",
                    "ses_abc123",
                    "msg_xyz",
                )
            }
        assertTrue(request.target.contains("/session/ses_abc123/diff?directory="))
        assertTrue(request.target.contains("&messageID=msg_xyz"))
    }
}
