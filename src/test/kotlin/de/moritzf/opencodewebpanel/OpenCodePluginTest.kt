package de.moritzf.opencodewebpanel

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ex.ConfigurableExtensionPointUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.wm.ToolWindow
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeRuntimeMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.features.OPEN_CODE_TOOL_WINDOW_ID
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleListener
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.SharedOpenCodeServerManager
import de.moritzf.opencodewebpanel.settings.OpenCodeProjectSettingsConfigurable
import de.moritzf.opencodewebpanel.settings.OpenCodeSettingsConfigurable
import de.moritzf.opencodewebpanel.toolWindow.OPEN_CODE_RESET_ZOOM_ACTION_ID
import de.moritzf.opencodewebpanel.toolWindow.OPEN_CODE_ZOOM_IN_ACTION_ID
import de.moritzf.opencodewebpanel.toolWindow.OPEN_CODE_ZOOM_OUT_ACTION_ID
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeWebToolWindowFactoryImpl
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class OpenCodePluginTest : BasePlatformTestCase() {

    fun testToolWindowFactoryIsAvailableDuringIndexing() {
        assertTrue(
            DumbAware::class.java.isAssignableFrom(OpenCodeWebToolWindowFactoryImpl::class.java),
        )
    }

    fun testToolWindowIdIsUniqueButTheStripeSaysOpenCode() {
        val pluginXml = javaClass.classLoader.getResource("META-INF/plugin.xml")!!.readText()
        val toolWindow = Regex("<toolWindow\\b[^>]*>").find(pluginXml)!!.value
        // Other OpenCode plugins register `OpenCode`; a duplicate id fails tool window setup.
        assertEquals(
            OPEN_CODE_TOOL_WINDOW_ID,
            Regex("""\bid="([^"]+)"""").find(toolWindow)!!.groupValues[1],
        )
        assertFalse(OPEN_CODE_TOOL_WINDOW_ID == "OpenCode")

        var stripeTitle: String? = null
        val stub =
            Proxy.newProxyInstance(
                ToolWindow::class.java.classLoader,
                arrayOf(ToolWindow::class.java),
            ) { _, method, args ->
                if (method.name == "setStripeTitle") stripeTitle = args!![0] as String
                null
            } as ToolWindow
        OpenCodeWebToolWindowFactoryImpl().init(stub)
        assertEquals("OpenCode", stripeTitle)
    }

    fun testExplainSelectionActionUsesEditorContextMenu() {
        val actionID = "OpenCodeWebPanel.ExplainSelection"
        val action = ActionManager.getInstance().getAction(actionID)
        assertNotNull(action)
        assertTrue(action is DumbAware)
        assertEquals("Explain Selection with OpenCode", action.templatePresentation.text)
        val pluginXml = javaClass.classLoader.getResource("META-INF/plugin.xml")!!.readText()
        val registration =
            Regex(
                    """<action id="OpenCodeWebPanel.ExplainSelection".*?</action>""",
                    RegexOption.DOT_MATCHES_ALL,
                )
                .find(pluginXml)!!
                .value
        assertTrue(registration.contains("group-id=\"EditorPopupMenu\""))
        assertTrue(
            registration.contains(
                "Ask OpenCode to explain the selection in the current project conversation without making changes",
            ),
        )
    }

    fun testExplainStackTraceActionUsesEditorAndConsoleContextMenus() {
        val actionID = "OpenCodeWebPanel.ExplainStackTrace"
        val action = ActionManager.getInstance().getAction(actionID)
        assertNotNull(action)
        assertTrue(action is DumbAware)
        assertEquals("Explain Stack Trace with OpenCode", action.templatePresentation.text)
        val pluginXml = javaClass.classLoader.getResource("META-INF/plugin.xml")!!.readText()
        val registration =
            Regex(
                    """<action id="OpenCodeWebPanel.ExplainStackTrace".*?</action>""",
                    RegexOption.DOT_MATCHES_ALL,
                )
                .find(pluginXml)!!
                .value
        assertTrue(registration.contains("group-id=\"EditorPopupMenu\""))
        assertTrue(registration.contains("group-id=\"ConsoleView.PopupMenu\""))
        assertTrue(
            registration.contains(
                "Ask OpenCode to explain the selected JVM trace or console exception at the caret in the current project conversation",
            ),
        )
    }

    fun testNativeBackendIdIsPrefixedAndDistinct() {
        val first = OpenCodeServerBackend.nativeBackendId("/tmp/project-a")
        val second = OpenCodeServerBackend.nativeBackendId("/tmp/project-b")
        assertTrue(OpenCodeServerBackend.isNative(OpenCodeServerBackend.NATIVE_ID))
        assertTrue(OpenCodeServerBackend.isNative(first))
        assertTrue(first.startsWith(OpenCodeServerBackend.NATIVE_ID_PREFIX))
        assertFalse(first == second)
        assertFalse(OpenCodeServerBackend.isNative("sbx:ide-ocwp-deadbeef"))
    }

    fun testOpenCodeServerBackendRegistryIsApplicationScoped() {
        assertSame(
            OpenCodeServerBackendRegistry.getInstance(),
            OpenCodeServerBackendRegistry.getInstance(),
        )
    }

    fun testHostRuntimeReturnsSeparateNativeBackendsPerDirectory() {
        val registry = OpenCodeServerBackendRegistry.getInstance()
        val first = registry.backendForCanonicalDirectory("/tmp/project-a")
        val second = registry.backendForCanonicalDirectory("/tmp/project-b")
        val same = registry.backendForCanonicalDirectory("/tmp/project-a")
        assertSame(first, same)
        assertNotSame(first, second)
        assertTrue(OpenCodeServerBackend.isNative(first.backendId))
        assertTrue(first.backendId.startsWith(OpenCodeServerBackend.NATIVE_ID_PREFIX))
        assertFalse(first.backendId == second.backendId)
        assertTrue(first.offersHostPortControls)
        assertSame(first, registry.backend(first.backendId))
        assertSame(second, registry.backend(second.backendId))
    }

    fun testSbxRuntimeReturnsSeparateBackendsPerDirectory() {
        val settings = OpenCodeSettingsState.getInstance()
        val previous = settings.runtimeMode
        settings.runtimeMode = OpenCodeRuntimeMode.DOCKER_SANDBOX.name
        try {
            val registry = OpenCodeServerBackendRegistry.getInstance()
            val first = registry.backendForCanonicalDirectory("/tmp/project-a")
            val second = registry.backendForCanonicalDirectory("/tmp/project-b")
            assertNotSame(first, second)
            assertFalse(first.backendId == second.backendId)
            assertTrue(first.offersHostPortControls)
            assertTrue(OpenCodeServerBackend.isNative(registry.nativeBackend().backendId))
            assertSame(first, registry.backend(first.backendId))
        } finally {
            settings.runtimeMode = previous
            OpenCodeServerBackendRegistry.getInstance().stopAllSbxBackends()
        }
    }

    fun testPluginDescriptorRegistersRightSidebarToolWindowAndSharedServerManager() {
        val pluginXml = javaClass.classLoader.getResource("META-INF/plugin.xml")!!.readText()

        assertTrue(pluginXml.contains("<id>de.moritzf.opencodewebpanel</id>"))
        assertTrue(pluginXml.contains("<name>OpenCode Web Panel</name>"))
        assertTrue(pluginXml.contains("<depends>com.intellij.modules.platform</depends>"))
        assertTrue(pluginXml.contains("<depends>com.intellij.modules.jcef</depends>"))
        assertTrue(pluginXml.contains("id=\"OpenCode Web Panel\""))
        assertTrue(pluginXml.contains("anchor=\"right\""))
        assertTrue(pluginXml.contains("icon=\"/icons/opencode.svg\""))
        assertTrue(
            pluginXml.contains(
                "factoryClass=\"de.moritzf.opencodewebpanel.toolWindow.OpenCodeWebToolWindowFactoryImpl\"",
            ),
        )
        assertTrue(pluginXml.contains("applicationService"))
        assertFalse(
            pluginXml.contains(
                "serviceImplementation=\"de.moritzf.opencodewebpanel.server.SharedOpenCodeServerManager\"",
            ),
        )
        assertTrue(
            pluginXml.contains(
                "serviceImplementation=\"de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry\"",
            ),
        )
        assertTrue(pluginXml.contains("applicationConfigurable"))
        assertTrue(
            pluginXml.contains(
                "instance=\"de.moritzf.opencodewebpanel.settings.OpenCodeSettingsConfigurable\"",
            ),
        )
        assertTrue(pluginXml.contains("projectConfigurable"))
        assertTrue(
            pluginXml.contains(
                "instance=\"de.moritzf.opencodewebpanel.settings.OpenCodeProjectSettingsConfigurable\"",
            ),
        )
        assertTrue(pluginXml.contains("notificationGroup"))
        assertTrue(pluginXml.contains("displayType=\"BALLOON\""))
        assertTrue(
            pluginXml.contains(
                "errorHandler implementation=\"com.intellij.diagnostic.JetBrainsMarketplaceErrorReportSubmitter\"",
            ),
        )
        assertFalse(pluginXml.contains("postStartupActivity"))
    }

    fun testSettingsConfigurableIsRegistered() {
        val pluginXml = javaClass.classLoader.getResource("META-INF/plugin.xml")!!.readText()

        assertTrue(pluginXml.contains("displayName=\"OpenCode Web Panel\""))
        assertEquals("OpenCode Web Panel", OpenCodeSettingsConfigurable().displayName)

        // The project page is a child of the application page. The descriptor supplies the tree
        // label before the class is instantiated, so the two spellings must match.
        val projectDisplayName = OpenCodeProjectSettingsConfigurable.PROJECT_SETTINGS_DISPLAY_NAME
        assertEquals("This Project", projectDisplayName)
        assertEquals(projectDisplayName, OpenCodeProjectSettingsConfigurable(project).displayName)
        assertTrue(
            pluginXml.contains(
                "parentId=\"${OpenCodeSettingsConfigurable.ID}\" nonDefaultProject=\"true\" " +
                    "displayName=\"$projectDisplayName\"",
            ),
        )
        // The pages link to each other through these ids.
        assertTrue(pluginXml.contains("id=\"${OpenCodeSettingsConfigurable.ID}\""))
        assertTrue(pluginXml.contains("id=\"${OpenCodeProjectSettingsConfigurable.ID}\""))
    }

    fun testProjectPageIsNestedUnderTheApplicationPageInTheSettingsTree() {
        fun ids(configurable: Configurable): List<String> =
            listOfNotNull((configurable as? SearchableConfigurable)?.id) +
                (configurable as? Configurable.Composite)?.configurables.orEmpty().flatMap(::ids)
        fun find(configurables: List<Configurable>, id: String): Configurable? =
            configurables.firstNotNullOfOrNull { candidate ->
                if ((candidate as? SearchableConfigurable)?.id == id) candidate
                else
                    find(
                        (candidate as? Configurable.Composite)?.configurables.orEmpty().toList(),
                        id,
                    )
            }
        val group = ConfigurableExtensionPointUtil.getConfigurableGroup(project, true)
        val application = find(group.configurables.toList(), OpenCodeSettingsConfigurable.ID)
        assertNotNull("application page in the tree", application)
        assertTrue(ids(application!!).contains(OpenCodeProjectSettingsConfigurable.ID))
    }

    fun testBrowserShortcutActionsAreRegisteredForKeymapCustomization() {
        val pluginXml = javaClass.classLoader.getResource("META-INF/plugin.xml")!!.readText()
        assertEquals(
            "Mac shortcut declarations must replace inherited Ctrl variants",
            17,
            Regex("""keymap="Mac OS X"[^>]*replace-all="true"""").findAll(pluginXml).count(),
        )
        val userAssigned =
            setOf(
                    "CommandPalette",
                    "FocusInput",
                    "FindInSession",
                    "ToggleShell",
                    "ChooseMcp",
                    "PreviousMessage",
                    "NextMessage",
                    "PreviousSession",
                    "NextSession",
                    "GoBack",
                    "GoForward",
                    "CloseSession",
                    "ToggleArchive",
                    "SelectProject",
                    "SelectWorktree",
                    "CycleLocation",
                    "ChooseBranch",
                )
                .map { "OpenCodeWebPanel.$it" }
        val actionIDs =
            OpenCodeBrowserCommand.entries.map { it.intellijActionID } +
                listOf(
                    OPEN_CODE_ZOOM_IN_ACTION_ID,
                    OPEN_CODE_ZOOM_OUT_ACTION_ID,
                    OPEN_CODE_RESET_ZOOM_ACTION_ID,
                )
        assertTrue(actionIDs.containsAll(userAssigned))

        actionIDs.forEach { actionID ->
            val action = ActionManager.getInstance().getAction(actionID)
            assertNotNull(actionID, action)
            assertEquals(actionID, actionID in userAssigned, action.shortcutSet.shortcuts.isEmpty())
        }

        // The IDE-side defaults for the newer commands avoid IntelliJ's own shortcuts. (The
        // legacy chords above intentionally share IDE actions; the panel resolves them by focus.)
        fun firstStroke(actionID: String, key: Int, mods: Int): Boolean =
            ActionManager.getInstance()
                .getAction(actionID)
                .shortcutSet
                .shortcuts
                .filterIsInstance<KeyboardShortcut>()
                .any {
                    it.firstKeyStroke.keyCode == key && it.firstKeyStroke.modifiers and mods == mods
                }
        val alt = InputEvent.ALT_DOWN_MASK
        val shift = InputEvent.SHIFT_DOWN_MASK
        val commandModifier =
            if (SystemInfo.isMac) InputEvent.META_DOWN_MASK else InputEvent.CTRL_DOWN_MASK
        val ideSideDefaults =
            listOf(
                Triple(
                    OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT.intellijActionID,
                    KeyEvent.VK_S,
                    alt or shift,
                ),
                Triple("OpenCodeWebPanel.ToggleReviewPanel", KeyEvent.VK_H, alt),
                Triple("OpenCodeWebPanel.JumpToMessage", KeyEvent.VK_I, alt),
                Triple("OpenCodeWebPanel.SearchSessions", KeyEvent.VK_1, alt),
                Triple("OpenCodeWebPanel.OpenFile", KeyEvent.VK_2, alt),
                Triple("OpenCodeWebPanel.OpenSettings", KeyEvent.VK_COMMA, alt),
            )
        ideSideDefaults.forEach { (actionID, key, extra) ->
            assertTrue(
                "$actionID uses Cmd/Ctrl+Alt(+Shift) to stay clear of IDE defaults",
                firstStroke(actionID, key, commandModifier or extra),
            )
        }
        // Chords IntelliJ already owns (verified against the live keymap). A shortcut action must
        // never take one of these as its default; the panel would shadow an IDE action. Matching is
        // exact: Cmd+Alt+, is a different chord from IntelliJ's Cmd+, .
        fun exactStroke(actionID: String, key: Int, mods: Int): Boolean =
            ActionManager.getInstance()
                .getAction(actionID)
                .shortcutSet
                .shortcuts
                .filterIsInstance<KeyboardShortcut>()
                .any { it.firstKeyStroke.keyCode == key && it.firstKeyStroke.modifiers == mods }
        val intellijOwned =
            listOf(
                KeyEvent.VK_A to InputEvent.SHIFT_DOWN_MASK, // Search Everywhere
                KeyEvent.VK_F to InputEvent.SHIFT_DOWN_MASK, // Find in Files
                KeyEvent.VK_R to InputEvent.SHIFT_DOWN_MASK, // Replace in Path
                KeyEvent.VK_P to 0, // Search Everywhere / parameter info
                KeyEvent.VK_COMMA to 0, // Settings
                KeyEvent.VK_J to 0, // Insert Live Template
                KeyEvent.VK_B to 0, // Go to Declaration
                KeyEvent.VK_E to InputEvent.SHIFT_DOWN_MASK, // Recent Locations
            )
        ideSideDefaults.forEach { (actionID, _, _) ->
            intellijOwned.forEach { (key, shift) ->
                val modifiers =
                    commandModifier or (if (shift != 0) InputEvent.SHIFT_DOWN_MASK else 0)
                assertFalse(
                    "$actionID must not take IntelliJ's own keyboard shortcut",
                    exactStroke(actionID, key, modifiers),
                )
            }
        }

        val expectedModifier =
            if (SystemInfo.isMac) InputEvent.META_DOWN_MASK else InputEvent.CTRL_DOWN_MASK
        val newSessionShortcuts =
            ActionManager.getInstance()
                .getAction(OpenCodeBrowserCommand.NEW_SESSION.intellijActionID)
                .shortcutSet
                .shortcuts
                .filterIsInstance<KeyboardShortcut>()
        assertTrue(
            newSessionShortcuts.any {
                it.firstKeyStroke.keyCode == KeyEvent.VK_T &&
                    it.firstKeyStroke.modifiers and expectedModifier != 0
            },
        )
        assertTrue(
            newSessionShortcuts.any {
                it.firstKeyStroke.keyCode == KeyEvent.VK_N &&
                    it.firstKeyStroke.modifiers and expectedModifier != 0
            },
        )
        val chooseModelShortcuts =
            ActionManager.getInstance()
                .getAction(OpenCodeBrowserCommand.CHOOSE_MODEL.intellijActionID)
                .shortcutSet
                .shortcuts
                .filterIsInstance<KeyboardShortcut>()
        assertTrue(
            chooseModelShortcuts.any {
                it.firstKeyStroke.keyCode == KeyEvent.VK_QUOTE &&
                    it.firstKeyStroke.modifiers and expectedModifier != 0
            },
        )
        assertTrue(
            chooseModelShortcuts.any {
                it.firstKeyStroke.keyCode == KeyEvent.VK_NUMBER_SIGN &&
                    it.firstKeyStroke.modifiers and expectedModifier != 0 &&
                    it.firstKeyStroke.modifiers and InputEvent.SHIFT_DOWN_MASK != 0
            },
        )
        val cycleAgentReverseShortcuts =
            ActionManager.getInstance()
                .getAction(OpenCodeBrowserCommand.CYCLE_AGENT_REVERSE.intellijActionID)
                .shortcutSet
                .shortcuts
                .filterIsInstance<KeyboardShortcut>()
        assertTrue(
            cycleAgentReverseShortcuts.any {
                it.firstKeyStroke.keyCode == KeyEvent.VK_PERIOD &&
                    it.firstKeyStroke.modifiers and expectedModifier != 0 &&
                    it.firstKeyStroke.modifiers and InputEvent.SHIFT_DOWN_MASK != 0
            },
        )
        val zoomInShortcuts =
            ActionManager.getInstance()
                .getAction(OPEN_CODE_ZOOM_IN_ACTION_ID)
                .shortcutSet
                .shortcuts
                .filterIsInstance<KeyboardShortcut>()
        assertTrue(
            zoomInShortcuts.any {
                it.firstKeyStroke.keyCode == KeyEvent.VK_PLUS &&
                    it.firstKeyStroke.modifiers and expectedModifier != 0
            },
        )
    }

    fun testSharedServerManagerStopsServerAndClearsLifecycleState() {
        val service = nativeManager()
        val process = RecordingProcess()
        val future = RecordingFuture()
        service.installTestServerState(
            process = process,
            url = "http://127.0.0.1:60482",
            password = "secret-password",
            checkFuture = future,
        )
        service.setServerRunning(true)
        val connection = service.getConnection()!!

        service.awaitStop()

        assertTrue(process.destroyed)
        assertTrue(future.cancelled)
        assertFalse(service.isServerRunning())
        de.moritzf.opencodewebpanel.server.assertStoppedBackend(
            service,
            "http://127.0.0.1:60482",
            "secret-password",
        )
        assertEquals("http://127.0.0.1:60482", connection.url)
        assertEquals("secret-password", connection.password)
        assertNull(service.getServerProcess())
        assertNotNull(service.getBrowserAuth())
    }

    fun testStopCannotBeOvertakenByReservedHealthRestartPublication() {
        val service = nativeManager()
        // Hold the worker so the reservation can publish but never spawn a real CLI.
        val releaseCleanup = CountDownLatch(1)
        service.stopServer { check(releaseCleanup.await(10, TimeUnit.SECONDS)) }
        val url = "http://127.0.0.1:60482"
        service.installTestServerState(url = url, password = "secret-password")
        service.setServerRunning(true)
        val target = checkNotNull(service.getConnection())
        val restartingPublished = CountDownLatch(1)
        val releasePublication = CountDownLatch(1)
        val connection = ApplicationManager.getApplication().messageBus.connect(testRootDisposable)
        connection.subscribe(
            OpenCodeServerLifecycleListener.TOPIC,
            object : OpenCodeServerLifecycleListener {
                override fun stateChanged(state: OpenCodeServerLifecycleState, backendId: String) {
                    if (state != OpenCodeServerLifecycleState.RESTARTING) return
                    restartingPublished.countDown()
                    assertTrue(releasePublication.await(5, TimeUnit.SECONDS))
                }
            },
        )
        val executor = Executors.newFixedThreadPool(2)
        try {
            val reserve = executor.submit<Boolean> { service.restartUnresponsiveServer(target) }
            assertTrue(restartingPublished.await(5, TimeUnit.SECONDS))
            val stop = executor.submit { service.stopServer() }
            assertFalse(
                "stop must wait until restart publication leaves the manager lock",
                stop.isDone,
            )
            releasePublication.countDown()
            assertTrue(reserve.get(5, TimeUnit.SECONDS))
            stop.get(5, TimeUnit.SECONDS)
            assertEquals(OpenCodeServerLifecycleState.STOPPED, service.getLifecycleState())
            releaseCleanup.countDown()
            service.awaitStop()
            assertFalse(service.restartUnresponsiveServer(target))
        } finally {
            releasePublication.countDown()
            releaseCleanup.countDown()
            executor.shutdownNow()
        }
    }

    fun testStopSubscriberCannotOvertakePendingProcessCleanup() {
        val service = nativeManager()
        val process = RecordingProcess()
        service.installTestServerState(process = process)
        service.setServerRunning(true)
        val stopped = CompletableFuture<Boolean>()
        ApplicationManager.getApplication()
            .messageBus
            .connect(testRootDisposable)
            .subscribe(
                OpenCodeServerLifecycleListener.TOPIC,
                object : OpenCodeServerLifecycleListener {
                    override fun stateChanged(
                        state: OpenCodeServerLifecycleState,
                        backendId: String,
                    ) {
                        if (
                            backendId == service.backendId &&
                                state == OpenCodeServerLifecycleState.STOPPED
                        ) {
                            service.stopServer { stopped.complete(process.destroyed) }
                        }
                    }
                },
            )
        service.stopServer()
        assertTrue(
            "A subsequent stop ran before the original process exited",
            stopped.get(5, TimeUnit.SECONDS),
        )
    }

    fun testFastStopCompletesOnlyAfterSynchronousSubscribersReturn() {
        val service = nativeManager()
        service.setServerRunning(true)
        val completed = CountDownLatch(1)
        val publishing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bus = ApplicationManager.getApplication().messageBus.connect(testRootDisposable)
        bus.subscribe(
            OpenCodeServerLifecycleListener.TOPIC,
            object : OpenCodeServerLifecycleListener {
                override fun stateChanged(state: OpenCodeServerLifecycleState, backendId: String) {
                    if (
                        backendId != service.backendId ||
                            state != OpenCodeServerLifecycleState.STOPPED
                    )
                        return
                    publishing.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                }
            },
        )
        val stop =
            ApplicationManager.getApplication().executeOnPooledThread {
                service.stopServer(completed::countDown)
            }
        try {
            assertTrue(publishing.await(5, TimeUnit.SECONDS))
            assertFalse(
                "Stop completed during STOPPED publication",
                completed.await(200, TimeUnit.MILLISECONDS),
            )
        } finally {
            release.countDown()
            stop.get(5, TimeUnit.SECONDS)
        }
        assertTrue(completed.await(5, TimeUnit.SECONDS))
    }

    fun testSharedServerManagerForceKillsStubbornServerProcess() {
        val service = nativeManager()
        val process = StubbornProcess()
        service.installTestServerState(
            process = process,
            url = "http://127.0.0.1:60482",
            password = "secret-password",
        )
        service.setServerRunning(true)

        service.awaitStop()

        assertTrue(process.destroyed)
        assertTrue(process.forceDestroyed)
        assertFalse(process.isAlive)
        assertNull(service.getServerProcess())
    }

    fun testSharedServerManagerTracksManualRunningLifecycleState() {
        val service = nativeManager()

        service.stopServer()
        assertEquals(OpenCodeServerLifecycleState.STOPPED, service.getLifecycleState())

        service.setServerRunning(true)
        assertEquals(OpenCodeServerLifecycleState.RUNNING, service.getLifecycleState())

        service.setServerRunning(false)
        assertEquals(OpenCodeServerLifecycleState.STOPPED, service.getLifecycleState())
    }

    fun testServerReadyForAuthWhenUrlAndPasswordPresentEvenIfLauncherDead() {
        val service = nativeManager()
        val process = RecordingProcess()
        process.destroy()
        assertFalse(process.isAlive)

        service.installTestServerState(
            process = process,
            url = "http://127.0.0.1:60482",
            password = "secret-password",
        )
        service.setServerRunning(true)

        assertNotNull(service.getBrowserAuth())
        assertFalse(service.getServerProcess()?.isAlive == true)
    }

    fun testServerNotReadyForAuthWithoutCredentials() {
        val service =
            OpenCodeServerBackendRegistry.getInstance()
                .backendForCanonicalDirectory("/tmp/opencode-plugin-test-no-auth")
                as SharedOpenCodeServerManager
        assertNull(service.getBrowserAuth())
    }

    override fun tearDown() {
        try {
            OpenCodeServerBackendRegistry.getInstance().stopAllNativeBackends()
        } finally {
            super.tearDown()
        }
    }

    private fun nativeManager(): SharedOpenCodeServerManager {
        return OpenCodeServerBackendRegistry.getInstance()
            .backendForCanonicalDirectory("/tmp/opencode-plugin-test")
            as SharedOpenCodeServerManager
    }

    private fun SharedOpenCodeServerManager.awaitStop() {
        val stopped = CountDownLatch(1)
        stopServer(stopped::countDown)
        assertTrue("Server cleanup did not complete", stopped.await(5, TimeUnit.SECONDS))
    }

    private class RecordingProcess : Process() {
        var destroyed = false
            private set

        private var alive = true

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int {
            alive = false
            return 0
        }

        override fun exitValue(): Int {
            if (alive) throw IllegalThreadStateException("Process is still alive")
            return 0
        }

        override fun destroy() {
            destroyed = true
            alive = false
        }

        override fun isAlive(): Boolean = alive
    }

    private class StubbornProcess : Process() {
        var destroyed = false
            private set

        var forceDestroyed = false
            private set

        private var alive = true

        override fun getOutputStream(): OutputStream = ByteArrayOutputStream()

        override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))

        override fun waitFor(): Int {
            alive = false
            return 0
        }

        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            return !alive
        }

        override fun exitValue(): Int {
            if (alive) throw IllegalThreadStateException("Process is still alive")
            return 0
        }

        override fun destroy() {
            destroyed = true
        }

        override fun destroyForcibly(): Process {
            forceDestroyed = true
            alive = false
            return this
        }

        override fun isAlive(): Boolean = alive
    }

    private class RecordingFuture : ScheduledFuture<Unit> {
        var cancelled = false
            private set

        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            cancelled = true
            return true
        }

        override fun isCancelled(): Boolean = cancelled

        override fun isDone(): Boolean = cancelled

        override fun get(): Unit = Unit

        override fun get(timeout: Long, unit: TimeUnit): Unit = Unit

        override fun getDelay(unit: TimeUnit): Long = 0

        override fun compareTo(other: java.util.concurrent.Delayed): Int = 0
    }
}
