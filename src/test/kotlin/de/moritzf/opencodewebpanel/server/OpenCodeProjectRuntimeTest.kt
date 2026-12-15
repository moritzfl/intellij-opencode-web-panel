package de.moritzf.opencodewebpanel.server

import com.intellij.mock.MockProject
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.io.IOException
import java.lang.reflect.Proxy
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
    fun concurrentPanelOpensShareOneLaunchAndRecheckOptOutBeforeLaunching() {
        val settings = OpenCodeSettingsState.getInstance()
        settings.useSharedService = true
        val root = temp.root.toPath()
        for (optOut in listOf(false, true)) {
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
                    OpenCodeSharedServiceBackend(root.resolve(name).toString(), connection)
                backend.ensureStarted(project, null, onStarted = {}, onFailed = failed::countDown)
                return backend
            }
            try {
                val first = open("first")
                assertTrue(probing.await(10, TimeUnit.SECONDS))
                val second = open("second")
                settings.autoStartSharedService = !optOut
                resume.countDown()
                assertTrue(failed.await(10, TimeUnit.SECONDS))
                assertTrue(first.canStartService && second.canStartService)
                assertEquals(if (optOut) 0 else 1, launches.get())
            } finally {
                resume.countDown()
                connection.dispose()
            }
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
