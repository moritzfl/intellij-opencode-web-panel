package de.moritzf.opencodewebpanel.server

import com.intellij.mock.MockProject
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeRestartServerAction
import java.io.IOException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeProjectRuntimeTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()

    @Before
    fun useExplicitHost() {
        ApplicationManager.getApplication()
            .replaceService(
                OpenCodeSettingsState::class.java,
                OpenCodeSettingsState().apply { useSharedService = false },
                disposable.disposable,
            )
    }

    @Test
    fun concurrentStartsShareOneProbeAndRespectALaterOverrideAndProjectClose() {
        val settings = OpenCodeSettingsState.getInstance()
        settings.useSharedService = null
        val probes = AtomicInteger()
        val release = CountDownLatch(1)
        val root = temp.root.toPath()
        val discovery =
            OpenCodeSharedServiceDiscovery(
                root.resolve("state"),
                root.resolve("config"),
                installedVersion = {
                    probes.incrementAndGet()
                    check(release.await(10, TimeUnit.SECONDS))
                    "2.5.1"
                },
            )
        val registry = OpenCodeServerBackendRegistry(OpenCodeSharedServiceConnection(discovery))
        val app = ApplicationManager.getApplication()
        app.replaceService(
            OpenCodeServerBackendRegistry::class.java,
            registry,
            disposable.disposable,
        )
        val calls = mutableListOf<String>()
        val started = CountDownLatch(1)
        val closing = project()
        try {
            app.invokeAndWait {
                OpenCodeProjectRuntime(closing) { backend { calls += "closed" } }.restart()
                OpenCodeProjectRuntime(project()) {
                        backend {
                            calls += if (registry.usesSharedService()) "shared" else "dedicated"
                            started.countDown()
                        }
                    }
                    .restart()
                assertTrue(calls.isEmpty())
                Disposer.dispose(closing)
                settings.useSharedService = false
                registry.hostSelectionApplied()
            }
            release.countDown()
            assertTrue(started.await(10, TimeUnit.SECONDS))
            app.invokeAndWait { assertEquals(listOf("dedicated"), calls) }
            assertEquals(1, probes.get())
        } finally {
            release.countDown()
            registry.dispose()
        }
    }

    @Test
    fun manualStartWaitsForAutomaticHostSelectionBeforeBindingThePanel() {
        assertManualStart()
    }

    @Test
    fun manualStartWithoutAPanelConnectsToTheResolvedService() {
        assertManualStart(panel = false)
    }

    @Test
    fun manualStartKeepsTheDedicatedHostForOlderInstallations() {
        assertManualStart(shared = false)
    }

    @Test
    fun manualStartDoesNotFollowAProjectChangeDuringAutomaticSelection() {
        assertManualStart(changed = true)
    }

    private fun assertManualStart(
        panel: Boolean = true,
        shared: Boolean = true,
        changed: Boolean = false,
    ) {
        val app = ApplicationManager.getApplication()
        val settings = OpenCodeSettingsState.getInstance()
        settings.useSharedService = null
        val root = temp.root.toPath().toRealPath()
        val project = project()
        val state = OpenCodeProjectSettingsState.getInstance(project)
        state.openCodeProjectDirectory = temp.newFolder("initial").canonicalPath
        val probes = AtomicInteger()
        val discovery =
            OpenCodeSharedServiceDiscovery(
                root.resolve("state"),
                root.resolve("config"),
                installedVersion = {
                    check(!app.isDispatchThread)
                    probes.incrementAndGet()
                    if (changed) state.openCodeProjectDirectory = root.toString()
                    if (shared) "2.5.1" else "1.19.6"
                },
            )
        val registry = OpenCodeServerBackendRegistry(OpenCodeSharedServiceConnection(discovery))
        app.replaceService(
            OpenCodeServerBackendRegistry::class.java,
            registry,
            disposable.disposable,
        )
        val runtime = OpenCodeProjectRuntime(project)
        project.registerService(OpenCodeProjectRuntime::class.java, runtime)
        val restarts = mutableListOf<OpenCodeServerBackend?>()
        if (panel)
            runtime.bindPanelRestart(disposable.disposable) {
                restarts += it
                true
            }
        try {
            val action = OpenCodeRestartServerAction()
            val event =
                AnActionEvent.createEvent(
                    action,
                    SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, project),
                    null,
                    ActionPlaces.UNKNOWN,
                    ActionUiKind.NONE,
                    null,
                )
            action.update(event)
            assertEquals(0, probes.get())
            app.invokeAndWait { action.actionPerformed(event) }
            assertEquals(1, probes.get())
            assertEquals(shared, registry.usesSharedService())
            val selected = registry.backendFor(project)
            when {
                changed -> assertTrue(restarts.isEmpty())
                panel -> assertSame(selected, restarts.single())
                else -> {
                    // The isolated registration is absent. Manual Connect must try it once.
                    assertTrue(selected is OpenCodeSharedServiceBackend)
                    assertTrue(selected.getServerGeneration() > 0)
                }
            }
        } finally {
            registry.dispose()
        }
    }

    @Test
    fun concurrentPanelOpensRecheckAutomaticStartupAndEachProjectsRuntime() {
        val settings = OpenCodeSettingsState.getInstance()
        settings.useSharedService = true
        for ((optOut, sandboxCount) in listOf(false to 0, true to 0, false to 1, false to 2)) {
            val root = temp.newFolder().toPath().toRealPath()
            settings.autoStartSharedService = true
            val launches = AtomicInteger()
            val probing = CountDownLatch(1)
            val resume = CountDownLatch(1)
            val discovery =
                OpenCodeSharedServiceDiscovery(
                    root.resolve("state"),
                    root.resolve("config"),
                    {
                        probing.countDown()
                        check(resume.await(10, TimeUnit.SECONDS))
                        "2.0.17"
                    },
                ) {
                    launches.incrementAndGet()
                    throw IOException("Fixture: unavailable executable")
                }
            val connection = OpenCodeSharedServiceConnection(discovery)
            val failed = CountDownLatch(2)
            fun open(name: String): OpenCodeSharedServiceBackend {
                val project = project()
                project.registerService(
                    OpenCodeProjectRuntime::class.java,
                    OpenCodeProjectRuntime(project),
                )
                val backend =
                    OpenCodeSharedServiceBackend(
                        Files.createDirectory(root.resolve(name)).toString(),
                        connection,
                    )
                backend.ensureStarted(project, null, onStarted = {}, onFailed = failed::countDown)
                return backend
            }
            try {
                val first = open("first")
                assertTrue(probing.await(10, TimeUnit.SECONDS))
                val second = open("second")
                settings.autoStartSharedService = !optOut
                listOf("first", "second").take(sandboxCount).forEach {
                    writeStampedSpec(root.resolve(it).toString(), "useSandbox: true")
                }
                resume.countDown()
                assertTrue(failed.await(10, TimeUnit.SECONDS))
                assertTrue(first.canStartService && second.canStartService)
                assertEquals(if (optOut || sandboxCount == 2) 0 else 1, launches.get())
            } finally {
                resume.countDown()
                connection.dispose()
            }
        }
    }

    @Test
    fun aReadOnlyBindingCannotInheritAnotherPanelsServiceStart() {
        val settings = OpenCodeSettingsState.getInstance()
        settings.useSharedService = true
        settings.autoStartSharedService = false
        val root = temp.newFolder().toPath().toRealPath()
        val launches = AtomicInteger()
        val probing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val connection =
            OpenCodeSharedServiceConnection(
                OpenCodeSharedServiceDiscovery(
                    root.resolve("state"),
                    root.resolve("config"),
                    {
                        probing.countDown()
                        check(resume.await(10, TimeUnit.SECONDS))
                        "2.0.17"
                    },
                ) {
                    launches.incrementAndGet()
                    throw IOException("Fixture: unavailable executable")
                },
            )
        val backend = OpenCodeSharedServiceBackend(root.toString(), connection)
        val requester = project()
        val observer = project()
        val failed = CountDownLatch(1)
        try {
            connection.attach(
                backend,
                requester,
                null,
                reconnect = false,
                start = OpenCodeSharedServiceConnection.Start.MANUAL,
            )
            assertTrue(probing.await(10, TimeUnit.SECONDS))
            connection.attach(
                backend,
                observer,
                OpenCodeStartCallback(
                    { true },
                    { error("Unexpected connection") },
                    failed::countDown,
                ),
                reconnect = false,
                start = null,
            )
            connection.detach(backend, requester)
            resume.countDown()
            assertTrue(failed.await(10, TimeUnit.SECONDS))
            assertTrue(backend.canStartService)
            assertEquals(0, launches.get())
        } finally {
            resume.countDown()
            connection.dispose()
        }
    }

    @Test
    fun absentPanelUsesCurrentBackendAndConfiguredDirectory() {
        val project = project()
        val calls = mutableListOf<String>()
        var active: (() -> Boolean)? = null
        fun backend(name: String) = backend { args ->
            assertSame(project, args[0])
            assertEquals("/configured/project", args[1])
            @Suppress("UNCHECKED_CAST")
            active = args[2] as () -> Boolean
            calls += name
        }
        var selected = backend("native")
        val runtime = OpenCodeProjectRuntime(project) { selected }
        runtime.restart()
        selected = backend("sandbox")
        runtime.restart()
        assertEquals(listOf("native", "sandbox"), calls)
        val callback = requireNotNull(active)
        assertTrue(callback())
        Disposer.dispose(project)
        assertFalse(callback())
        runtime.restart()
        assertEquals(2, calls.size)
    }

    @Test
    fun aDelayedRestartCannotFollowABackendSwitchWithOrWithoutAPanel() {
        val requested = backend { error("Previous backend restarted") }
        val replacement = backend { error("Replacement backend restarted") }
        var current = replacement
        val runtime = OpenCodeProjectRuntime(project()) { current }
        runtime.restart(requested)
        var restarts = 0
        runtime.bindPanelRestart(disposable.disposable) {
            assertSame(requested, it)
            restarts++
            true
        }
        runtime.restart(requested)
        assertEquals(0, restarts)
        current = requested
        runtime.restart(requested)
        assertEquals(1, restarts)
    }

    @Test
    fun missingOrDisposedPanelFallsBackButSupersededOwnerCannotUnbindCurrentPanel() {
        val calls = mutableListOf<String>()
        val runtime = OpenCodeProjectRuntime(project()) { backend { calls += "backend" } }
        val old = Disposer.newDisposable().also { Disposer.register(disposable.disposable, it) }
        val current = Disposer.newDisposable().also { Disposer.register(disposable.disposable, it) }
        runtime.bindPanelRestart(old) {
            calls += "old"
            true
        }
        runtime.bindPanelRestart(current) {
            calls += "current"
            true
        }
        Disposer.dispose(old)
        runtime.restart()
        assertEquals(listOf("current"), calls)
        Disposer.dispose(current)
        runtime.restart()
        assertEquals(listOf("current", "backend"), calls)
        runtime.bindPanelRestart(disposable.disposable) { false }
        runtime.restart()
        assertEquals(listOf("current", "backend", "backend"), calls)
    }

    private fun project(): MockProject =
        MockProject(null, disposable.disposable).apply {
            registerService(
                OpenCodeProjectSettingsState::class.java,
                OpenCodeProjectSettingsState().apply {
                    portImportedFromApplication = true
                    projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
                    openCodeProjectDirectory = "/configured/project"
                },
            )
        }

    private fun backend(onRestart: (Array<out Any?>) -> Unit): OpenCodeServerBackend =
        Proxy.newProxyInstance(
            OpenCodeServerBackend::class.java.classLoader,
            arrayOf(OpenCodeServerBackend::class.java),
        ) { _, method, args ->
            check(method.name == "restartServer") { "Unexpected backend call: $method" }
            onRestart(args)
            null
        } as OpenCodeServerBackend
}
