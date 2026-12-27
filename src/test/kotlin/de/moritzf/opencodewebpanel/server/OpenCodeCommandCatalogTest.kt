package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray
import com.intellij.ide.trustedProjects.TrustedProjectsLocator
import com.intellij.mock.MockProject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.replaceService
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.approval
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeCommandCatalogTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()
    private val store = OpenCodeCustomCommandApprovalStore()

    @Before
    fun setUp() {
        ExtensionTestUtil.maskExtensions(
            TrustedProjectsLocator.EP_NAME,
            emptyList(),
            disposable.disposable,
        )
        ApplicationManager.getApplication()
            .replaceService(
                OpenCodeCustomCommandApprovalStore::class.java,
                store,
                disposable.disposable,
            )
    }

    private fun OpenCodeCommandTestServer.projectRuntime(
        workspace: Path = directory,
    ): OpenCodeProjectRuntime {
        val project =
            object : MockProject(null, disposable.disposable) {
                override fun getBasePath(): String = workspace.toString()
            }
        project.registerService(
            OpenCodeProjectSettingsState::class.java,
            OpenCodeProjectSettingsState().apply { portImportedFromApplication = true },
        )
        val runtime = runtime(project)
        Disposer.register(project, runtime)
        return runtime
    }

    private fun OpenCodeCommandTestServer.catalog(workspace: Path = directory) =
        projectRuntime(workspace).commands

    private fun Path.command(text: String) =
        Files.writeString(
            Files.createDirectories(resolve(".opencode/commands")).resolve("review.md"),
            text,
        )

    @Test
    fun retriesPartiallyPopulatedRegistriesWithoutBlockingMenusOrFetchingOtherProjects() {
        val root = temp.newFolder("repo").toPath().toRealPath()
        val other = temp.newFolder("other").toPath().toRealPath()
        root.command("Review")
        other.command("Unapproved")
        val command = OpenCodeCustomCommandSource.read(root.toString(), "review")!!
        store.approve(command.approval(root.toString())!!)
        OpenCodeCommandTestServer(root).use { server ->
            val catalog = server.catalog()
            val calls = AtomicInteger()
            val third = CountDownLatch(1)
            server.beforeGet = { path ->
                if (path == "/api/command") {
                    server.registry =
                        when (calls.incrementAndGet()) {
                            1 -> emptyMap()
                            2 -> mapOf("init" to "Built-in")
                            else -> mapOf("review" to null)
                        }
                } else third.countDown()
            }
            val key = server.sources().key
            repeat(25) { assertTrue(catalog.forMenu(key).isEmpty()) }
            val complete = third.await(8, TimeUnit.SECONDS)
            assertTrue("No follow-up read after startup: ${server.requests}", complete)
            ApplicationManager.getApplication().invokeAndWait {
                PlatformTestUtil.waitWithEventsDispatching(
                    "connected menu",
                    { catalog.forMenu(key)["review"]?.fingerprint == command.fingerprint },
                    3,
                )
            }
            assertEquals(3, calls.get())
            assertEquals(1, server.requests.count { it == "/api/config" })
            assertTrue(catalog.forMenu(key.copy(backendId = "service:another")).isEmpty())
            assertTrue(catalog.forMenu(key.copy(projectID = "another")).isEmpty())
            assertTrue(catalog.forMenu(key.copy(generation = 2)).isEmpty())
            assertTrue(catalog.forMenu(key.copy(shadowed = listOf(root))).isEmpty())
            assertTrue(catalog.forMenu(key.copy(globalConfig = null)).isEmpty())
            OpenCodeCommandTestServer(other).use { second ->
                val otherCatalog = second.catalog()
                assertTrue(otherCatalog.forMenu(key).isEmpty())
                assertTrue(otherCatalog.forMenu(second.sources().key).isEmpty())
                assertTrue(second.requests.isEmpty())
            }
        }
    }

    @Test
    fun aFailedConfirmationRecoversEvenWhenAnOlderMenuReadSucceedsLast() {
        val root = temp.root.toPath().toRealPath()
        root.command("Review")
        val approval =
            OpenCodeCustomCommandSource.read(root.toString(), "review")!!.approval(
                root.toString(),
            )!!
        store.approve(approval)
        OpenCodeCommandTestServer(root).use { server ->
            val catalog = server.catalog()
            val sources = server.sources()
            assertNotNull(catalog.refresh(sources))
            server.requests.clear()
            val started = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val configs = AtomicInteger()
            server.beforeGet = { path ->
                if (path == "/api/config" && configs.incrementAndGet() == 1) {
                    started.countDown()
                    resume.await(5, TimeUnit.SECONDS)
                }
            }
            catalog.warm()
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                server.unavailable = true
                assertNull(catalog.refresh(sources, setOf("review")))
                repeat(25) { assertTrue(catalog.forMenu(sources.key).isEmpty()) }
            } finally {
                server.unavailable = false
                resume.countDown()
            }
            ApplicationManager.getApplication().invokeAndWait {
                PlatformTestUtil.waitWithEventsDispatching(
                    "fresh command after the failed confirmation",
                    { catalog.forMenu(sources.key)["review"]?.fingerprint == approval.fingerprint },
                    5,
                )
            }
            assertEquals(
                listOf(
                    "/api/command",
                    "/api/config",
                    "/api/command",
                    "/api/command",
                    "/api/config",
                ),
                server.requests.toList(),
            )
        }
    }

    @Test
    fun lateSettingsReadCannotRestoreAnEntryAfterANewerMenuRefreshOrDisposal() {
        val root = temp.root.toPath().toRealPath()
        root.command("Review")
        OpenCodeCommandTestServer(root).use { server ->
            val runtime = server.projectRuntime()
            val catalog = runtime.commands
            val sources = checkNotNull(catalog.current())
            fun blockedRefresh(duringRead: () -> Unit): Set<String>? {
                val started = CountDownLatch(1)
                val resume = CountDownLatch(1)
                server.beforeGet = { path ->
                    if (path == "/api/config") {
                        started.countDown()
                        resume.await(5, TimeUnit.SECONDS)
                    }
                }
                val pending = CompletableFuture.supplyAsync { catalog.refresh(sources) }
                try {
                    assertTrue(started.await(5, TimeUnit.SECONDS))
                    duringRead()
                } finally {
                    resume.countDown()
                }
                return pending.get(5, TimeUnit.SECONDS)?.keys
            }
            blockedRefresh {
                server.registry = emptyMap()
                assertEquals(emptySet<String>(), catalog.refresh(sources, setOf("review"))?.keys)
            }
            assertTrue(catalog.forMenu(sources.key).isEmpty())
            server.registry = mapOf("review" to null)
            assertEquals(setOf("review"), catalog.refresh(sources)?.keys)
            assertNull(blockedRefresh { Disposer.dispose(runtime) })
            assertTrue(catalog.forMenu(sources.key).isEmpty())
            server.requests.clear()
            assertNull(catalog.refresh(sources))
            assertNull(catalog.current())
            assertTrue(server.requests.isEmpty())
        }
    }

    @Test
    fun aClosedSettingsPageDoesNotReadConfigOrEraseTheCurrentMenu() {
        val root = temp.root.toPath().toRealPath()
        root.command("Review")
        OpenCodeCommandTestServer(root).use { server ->
            val catalog = server.catalog()
            val sources = checkNotNull(catalog.current())
            val before = checkNotNull(catalog.refresh(sources))
            assertEquals(setOf("review"), before.keys)
            server.requests.clear()
            val open = AtomicBoolean(true)
            server.beforeGet = { open.set(false) }
            assertNull(catalog.refresh(sources) { open.get() })
            assertEquals(listOf("/api/command"), server.requests.toList())
            assertEquals(before, catalog.forMenu(sources.key))
        }
    }

    @Test
    fun invalidationDuringBackgroundReadCoalescesEventsAndFetchesTheNewRegistration() {
        val root = temp.root.toPath().toRealPath()
        val file = root.command("Review")
        val command = OpenCodeCustomCommandSource.read(root.toString(), "review")!!
        store.approve(command.approval(root.toString())!!)
        OpenCodeCommandTestServer(root).use { server ->
            val catalog = server.catalog()
            val started = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val refreshed = CountDownLatch(1)
            val calls = AtomicInteger()
            server.beforeGet = { path ->
                if (path == "/api/config") {
                    if (calls.incrementAndGet() == 1) {
                        started.countDown()
                        resume.await(5, TimeUnit.SECONDS)
                    } else refreshed.countDown()
                }
            }
            catalog.warm()
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                Files.writeString(file, "---\ndescription: Revised\n---\nUpdated")
                server.registry = mapOf("review" to "Revised")
                repeat(25) { catalog.warm(invalidate = true) }
            } finally {
                resume.countDown()
            }
            assertTrue(refreshed.await(5, TimeUnit.SECONDS))
            val newFingerprint =
                OpenCodeCustomCommandSource.read(root.toString(), "review")!!.fingerprint
            ApplicationManager.getApplication().invokeAndWait {
                PlatformTestUtil.waitWithEventsDispatching(
                    "refreshed command",
                    {
                        catalog.forMenu(server.sources().key)["review"]?.fingerprint ==
                            newFingerprint
                    },
                    3,
                )
            }
            assertEquals(2, calls.get())
        }
    }

    @Test
    fun invalidatedAndReconnectedLookupsCannotPopulateAnOldSnapshot() {
        val root = temp.root.toPath().toRealPath()
        root.command("Review")
        OpenCodeCommandTestServer(root).use { server ->
            val catalog = server.catalog()
            val original = server.connection
            val sources = checkNotNull(catalog.current())
            assertNotNull(catalog.refresh(sources))
            assertFalse(catalog.forMenu(sources.key).isEmpty())
            val started = CountDownLatch(1)
            val resume = CountDownLatch(1)
            server.beforeGet = { path ->
                if (path == "/api/config") {
                    started.countDown()
                    resume.await(5, TimeUnit.SECONDS)
                }
            }
            val pending = CompletableFuture.supplyAsync { catalog.refresh(sources) }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS))
                catalog.warm(invalidate = true)
                assertTrue(catalog.forMenu(sources.key).isEmpty())
            } finally {
                resume.countDown()
            }
            assertNull(pending.get(5, TimeUnit.SECONDS))
            assertTrue(catalog.forMenu(sources.key).isEmpty())
            server.beforeGet = { path ->
                if (path == "/api/config") server.connection = original.copy(generation = 2)
            }
            assertNull(catalog.refresh(sources))
            assertTrue(catalog.forMenu(sources.key).isEmpty())
            assertTrue(catalog.forMenu(server.sources().key).isEmpty())
            server.connection = original.copy(locationDirectory = root.parent.toString())
            assertNull(catalog.current())
        }
    }

    @Test
    fun revokingSandboxConfigSharingInvalidatesMenuAndDiscoveryEvenWithTheSameStamp() {
        val root = temp.root.toPath().toRealPath()
        val path = writeStampedSpec(root.toString(), "shareHostOpencodeConfig:  true")
        OpenCodeCommandTestServer(root).use { server ->
            server.backendId = "sbx:fixture"
            val shared = Files.createDirectories(server.global.resolve("commands"))
            server.connection = server.withConfigMount()
            Files.writeString(shared.resolve("review.md"), "Shared")
            server.config = JsonArray().apply { add(server.folder(server.global)) }
            val catalog = server.catalog()
            val before = checkNotNull(catalog.current())
            fun menu() = catalog.forMenu(checkNotNull(catalog.current()).key).keys
            assertEquals(setOf("review"), catalog.refresh(before)?.keys)
            assertEquals(setOf("review"), menu())
            server.requests.clear()
            path.editPreservingStamp(":  true", ": false")
            assertTrue(menu().isEmpty())
            assertNull(catalog.refresh(before))
            assertTrue(server.requests.isEmpty())
            val after = checkNotNull(catalog.current())
            assertNotEquals(before.key, after.key)
            assertNull(after.globalConfig)
            assertNull(after.read("review"))
        }
    }

    @Test
    fun sandboxApprovalRequiresBothLiveMountAndSavedSharingAndHonorsOriginalShadowing() {
        val root = temp.root.toPath().toRealPath()
        val cwd = Files.createDirectory(root.resolve("app"))
        val spec =
            SbxLaunchSpec.defaults(root.toString())
                .copy(
                    useSandbox = true,
                    workingDirectory = "./app",
                    openCodeVersion = SbxOpenCodeVersion.V2,
                    shareHostOpencodeConfig = true,
                )
        checkNotNull(SbxLaunchSpec.persist(spec))
        OpenCodeCommandTestServer(cwd).use { server ->
            server.backendId = "sbx:fixture"
            val shared = Files.createDirectories(server.global.resolve("commands"))
            Files.writeString(shared.resolve("review.md"), "Shared")
            server.config =
                JsonArray().apply {
                    add(server.folder(server.global))
                    add(server.folder(cwd.resolve(".opencode")))
                }
            val catalog = server.catalog(root)
            fun source() = checkNotNull(catalog.current()).read("review")?.source
            assertNull(source())
            server.connection =
                server.connection.copy(sandboxSharedConfig = server.global.toString())
            assertNull(source())
            server.connection = server.withConfigMount()
            assertEquals("Shared", source())
            server.connection = server.connection.copy(sandboxShadowedRoots = listOf(shared))
            assertNull(source())
            server.connection = server.connection.copy(sandboxShadowedRoots = listOf(cwd))
            assertNull(catalog.current())
            server.connection = server.connection.copy(sandboxShadowedRoots = emptyList())
            checkNotNull(SbxLaunchSpec.persist(spec.copy(shareHostOpencodeConfig = false)))
            assertNull(source())
            val legacy =
                server.connection.copy(
                    locationDirectory = null,
                    wireProtocol = OpenCodeWireProtocol.V1_18,
                    ownedHostDirectory = cwd.toString(),
                )
            fun workspace() =
                OpenCodeHostPaths.connectedWorkspace(server.backendId, legacy, root.toString())
            assertEquals(cwd, workspace()?.directory)
            val saved = checkNotNull(SbxLaunchSpec.persist(spec.copy(workingDirectory = "./")))
            assertNull(workspace())
            assertNull(catalog.current())
            val host = legacy.copy(ownedHostDirectory = root.toString())
            fun hostWorkspace() =
                OpenCodeHostPaths.connectedWorkspace(
                    OpenCodeServerBackend.NATIVE_ID,
                    host,
                    root.toString(),
                )
            assertNull(hostWorkspace())
            Files.writeString(saved, "invalid")
            assertNull(hostWorkspace())
            Files.delete(saved)
            assertEquals(root, hostWorkspace()?.directory)
            assertNull(workspace())
        }
    }
}
