package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.ide.AppLifecycleListener
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.ide.ui.LafManager
import com.intellij.ide.ui.LafManagerListener
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.IdeFrame
import com.intellij.ui.BadgeIconSupplier
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.util.Alarm
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.components.BorderLayoutPanel
import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserScriptScheduler
import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserSnippets
import de.moritzf.opencodewebpanel.browser.OpenCodeDocumentStartInjector
import de.moritzf.opencodewebpanel.browser.OpenCodeJsQuery
import de.moritzf.opencodewebpanel.browser.OpenCodeSplitAddress
import de.moritzf.opencodewebpanel.browser.createOpenCodeBrowserBeforeReplacement
import de.moritzf.opencodewebpanel.browser.isSplitBrowser
import de.moritzf.opencodewebpanel.browser.reloadForRecovery
import de.moritzf.opencodewebpanel.browser.shared.DRAFT_ACK_TIMEOUT_MILLIS
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeFrontend
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSendResult
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeRestartScope
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsListener
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeUiSetting
import de.moritzf.opencodewebpanel.features.OpenCodeAgentStatusState
import de.moritzf.opencodewebpanel.features.OpenCodeAgentStatusTracker
import de.moritzf.opencodewebpanel.features.OpenCodeCefFileDialogHandler
import de.moritzf.opencodewebpanel.features.OpenCodeChatInputService
import de.moritzf.opencodewebpanel.features.OpenCodeCustomCommandRequest
import de.moritzf.opencodewebpanel.features.OpenCodeCustomCommandService
import de.moritzf.opencodewebpanel.features.OpenCodeDiffNavigation
import de.moritzf.opencodewebpanel.features.OpenCodeDirectPromptRequest
import de.moritzf.opencodewebpanel.features.OpenCodeDisplayedSession
import de.moritzf.opencodewebpanel.features.OpenCodeFileDropHandler
import de.moritzf.opencodewebpanel.features.OpenCodeIdeNavigation
import de.moritzf.opencodewebpanel.features.OpenCodeInterruptedSessionRecovery
import de.moritzf.opencodewebpanel.features.OpenCodeLocalStorageBridge
import de.moritzf.opencodewebpanel.features.OpenCodeNavigationMiss
import de.moritzf.opencodewebpanel.features.OpenCodeNavigationMissLog
import de.moritzf.opencodewebpanel.features.OpenCodeNavigationRequests
import de.moritzf.opencodewebpanel.features.OpenCodePermissionAutoResponder
import de.moritzf.opencodewebpanel.features.OpenCodeProjectFile
import de.moritzf.opencodewebpanel.features.OpenCodePromptTarget
import de.moritzf.opencodewebpanel.features.OpenCodePromptTargetSnapshot
import de.moritzf.opencodewebpanel.features.OpenCodeReleaseUpdates
import de.moritzf.opencodewebpanel.features.OpenCodeSystemNotifications
import de.moritzf.opencodewebpanel.features.OpenCodeWorkspaceRefreshCoordinator
import de.moritzf.opencodewebpanel.features.draftDestination
import de.moritzf.opencodewebpanel.features.isCurrentOpenCodeWorkspace
import de.moritzf.opencodewebpanel.features.notifyOpenCodeCustomCommand
import de.moritzf.opencodewebpanel.features.notifyOpenCodeDirectPrompt
import de.moritzf.opencodewebpanel.features.resolveOpenCodePromptTarget
import de.moritzf.opencodewebpanel.features.verifiedDraftDirectory
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEventListener
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeLifecycleStripModel
import de.moritzf.opencodewebpanel.server.OpenCodeNavigationAnalysisResult
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeRecoveryNotice
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleListener
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionAccess
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeSessionPromptResult
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceBackend
import de.moritzf.opencodewebpanel.server.OpenCodeSuspendResume
import de.moritzf.opencodewebpanel.server.OpenCodeSuspendResumeListener
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.SbxConflictResolution
import de.moritzf.opencodewebpanel.server.SbxFailureKind
import de.moritzf.opencodewebpanel.server.SbxOpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.SbxOpenCodeVersion
import de.moritzf.opencodewebpanel.server.isSuccessfulOpenCodeDocumentLoad
import de.moritzf.opencodewebpanel.server.manualStartState
import de.moritzf.opencodewebpanel.server.parkedEmbeddedCenterCard
import de.moritzf.opencodewebpanel.server.shouldApplyPublishedLifecycleState
import de.moritzf.opencodewebpanel.server.shouldHideEmbeddedPage
import de.moritzf.opencodewebpanel.server.shouldShowPageOpeningStatus
import de.moritzf.opencodewebpanel.server.shouldShowStartupError
import de.moritzf.opencodewebpanel.server.shouldTickLifecycleStrip
import de.moritzf.opencodewebpanel.server.visibleRecoveryNotice
import de.moritzf.opencodewebpanel.settings.OpenCodeSettingsConfigurable
import de.moritzf.opencodewebpanel.settings.OpenCodeSettingsTab
import de.moritzf.opencodewebpanel.settings.requestOpenCodeSandboxAction
import de.moritzf.opencodewebpanel.ui.confirmDiscardForeignSandbox
import de.moritzf.opencodewebpanel.ui.confirmOpenCodeSandboxExposure
import de.moritzf.opencodewebpanel.ui.confirmOpenCodeSandboxReset
import de.moritzf.opencodewebpanel.ui.sandboxSessionRetentionSummary
import java.awt.CardLayout
import java.awt.Color
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import javax.swing.BorderFactory
import javax.swing.JComponent
import javax.swing.JPanel
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefDisplayHandlerAdapter
import org.cef.handler.CefLoadHandler
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.network.CefRequest

internal class OpenCodeWebToolWindowContent(private val host: OpenCodePanelController) :
    OpenCodePanel {

    private companion object {
        private const val BROWSER_CARD = "browser"
        private const val ERROR_CARD = "error"
        private const val IDLE_CARD = "idle"
        private const val PAGE_LOAD_WATCHDOG_MILLIS =
            OpenCodePageLoadWatchdog.DEFAULT_TIMEOUT_MILLIS
        private const val DOCUMENT_START_INSTALL_TIMEOUT_MILLIS =
            OpenCodePageLoadWatchdog.DOCUMENT_START_INSTALL_TIMEOUT_MILLIS

        private val LOCATION_RETRY_DELAYS = intArrayOf(0, 1_000, 3_000)
        private const val VIEWPORT_RASTER_NUDGE_RETRY_MILLIS = 500

        @Volatile private var applicationClosing = false

        /**
         * Application-wide: JCEF is shared, so a callback-channel failure in one panel is a
         * property of the CEF server, not of a single project's tool window.
         */
        @Volatile private var lastCallbackRecoveryAtMillis = 0L

        /**
         * One notification per IDE session, application-wide: Chromium caches the entered
         * credentials for the lifetime of the shared JCEF process, so after the first sign-in later
         * DevTools windows (from any project) no longer prompt.
         */
        @Volatile private var devToolsCredentialsNotified = false
    }

    private val project = host.project
    private val browser = JBCefBrowser()
    private val lifecycleStatusPanel =
        OpenCodeLifecycleStatusPanel(
            onViewLog = {
                openOpenCodeServerLogInEditor(project, serverManager::getCurrentServerLogFile)
            },
            onCancel = { serverManager.stopServer() },
        )
    @Suppress("UnstableApiUsage")
    private val stripTickAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    private var lastPanelRecovery: OpenCodeRecoveryNotice? = null
    private val startupErrorPanel =
        OpenCodeStartupErrorPanel(project, onRetry = ::restartOpenCodeServer)
    private val centerCardLayout = CardLayout()
    private val idleCard = OpenCodeIdleCard(::restartOpenCodeServer)
    private val centerCardPanel =
        JPanel(centerCardLayout).apply {
            add(browser.component, BROWSER_CARD)
            add(startupErrorPanel.component, ERROR_CARD)
            add(idleCard.component, IDLE_CARD)
        }
    private val contentPanel =
        BorderLayoutPanel().apply {
            addToTop(lifecycleStatusPanel.component)
            addToCenter(centerCardPanel)
        }
    private lateinit var openFileLinkQuery: OpenCodeJsQuery
    private lateinit var openCodeReferenceQuery: OpenCodeJsQuery
    private lateinit var openCodeLocalStorageQuery: OpenCodeJsQuery
    private lateinit var alertPreferencesQuery: OpenCodeJsQuery
    private lateinit var autoAcceptStateQuery: OpenCodeJsQuery
    private lateinit var openExternalLinkQuery: OpenCodeJsQuery
    private lateinit var browserCursorQuery: OpenCodeJsQuery
    private lateinit var openDiffQuery: OpenCodeJsQuery
    private lateinit var chunkLoadErrorQuery: OpenCodeJsQuery
    private lateinit var chatInputResultQuery: OpenCodeJsQuery
    private lateinit var rendererHeartbeatQuery: OpenCodeJsQuery
    @Volatile private var pageChannelsAttached = false
    private val browserCursorEpoch = AtomicLong()
    private val serverManager = OpenCodeServerBackendRegistry.getInstance().backendFor(project)
    private var startingNavigationAnalysis = false
    private val explanationGeneration = AtomicLong()
    @Volatile private var explanationInFlight = false
    private val customCommandGeneration = AtomicLong()
    @Volatile private var customCommandInFlight = false
    private val pageLifecycle =
        OpenCodePageLifecycle(
            onReadinessChanged = {
                // Load and stream callbacks can arrive on CEF threads and outlive their document.
                ApplicationManager.getApplication().invokeLater {
                    if (!isContentDisposed() && host.isCurrent(this))
                        host.refreshPromptAvailability()
                }
            },
        )
    private val splitAddress =
        if (browser.cefBrowser.isSplitBrowser())
            OpenCodeSplitAddress(browser) { document, sequence, url ->
                browserAddressChanged(document, url, sequence)
            }
        else null
    private val navigationRequests =
        OpenCodeNavigationRequests(
            ::currentPageUrl,
            serverManager::getConnection,
            { pageLifecycle.browserRevision },
            { project.isDisposed || isContentDisposed() },
            ::loadDisplayedSession,
            { if (serverManager.ownsProcess) serverManager.getBrowserAuth() else null },
        )
    private val ideNavigation =
        OpenCodeIdeNavigation(
            project,
            navigationRequests,
            serverManager,
            ::openCodeProjectDirectory,
            ::openCodeServerDirectory,
            ::isContentDisposed,
        )
    private val diffNavigation =
        OpenCodeDiffNavigation(
            project,
            navigationRequests,
            serverManager,
            ::openCodeProjectDirectory,
            ::openCodeServerDirectory,
        )
    private val localStorageBridge =
        OpenCodeLocalStorageBridge(
            browser,
            serverManager,
            syncCallback = { openCodeLocalStorageQuery.inject("payload") },
            alertCallback = {
                alertPreferencesQuery.inject("'${pageLifecycle.documentRevision}:' + report")
            },
        )
    private val requestHandler =
        OpenCodeBrowserRequestHandler(
            serverManager,
            ideNavigation,
            pageLifecycle,
            ::recoverFromRendererCrash,
        )
    private val interruptedSessionRecovery =
        OpenCodeInterruptedSessionRecovery(
            project,
            serverManager,
            ::openCodeServerDirectory,
            ::isContentDisposed,
        )
    private val permissionAutoResponder =
        OpenCodePermissionAutoResponder(
            ::openCodeServerDirectory,
            serverManager::getConnection,
            workspaceCurrent = { connection, directory ->
                !isContentDisposed() &&
                    host.isCurrent(this) &&
                    project.isCurrentOpenCodeWorkspace(serverManager, connection, directory)
            },
            backendId = { serverManager.backendId },
        )
    private val systemNotifications =
        OpenCodeSystemNotifications(
            project,
            browser,
            serverManager,
            { host.isCurrent(this) },
            ::navigateFromNotification,
            panelIsInView = { browser.component.isShowing && host.isPanelInView() },
            activatePanel = host::activate,
            documentRevision = { pageLifecycle.documentRevision },
            currentPageUrl = ::currentPageUrl,
            legacyAutoAccept = permissionAutoResponder::isEffectivelyEnabled,
            parentDisposable = this,
        )
    private var foreignSessionNotification: Notification? = null
    // Rune applies keymap edits immediately but persists them behind. Keep synthetic dispatch
    // blocked after Settings until a full document load provides a flush/rehydration boundary.
    @Volatile private var settingsBarrier = false
    private var settingsOpenedRevision = -1L
    private val frontendLock = Any()
    private var frontendBackendId: String? = null
    private var lastFrontend: OpenCodeFrontend? = null
    private val shortcutHandler =
        OpenCodeBrowserShortcutHandler(
            browser,
            serverManager,
            this,
            settingsBarrier = { settingsBarrier },
            cachedFrontend = ::knownFrontend,
            currentPageUrl = ::currentPageUrl,
        )

    /** Last known frontend identity; null means unknown, never automatically Solid. */
    private fun knownFrontend(): OpenCodeFrontend? =
        synchronized(frontendLock) {
            val backendId = serverManager.backendId
            if (frontendBackendId != backendId) {
                frontendBackendId = backendId
                lastFrontend = null
            }
            val connection = serverManager.getConnection()
            val version = connection?.version ?: serverManager.getServerVersion()
            if (version != null) {
                lastFrontend = OpenCodeBrowserSnippets.knownFrontend(version)
            }
            lastFrontend
        }

    private fun noteSettingsRoute(url: String?, revision: Long): Boolean {
        // Same monitor as PageLifecycle's revision mutations: a load cannot clear a newer latch.
        synchronized(pageLifecycle) {
            if (
                revision == pageLifecycle.browserRevision &&
                    OpenCodeBrowserSnippets.isSettingsRoute(knownFrontend(), url)
            ) {
                settingsOpenedRevision = maxOf(settingsOpenedRevision, revision)
                settingsBarrier = true
                return true
            }
            return false
        }
    }

    private val sessionRetryAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    @Suppress("UnstableApiUsage")
    private val locationAlarm = Alarm(Alarm.ThreadToUse.POOLED_THREAD, this)
    private val autoAcceptPreviewAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    private val displayedSession =
        OpenCodeDisplayedSession(
            warningEnabled = { OpenCodeSettingsState.getInstance().warnForeignSession },
            connection = serverManager::getConnection,
            // Host sessions compare the current link target. Sandbox sessions use the serve's
            // binds.
            workspaceDirectory = ::sandboxWorkspaceDirectory,
            loadSession = ::loadDisplayedSession,
            sessionAccess = { connection, info ->
                resolveOpenCodePromptTarget(
                        serverManager.backendId,
                        connection,
                        info.id,
                        sandboxWorkspaceDirectory(),
                    )
                    ?.accessTo(info) ?: OpenCodeSessionAccess.NONE
            },
            executeAsync = { task ->
                ApplicationManager.getApplication().executeOnPooledThread(task)
            },
            deliver = { task ->
                ApplicationManager.getApplication().invokeLater {
                    if (!isContentDisposed() && host.isCurrent(this)) task.run()
                }
            },
            retry = { delay, task -> addAlarmRequest(sessionRetryAlarm, delay, task::run) },
            onResolved = { connection, info ->
                host.refreshPromptAvailability()
                if (connection.wireProtocol == OpenCodeWireProtocol.V2_CLI) {
                    nativeAutoAcceptSession = OpenCodeAutoAcceptSession(info, connection.generation)
                    refreshNativeAutoAcceptState()
                }
            },
            notify = ::publishForeignSessionWarning,
            clearWarning = ::expireForeignSessionWarning,
            onOutline = ::paintForeignSessionOutline,
        )
    @Suppress("UnstableApiUsage")
    private val openProjectAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    @Suppress("UnstableApiUsage")
    private val pageLoadWatchdogAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    // Own alarm: the page-load alarms are cancelled on every navigation, and this request must
    // survive the panel's initial load.
    @Suppress("UnstableApiUsage")
    private val panelRecoveryAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    @Suppress("UnstableApiUsage")
    private val repaintAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, this)
    private val scriptScheduler = OpenCodeBrowserScriptScheduler(project, browser, openProjectAlarm)
    private val repaintScheduler = OpenCodeBrowserScriptScheduler(project, browser, repaintAlarm)
    private val browserFocusSync =
        OpenCodeBrowserFocusSync(
            component = { browser.component },
            isActive = { !isContentDisposed() },
            setBrowserFocus = { browser.cefBrowser.setFocus(it) },
        )
    private var openProjectScriptScheduled = false
    private var panelReplacementScheduled = false
    private val documentStartInjector = OpenCodeDocumentStartInjector(browser)
    private var cefBrowserCreated = false

    // Bumps on every chunk-failure report from the injected listener; a full-load (onLoadStart)
    // snapshots it so a pre-load error cannot satisfy the fresh document's debounce.
    private val pageLoadChunkFailureGeneration = AtomicLong()

    private val injections =
        OpenCodePanelInjections(
            browser,
            serverManager,
            pageLifecycle,
            scriptScheduler,
            ::openCodeServerDirectory,
            query = { setting ->
                when (setting) {
                    OpenCodeUiSetting.FILE_LINK_NAVIGATION -> openFileLinkQuery
                    OpenCodeUiSetting.EXTERNAL_LINK_NAVIGATION -> openExternalLinkQuery
                    OpenCodeUiSetting.CODE_NAVIGATION -> openCodeReferenceQuery
                    OpenCodeUiSetting.DIFF_NAVIGATION -> openDiffQuery
                    OpenCodeUiSetting.BROWSER_CURSOR_MIRROR -> browserCursorQuery
                    OpenCodeUiSetting.CHUNK_LOAD_RECOVERY -> chunkLoadErrorQuery
                    OpenCodeUiSetting.RENDERER_WATCHDOG -> rendererHeartbeatQuery
                    else -> error("No callback channel for $setting")
                }
            },
            resetMirroredBrowserCursor = ::resetMirroredBrowserCursor,
            reloadPage = {
                pageLifecycle.invalidatePendingLoad()
                beginPageLoad(reloadTarget())
                browser.cefBrowser.reload()
            },
        )

    private fun allJsQueries(): List<OpenCodeJsQuery> {
        if (!pageChannelsAttached) return emptyList()
        return listOf(
            openFileLinkQuery,
            openCodeReferenceQuery,
            openCodeLocalStorageQuery,
            alertPreferencesQuery,
            openExternalLinkQuery,
            browserCursorQuery,
            openDiffQuery,
            chunkLoadErrorQuery,
            chatInputResultQuery,
            rendererHeartbeatQuery,
            autoAcceptStateQuery,
        )
    }

    private val workspaceRefreshCoordinator =
        OpenCodeWorkspaceRefreshCoordinator(
            project,
            ::sandboxWorkspaceDirectory,
            parentDisposable = this,
            backendId = { serverManager.backendId },
            serverDirectory = ::openCodeServerDirectory,
        )
    // The tracked state also feeds the renderer watchdog's busy stall timeout, so tracking runs
    // even when the badge itself is off; [onAgentStatusChanged] applies the badge only when its
    // own setting is enabled.
    private val agentStatusTracker =
        OpenCodeAgentStatusTracker(
            projectDirectory = ::openCodeServerDirectory,
            enabled = { !isContentDisposed() },
            onStateChanged = ::onAgentStatusChanged,
            connection = serverManager::getConnection,
            backendId = { serverManager.backendId },
        )
    private var loadedServerRootUrl: String? = null
    private var pendingServerStart: Any? = null
    private val rendererWatchdog =
        OpenCodeRendererWatchdog(
            parentDisposable = this,
            isActiveContent = { !isContentDisposed() && browser.component.isShowing },
            isAgentBusy = { agentStatusTracker.isBusy() },
            isEnabledInSettings = { OpenCodeSettingsState.getInstance().recoverStalledRenderer },
            isPageReady = {
                OpenCodeRendererWatchdogPolicy.isPageReadyForRendererWatchdog(
                    pageLoadInProgress = pageLifecycle.loadInProgress,
                    pagePainted = pageLifecycle.painted,
                    loadSucceeded = pageLifecycle.loadSucceeded,
                    loadGaveUp = pageLifecycle.gaveUp,
                )
            },
            onReloadPage = { reloadStalledOpenCodePage() },
            onRecreatePanel = {
                ApplicationManager.getApplication().invokeLater {
                    if (isContentDisposed()) return@invokeLater
                    if (host.beginBrowserRecovery(this)) host.replacePanel()
                }
            },
            onGiveUp = {
                ApplicationManager.getApplication().invokeLater {
                    if (isContentDisposed()) return@invokeLater
                    showRendererGiveUpCard()
                }
            },
        )
    private val toolWindowIconSupplier by lazy {
        BadgeIconSupplier(
            IconLoader.getIcon("/icons/opencode.svg", OpenCodeWebToolWindowContent::class.java),
        )
    }

    @Volatile private var disposed = false
    private val loadHandler =
        object : CefLoadHandlerAdapter() {
            override fun onLoadStart(
                browser: CefBrowser?,
                frame: CefFrame?,
                transitionType: CefRequest.TransitionType?,
            ) {
                // Capture before the preamble; reset/new documents invalidate this callback.
                val callbackDocumentRevision = pageLifecycle.documentRevision
                if (isContentDisposed()) return
                if (frame?.isMain == true) {
                    thisLogger()
                        .info("jcef onLoadStart url=${frame.url} transition=$transitionType")
                    val loadRevision =
                        synchronized(pageLifecycle) {
                            if (callbackDocumentRevision != pageLifecycle.documentRevision) return
                            pageLifecycle.documentStarted()
                        }
                    // New document, new chunk-failure budget: the in-page listener re-arms and may
                    // report once more even if the previous page already did.
                    pageLoadChunkFailureGeneration.set(0L)
                    repaintAlarm.cancelAllRequests()
                    // Move the stall clock so an in-flight navigation is not recovered; keep the
                    // recreate budget (process-wide) and this panel's stall count.
                    rendererWatchdog.noteDocumentLoadStarted()
                    if (host.isCurrent(this@OpenCodeWebToolWindowContent)) {
                        OpenCodeChatInputService.getInstance(project).requeueInFlight()
                    }
                    injections.resetScheduled()
                    val serverUrl = serverManager.getBrowserUrl()
                    val frameUrl = frame.url
                    if (OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, frameUrl)) {
                        ApplicationManager.getApplication().invokeLater {
                            if (
                                isContentDisposed() ||
                                    loadRevision != pageLifecycle.documentRevision ||
                                    pageLifecycle.loadSucceeded
                            ) {
                                return@invokeLater
                            }
                            val liveUrl = serverManager.getBrowserUrl() ?: return@invokeLater
                            if (!OpenCodeServerProtocol.isOpenCodeServerPage(liveUrl, frameUrl))
                                return@invokeLater
                            val sameLoad =
                                pageLifecycle.loadInProgress &&
                                    OpenCodePageLoadWatchdog.matchesTarget(
                                        liveUrl,
                                        pageLifecycle.targetUrl,
                                        frameUrl,
                                    )
                            beginPageLoad(frameUrl, resetRetryBudget = !sameLoad)
                            armPageLoadWatchdog(liveUrl)
                        }
                        // Drop any previous open-project delay series so navigations do not stack
                        // injects.
                        // Reset the flag so onLoadEnd can schedule a fresh series for this
                        // document.
                        openProjectAlarm.cancelAllRequests()
                        openProjectScriptScheduled = false
                        localStorageBridge.restore(frame.url)
                        // Seed the project's entry before the SPA reads shared browser state.
                        injections.earlyInjectedFeatures.forEach(injections::injectEarlyFeature)
                        localStorageBridge.installSync(frame.url)
                    } else if (serverUrl != null && frameUrl != "about:blank") {
                        documentStartInjector.setColorScheme(null)
                    }
                }
            }

            override fun onLoadEnd(browser: CefBrowser?, frame: CefFrame?, httpStatusCode: Int) {
                val callbackDocumentRevision = pageLifecycle.documentRevision
                if (isContentDisposed()) return
                if (frame?.isMain != true) return
                thisLogger().info("jcef onLoadEnd url=${frame.url} status=$httpStatusCode")
                if (!isSuccessfulOpenCodeDocumentLoad(httpStatusCode)) return
                val completedUrl = frame.url
                if (
                    !OpenCodeServerProtocol.isOpenCodeServerPage(
                        serverManager.getBrowserUrl(),
                        completedUrl,
                    )
                )
                    return
                val (completedRevision, completedBrowserRevision) =
                    synchronized(pageLifecycle) {
                        if (callbackDocumentRevision != pageLifecycle.documentRevision) return
                        pageLifecycle.documentRevision to pageLifecycle.browserRevision
                    }
                ApplicationManager.getApplication().invokeLater {
                    if (isContentDisposed()) return@invokeLater
                    val liveUrl = serverManager.getBrowserUrl() ?: return@invokeLater
                    if (!OpenCodeServerProtocol.isOpenCodeServerPage(liveUrl, completedUrl))
                        return@invokeLater
                    synchronized(pageLifecycle) {
                        if (!pageLifecycle.visible(completedRevision)) return@invokeLater
                        val identity = knownFrontend()
                        if (OpenCodeBrowserSnippets.isSettingsRoute(identity, completedUrl)) {
                            settingsOpenedRevision =
                                maxOf(settingsOpenedRevision, completedBrowserRevision)
                            settingsBarrier = true
                        } else if (
                            identity != null && settingsOpenedRevision <= completedBrowserRevision
                        ) {
                            // A later SPA redirect does not erase a completed full load. A newer
                            // Settings opening, recorded by its browser revision, still wins.
                            settingsBarrier = false
                        }
                    }
                    pageLoadWatchdogAlarm.cancelAllRequests()
                    updateLifecycleIndicator()
                    splitAddress?.observe(
                        OpenCodeServerProtocol.buildOrigin(liveUrl),
                        completedRevision,
                    )

                    // JBCef's own focus forwarding is transition-based and can be dropped around
                    // loads (e.g. before native browser init); re-sync so the text caret is
                    // rendered.
                    browserFocusSync.reassertIfFocused()

                    // Restore the mirrored localStorage snapshot again on load end. The restore in
                    // onLoadStart can run before the new origin's V8 context is ready (e.g. when
                    // navigating from about:blank), so this second attempt ensures layout.page is
                    // available for the open-project script.
                    localStorageBridge.restore(completedUrl)
                    scheduleOpenProjectScript()
                    localStorageBridge.installSync(completedUrl)
                    injections.injectedFeatures.forEach(injections::scheduleFeatureScript)
                    syncBrowserColorScheme()
                    retryMissingLocation(completedRevision)
                    scheduleFlushPendingChatInput()
                    interruptedSessionRecovery.checkAndContinue()
                    // Pair the current URL with its own revision, including SPA redirects.
                    val revision = pageLifecycle.browserRevision
                    if (splitAddress == null && completedRevision == pageLifecycle.documentRevision)
                        onDisplayedSessionChanged(currentPageUrl(), revision = revision)
                }
            }

            override fun onLoadError(
                browser: CefBrowser?,
                frame: CefFrame?,
                errorCode: CefLoadHandler.ErrorCode?,
                errorText: String?,
                failedUrl: String?,
            ) {
                if (isContentDisposed()) return
                if (frame?.isMain != true) return
                thisLogger().info("jcef onLoadError url=$failedUrl code=$errorCode text=$errorText")
                // ERR_ABORTED fires for ordinary cancelled navigations and must never trigger
                // recovery.
                if (errorCode == CefLoadHandler.ErrorCode.ERR_ABORTED) return
                if (
                    !OpenCodeServerProtocol.isOpenCodeServerPage(
                        serverManager.getBrowserUrl(),
                        failedUrl,
                    )
                )
                    return
                val revision = pageLifecycle.documentRevision
                ApplicationManager.getApplication().invokeLater {
                    if (!isContentDisposed() && pageLifecycle.documentRevision == revision) {
                        recoverFromLoadError("${errorCode?.name}: $errorText")
                    }
                }
            }
        }

    private fun browserAddressChanged(document: Long, url: String?, splitSequence: Long? = null) {
        if (isContentDisposed()) return
        val addressRevision =
            synchronized(pageLifecycle) {
                if (document != pageLifecycle.documentRevision) return
                if (
                    splitSequence != null &&
                        (url == null ||
                            !pageLifecycle.recordSplitAddress(document, splitSequence, url))
                )
                    return
                pageLifecycle.addressChanged(
                    OpenCodeServerProtocol.promptRoute(serverManager.getConnection(), url),
                )
                val revision = pageLifecycle.browserRevision
                // Advance and latch atomically before any EDT handoff.
                noteSettingsRoute(url, revision)
                revision
            }
        systemNotifications.browserAddressChanged()
        scheduleBrowserRepaintNudges()
        ApplicationManager.getApplication().invokeLater {
            if (isContentDisposed() || addressRevision != pageLifecycle.browserRevision)
                return@invokeLater
            onDisplayedSessionChanged(url, revision = addressRevision)
            if (
                pageLifecycle.loadSucceeded &&
                    OpenCodeChatInputService.getInstance(project).queuedCount() > 0
            )
                scheduleFlushPendingChatInput(delayMillis = 0)
            dismissPageOpeningStatus(url)
        }
        // CEF OSR can drop Chromium-level focus on SPA redirects/route changes (CEF #3870).
        browserFocusSync.reassertIfFocused()
    }

    init {
        thisLogger().info("jcef panel construct")
        applyHostLook()
        browser.component.addMouseListener(
            object : MouseAdapter() {
                override fun mouseExited(e: MouseEvent) {
                    val component = e.component ?: return
                    val point = e.point
                    if (
                        point.x >= 0 &&
                            point.y >= 0 &&
                            point.x < component.width &&
                            point.y < component.height
                    )
                        return
                    resetMirroredBrowserCursor()
                }
            },
        )
        browser.jbCefClient.addRequestHandler(requestHandler, browser.cefBrowser)
        browser.jbCefClient.addLoadHandler(loadHandler, browser.cefBrowser)
        browser.jbCefClient.addContextMenuHandler(
            OpenCodeBrowserContextMenuHandler,
            browser.cefBrowser,
        )
        // onAddressChange also fires for the SPA's history-API route changes, which full-load
        // handlers never see.
        if (splitAddress != null) splitAddress.register()
        else
            browser.jbCefClient.addDisplayHandler(
                object : CefDisplayHandlerAdapter() {
                    override fun onAddressChange(
                        cefBrowser: CefBrowser?,
                        frame: CefFrame?,
                        url: String?,
                    ) {
                        val callbackDocumentRevision = pageLifecycle.documentRevision
                        if (frame?.isMain == true) {
                            thisLogger().info("jcef onAddressChange url=$url")
                            browserAddressChanged(callbackDocumentRevision, url)
                        }
                    }
                },
                browser.cefBrowser,
            )
        OpenCodeCefFileDialogHandler(project, browser, this)
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                AppLifecycleListener.TOPIC,
                object : AppLifecycleListener {
                    override fun appClosing() {
                        applicationClosing = true
                    }
                },
            )
        // Re-activating the IDE window does not emit a component-level focus transition when
        // focus never left the browser, so JBCef never re-tells Chromium it is focused and the
        // text caret stays hidden until the user clicks elsewhere and back.
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                ApplicationActivationListener.TOPIC,
                object : ApplicationActivationListener {
                    override fun applicationActivated(ideFrame: IdeFrame) {
                        browserFocusSync.reassertIfFocused()
                    }
                },
            )
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                OpenCodeGlobalEventListener.TOPIC,
                agentStatusTracker,
            )
        // Keeps the IDE's files/VCS in sync with the agent's edits, patches, branch changes, and
        // commits. Independent of the agent-status badge, and debounced against event bursts.
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                OpenCodeGlobalEventListener.TOPIC,
                workspaceRefreshCoordinator,
            )
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                OpenCodeGlobalEventListener.TOPIC,
                permissionAutoResponder,
            )
        // Permission/question sections appear in-place, without an address change, so the
        // onAddressChange repaint hook never sees them. Nudge the compositor from the JVM-side
        // event stream instead when such a request targets this panel's directory.
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                OpenCodeGlobalEventListener.TOPIC,
                object : OpenCodeGlobalEventListener {
                    override fun connected(backendId: String) {
                        if (backendId == serverManager.backendId) {
                            refreshCommandMenus()
                            recheckDisplayedSession(invalidateNavigation = true)
                        }
                    }

                    override fun sessionInvalidated(backendId: String, sessionID: String) {
                        if (
                            backendId == serverManager.backendId &&
                                sessionID == displayedSession.displayedSessionID
                        ) {
                            displayedSession.invalidate(sessionID)
                            pageLifecycle.invalidatePromptTarget()
                            recheckDisplayedSession(invalidateNavigation = true)
                        }
                    }

                    override fun eventReceived(event: OpenCodeGlobalEvent) {
                        if (event.backendId != serverManager.backendId) return
                        if (
                            event.changesCommands &&
                                event.directory == serverManager.getConnection()?.locationDirectory
                        )
                            refreshCommandMenus()
                        if (
                            event.type == "session.status" &&
                                event.sessionID == displayedSession.displayedSessionID &&
                                displayedSession.needsLookup()
                        ) {
                            retrySessionLookup()
                        }
                        if (event.invalidatesSession && serverManager.ownsProcess) {
                            sessionInvalidated(event.backendId, event.sessionID ?: return)
                            return
                        }
                        if (event.type == "session.created") {
                            val id = event.sessionID ?: return
                            if (id == displayedSession.displayedSessionID)
                                recheckDisplayedSession(invalidateNavigation = false)
                            return
                        }
                        if (!OpenCodeBrowserSnippets.isInPlaceDialogRepaintEvent(event.type)) return
                        if (isContentDisposed()) return
                        val directory = openCodeServerDirectory() ?: return
                        if (
                            !OpenCodeHostPaths.sameServerDirectory(
                                event.backendId,
                                event.directory,
                                directory,
                            )
                        )
                            return
                        val serverUrl = serverManager.getBrowserUrl() ?: return
                        if (!isBrowserOnOpenCodeServerPage(serverUrl)) return
                        scheduleBrowserRepaintNudges()
                    }
                },
            )
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                OpenCodeServerLifecycleListener.TOPIC,
                object : OpenCodeServerLifecycleListener {
                    override fun stateChanged(
                        state: OpenCodeServerLifecycleState,
                        backendId: String,
                    ) {
                        if (backendId != serverManager.backendId) return
                        ApplicationManager.getApplication().invokeLater {
                            if (isContentDisposed()) return@invokeLater
                            if (
                                !shouldApplyPublishedLifecycleState(
                                    state,
                                    serverManager.getLifecycleState(),
                                )
                            )
                                return@invokeLater
                            clearStaleBrowserPage(state)
                            updateLifecycleIndicator(state)
                            if (shouldShowStartupError(state)) {
                                showErrorInBrowser()
                                return@invokeLater
                            }
                            reloadContentAfterRecovery(state)
                        }
                    }
                },
            )
        val initialState = serverManager.getLifecycleState()
        updateLifecycleIndicator(initialState)
        when (parkedEmbeddedCenterCard(initialState)) {
            ERROR_CARD -> showErrorInBrowser()
            IDLE_CARD -> {
                showCenterCard(IDLE_CARD)
            }
        }
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                OpenCodeSuspendResumeListener.TOPIC,
                OpenCodeSuspendResumeListener { wake ->
                    if (!wake.matches(serverManager.backendId, serverManager.getConnection()))
                        return@OpenCodeSuspendResumeListener
                    interruptedSessionRecovery.onResumedFromSuspend(wake)
                    forceEventStreamReconnect(wake)
                },
            )
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                OpenCodeSettingsListener.TOPIC,
                object : OpenCodeSettingsListener {
                    override fun uiZoomChanged(zoomPercent: Int) {
                        // CEF applies zoom-level changes to the live page; reloading would drop the
                        // user's chat draft and scroll position.
                        applyBrowserZoom(zoomPercent)
                    }

                    override fun uiSettingChanged(setting: OpenCodeUiSetting, enabled: Boolean) {
                        when (setting) {
                            OpenCodeUiSetting.FILE_LINK_NAVIGATION ->
                                applyFileLinkNavigation(enabled)
                            OpenCodeUiSetting.EXTERNAL_LINK_NAVIGATION ->
                                injections.applyFeature(injections.externalLinkFeature, enabled)
                            OpenCodeUiSetting.CODE_NAVIGATION ->
                                injections.applyFeature(injections.codeNavigationFeature, enabled)
                            OpenCodeUiSetting.DIFF_NAVIGATION ->
                                injections.applyFeature(injections.diffNavigationFeature, enabled)
                            OpenCodeUiSetting.CHAT_FILE_DROP -> {
                                reloadForEarlyFeatureToggle(injections.draftActivityFeature)
                            }
                            OpenCodeUiSetting.COMPACT_LAYOUT -> applyCompactLayout()
                            OpenCodeUiSetting.RESPONSE_MODEL_LABEL -> applyResponseModelLabel()
                            OpenCodeUiSetting.HIDE_WEBSITE_BUTTON -> applyHideWebsiteButton()
                            OpenCodeUiSetting.HIDE_PROMOTIONAL_TIPS -> {
                                if (serverManager.getWireProtocol() == OpenCodeWireProtocol.V2_CLI)
                                    reloadForEarlyFeatureToggle(
                                        injections.hidePromotionalTipsFeature,
                                    )
                            }
                            OpenCodeUiSetting.PATH_HOVER_PREVIEW -> applyPathHoverPreview()
                            OpenCodeUiSetting.IDE_THEME_SYNC -> applyIdeThemeSync()
                            OpenCodeUiSetting.PROJECT_SWITCH_PROMPT_SUPPRESSION ->
                                injections.applyFeature(
                                    injections.projectSwitchPromptSuppressionFeature,
                                    enabled,
                                )
                            OpenCodeUiSetting.BROWSER_CURSOR_MIRROR ->
                                injections.applyFeature(injections.cursorMirrorFeature, enabled)
                            OpenCodeUiSetting.EVENT_STREAM_WATCHDOG -> applyEventStreamWatchdog()
                            OpenCodeUiSetting.CHUNK_LOAD_RECOVERY -> applyChunkLoadRecovery()
                            OpenCodeUiSetting.RENDERER_WATCHDOG -> applyRendererWatchdog()
                            OpenCodeUiSetting.AGENT_STATUS_BADGE -> applyAgentStatusBadge(enabled)
                            OpenCodeUiSetting.FOREIGN_SESSION_WARNING -> {
                                if (!isContentDisposed()) {
                                    if (enabled) {
                                        displayedSession.recheck()
                                        host.refreshPromptAvailability()
                                    } else displayedSession.suppress()
                                }
                            }
                        }
                    }

                    override fun serverRestartRequested(
                        scope: OpenCodeRestartScope,
                        backendIds: Set<String>?,
                    ) {
                        val native = OpenCodeServerBackend.isNative(serverManager.backendId)
                        if (scope == OpenCodeRestartScope.NATIVE && !native) return
                        if (scope == OpenCodeRestartScope.SBX && native) return
                        if (panelBackendIsStale()) {
                            schedulePanelReplacement(
                                load = backendIds == null || serverManager.backendId in backendIds,
                            )
                            return
                        }
                        if (!serverManager.ownsProcess) return
                        if (backendIds != null && serverManager.backendId !in backendIds) return
                        restartOpenCodeServer()
                        schedulePanelReplacement()
                    }
                },
            )
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                LafManagerListener.TOPIC,
                LafManagerListener {
                    applyHostLook()
                    if (OpenCodeSettingsState.getInstance().syncThemeWithIde) {
                        applyIdeThemeSync()
                    }
                },
            )
        // OOP JCEF snapshots message routers when creating the native browser. Register before
        // createImmediately or showing the component; late channels stay silent until a reload.
        attachPageChannelsBeforeBrowserCreation()
    }

    /**
     * A panel whose page-to-JVM callbacks could not be created still shows OpenCode, but its IDE
     * integrations (file links, diffs, chat input, chunk-load recovery, …) are dead. The failure is
     * transient while the out-of-process CEF server settles, so recreate the panel once — throttled
     * application-wide so a permanently broken JCEF stack cannot loop.
     */
    private fun attachPageChannelsBeforeBrowserCreation() {
        if (pageChannelsAttached || isContentDisposed()) return
        openFileLinkQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        openCodeReferenceQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        openCodeLocalStorageQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        alertPreferencesQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        autoAcceptStateQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        openExternalLinkQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        browserCursorQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        openDiffQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        chunkLoadErrorQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        chatInputResultQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        rendererHeartbeatQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
        pageChannelsAttached = true
        openFileLinkQuery.addHandler { href ->
            if (OpenCodeSettingsState.getInstance().openFileLinksInIde)
                OpenCodeServerProtocol.parseOpenFileLinkPayload(href)
                    ?.let(ideNavigation::openFileLinkInIde)
            null
        }
        openExternalLinkQuery.addHandler { href ->
            if (OpenCodeSettingsState.getInstance().openExternalLinksInBrowser)
                ideNavigation.openExternalLinkInBrowser(href)
            null
        }
        browserCursorQuery.addHandler { cssCursor ->
            if (OpenCodeSettingsState.getInstance().mirrorBrowserCursor) {
                val cursorType = OpenCodeBrowserSnippets.awtCursorTypeForCss(cssCursor)
                val epoch = browserCursorEpoch.get()
                ApplicationManager.getApplication().invokeLater {
                    if (isContentDisposed() || epoch != browserCursorEpoch.get()) return@invokeLater
                    if (!OpenCodeSettingsState.getInstance().mirrorBrowserCursor) return@invokeLater
                    applyBrowserCursor(Cursor.getPredefinedCursor(cursorType))
                }
            }
            null
        }
        openCodeReferenceQuery.addHandler { ref ->
            if (OpenCodeSettingsState.getInstance().effectiveCodeNavigationEnabled())
                ideNavigation.openCodeReferenceInIde(ref)
            null
        }
        openDiffQuery.addHandler { payload ->
            if (OpenCodeSettingsState.getInstance().openDiffsInIde) diffNavigation.openDiff(payload)
            null
        }
        chunkLoadErrorQuery.addHandler { payload ->
            val revision = pageLifecycle.browserRevision
            ApplicationManager.getApplication().invokeLater {
                if (isContentDisposed() || revision != pageLifecycle.browserRevision)
                    return@invokeLater
                if (!OpenCodeSettingsState.getInstance().recoverFailedChunkLoads) return@invokeLater
                val serverUrl = serverManager.getBrowserUrl() ?: return@invokeLater
                // A failed import can precede the first main-frame address report.
                val pageUrl = reloadTarget()
                val onLiveOrigin = OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, pageUrl)
                val loadedOrigin = loadedServerRootUrl
                val onLoadedOrigin =
                    loadedOrigin != null &&
                        OpenCodeServerProtocol.isOpenCodeServerPage(loadedOrigin, pageUrl)
                if (!onLiveOrigin && !onLoadedOrigin) return@invokeLater
                if (pageLoadChunkFailureGeneration.incrementAndGet() != 1L) return@invokeLater
                notePanelRecovery("failed chunk import")
                thisLogger()
                    .warn(
                        "OpenCode page raised a failed chunk import ($payload); verifying server health",
                    )
                reloadWhenHealthy(revision)
            }
            null
        }
        chatInputResultQuery.addHandler { payload ->
            val attemptID = payload.substringBefore('\n')
            val result = payload.substringAfter('\n', "")
            ApplicationManager.getApplication().invokeLater {
                if (isContentDisposed()) return@invokeLater
                OpenCodeChatInputService.getInstance(project).handleDraftResult(attemptID, result)
            }
            null
        }
        openCodeLocalStorageQuery.addHandler { snapshot ->
            localStorageBridge.sync(snapshot)
            null
        }
        alertPreferencesQuery.addHandler { report ->
            systemNotifications.updateAlertPreferences(report)
            null
        }
        autoAcceptStateQuery.addHandler { report ->
            ApplicationManager.getApplication().invokeLater {
                if (isContentDisposed()) return@invokeLater
                // A report from the previous project can still be queued in JCEF.
                nativeAutoAcceptState =
                    when (report) {
                        "$nativeAutoAcceptRevision:1" -> true
                        "$nativeAutoAcceptRevision:0" -> false
                        else -> return@invokeLater
                    }
                // An unrelated settings write can report the old value during the REST check.
                if (checkingAutoAccept != null && nativeAutoAcceptPreview != nativeAutoAcceptState)
                    return@invokeLater
                clearAutoAcceptPreview()
            }
            null
        }
        val fileDropHandler =
            OpenCodeFileDropHandler(
                project,
                browser,
                serverManager,
                ::sandboxWorkspaceDirectory,
                { pageLifecycle.browserRevision },
                ::isContentDisposed,
                this,
                currentPageUrl = ::currentPageUrl,
            )
        fileDropHandler.install()
        shortcutHandler.install(fileDropHandler::paste, ::togglePermissionAutoAccept)
        rendererHeartbeatQuery.addHandler { visibility ->
            rendererWatchdog.handleHeartbeat(visibility)
            if (lastPanelRecovery != null) {
                ApplicationManager.getApplication().invokeLater {
                    if (isContentDisposed() || lastPanelRecovery == null) return@invokeLater
                    lastPanelRecovery = null
                    updateLifecycleIndicator()
                }
            }
            null
        }
        thisLogger()
            .info(
                "jcef page channels attached available=${allJsQueries().count { it.isAvailable }}/${allJsQueries().size}",
            )
        if (allJsQueries().any { !it.isAvailable } || !fileDropHandler.isResultChannelAvailable()) {
            scheduleRecoveryFromMissingCallbacks()
        }
        if (
            rendererHeartbeatQuery.isAvailable &&
                OpenCodeSettingsState.getInstance().recoverStalledRenderer
        ) {
            rendererWatchdog.start()
        }
        runCatching { browser.jbCefClient.removeRequestHandler(requestHandler, browser.cefBrowser) }
        browser.jbCefClient.addRequestHandler(requestHandler, browser.cefBrowser)
    }

    private fun scheduleRecoveryFromMissingCallbacks() {
        val now = System.currentTimeMillis()
        if (!OpenCodePanelRecoveryPolicy.shouldRecreatePanel(lastCallbackRecoveryAtMillis, now)) {
            thisLogger()
                .warn("OpenCode panel callbacks are unavailable; keeping the degraded panel")
            return
        }
        lastCallbackRecoveryAtMillis = now
        thisLogger().warn("OpenCode panel callbacks could not be created; recreating the panel")
        addAlarmRequest(panelRecoveryAlarm, OpenCodePanelRecoveryPolicy.RETRY_DELAY_MILLIS) {
            if (isContentDisposed()) return@addAlarmRequest
            host.replacePanel()
        }
    }

    /**
     * JCEF OSR can leave stale pixels after large in-page layout changes. Triggered from
     * `onAddressChange` for SPA route changes and from the JVM event stream for permission/question
     * sections (show and dismiss). Uses a compositor hint plus an in-page 1px translate — never a
     * host bounds change, which reallocates the OSR surface and flashes on Windows. Retried after
     * the SPA finishes painting. May be called from any thread.
     */
    private fun scheduleBrowserRepaintNudges() {
        if (isContentDisposed() || repaintAlarm.isDisposed) return
        val nudgedAtUrl = currentPageUrl()
        val serverUrl = serverManager.getBrowserUrl() ?: return
        val rootUrl = OpenCodeServerProtocol.buildServerRootUrl(serverUrl)
        repaintAlarm.cancelAllRequests()

        repaintScheduler.scheduleAction(early = true, shouldRun = { !isContentDisposed() }) {
            nudgeBrowserRaster(nudgedAtUrl, rootUrl)
        }
        repaintScheduler.scheduleAt(
            VIEWPORT_RASTER_NUDGE_RETRY_MILLIS,
            shouldRun = { !isContentDisposed() },
        ) {
            nudgeBrowserRaster(nudgedAtUrl, rootUrl)
        }
    }

    private fun nudgeBrowserRaster(nudgedAtUrl: String?, rootUrl: String) {
        if (!stillOnSamePage(nudgedAtUrl)) return
        browser.cefBrowser.notifyScreenInfoChanged()
        browser.component.repaint()
        browser.cefBrowser.executeJavaScript(
            OpenCodeBrowserSnippets.buildViewportRasterNudgeScript(),
            rootUrl,
            0,
        )
    }

    private fun stillOnSamePage(expectedUrl: String?): Boolean {
        if (expectedUrl.isNullOrBlank()) return false
        return expectedUrl == currentPageUrl()
    }

    /** Draft insertion works before a new chat has an ID or subscribes to response events. */
    internal fun captureDraftTarget(panelGeneration: Long): OpenCodeChatInputService.Destination? {
        if (isContentDisposed() || !host.isCurrent(this))
            return OpenCodeChatInputService.Unavailable
        val connection = serverManager.getConnection() ?: return null
        val url = currentPageUrl() ?: return null
        return draftDestination(
            connection,
            url,
            pageLifecycle.loadSucceeded,
            panelGeneration,
            pageLifecycle.promptRevision,
            displayedSession.rejectedDraftSession(connection),
            pageLifecycle.documentRevision,
            checkingLocation = pageLifecycle.checkingLocation(connection),
        )
    }

    /**
     * Verify the workspace and session off the EDT, then ask the current composer to append one
     * item. A missing acknowledgement cannot tell us whether the page already edited the draft.
     */
    override fun dispatchChatBatch(delivery: OpenCodeChatInputService.Delivery): Boolean {
        if (isContentDisposed()) return false
        val draft = delivery.batch.draft ?: return false
        if (!OpenCodeSettingsState.getInstance().enableChatFileDrop || !pageLifecycle.loadSucceeded)
            return false
        val connection = serverManager.getConnection() ?: return false
        if (connection.needsLocation) return false
        val homeProtocol = connection.wireProtocol.takeIf { draft.onHome }
        val clipboard = OpenCodeBrowserSnippets.frontend(connection.version).clipboard
        val serverUrl = connection.browserUrl
        val pageUrl = currentPageUrl() ?: return false
        val route = OpenCodeServerProtocol.navigationRoute(pageUrl) ?: return false
        if (
            !OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, pageUrl) ||
                OpenCodeBrowserSnippets.isSettingsRoute(knownFrontend(), pageUrl)
        )
            return false
        val resultCallback = chatInputResultQuery.inject("attemptId + '\\n' + result")
        val service = OpenCodeChatInputService.getInstance(project)
        if (resultCallback == null) {
            service.cancel(
                delivery,
                "The chat input is unavailable. Reload the OpenCode page and try again.",
            )
            return true
        }
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val script = runCatching {
                if (
                    isContentDisposed() ||
                        project.isDisposed ||
                        !TrustedProjects.isProjectTrusted(project) ||
                        !OpenCodeSettingsState.getInstance().enableChatFileDrop ||
                        panelBackendIsStale()
                )
                    return@runCatching null
                val directory =
                    verifiedDraftDirectory(
                        serverManager.backendId,
                        connection,
                        route,
                        draft.hostIdentity,
                        sandboxWorkspaceDirectory(),
                        ::loadDisplayedSession,
                    ) ?: return@runCatching null
                if (!draft.filesCurrent(delivery.batch.text, connection)) {
                    app.invokeLater {
                        if (!isContentDisposed() && host.isCurrent(this))
                            service.cancel(
                                delivery,
                                "A selected file changed or is hidden by a sandbox mount. Check the draft and select the files again.",
                            )
                    }
                    return@executeOnPooledThread
                }
                clipboard.buildAddToDraftScript(
                    text = delivery.batch.text,
                    batchId = delivery.batch.id,
                    attemptId = delivery.attemptID,
                    resultCallback = resultCallback,
                    requiredPageUrl = pageUrl,
                    enabled = OpenCodeSettingsState.getInstance().enableChatFileDrop,
                    startedAtMillis = draft.startedAtMillis,
                    validForMillis = minOf(draft.remainingMillis, DRAFT_ACK_TIMEOUT_MILLIS),
                    draftDirectory = directory.takeIf { route.sessionID == null },
                    projectRoot =
                        connection.projectRoot?.takeIf {
                            !serverManager.ownsProcess || it == directory
                        },
                    invocationId = delivery.batch.invocationID,
                    projectID = connection.projectID,
                    homeProtocol = homeProtocol,
                )
            }
                .getOrNull()
            app.invokeLater {
                if (isContentDisposed() || !host.isCurrent(this) || !service.canDeliver(delivery))
                    return@invokeLater
                if (
                    script == null ||
                        connection != serverManager.getConnection() ||
                        !TrustedProjects.isProjectTrusted(project) ||
                        !OpenCodeSettingsState.getInstance().enableChatFileDrop
                ) {
                    service.cancel(
                        delivery,
                        "Could not verify the chat’s project directory. Open a chat in this project and try again.",
                    )
                    return@invokeLater
                }
                if (!stillOnSamePage(pageUrl)) {
                    // A bare Rune session can be normalized while the worker is preparing text.
                    service.handleDraftResult(delivery.attemptID, "retry")
                    return@invokeLater
                }
                try {
                    browser.cefBrowser.executeJavaScript(
                        script,
                        OpenCodeServerProtocol.buildServerRootUrl(serverUrl),
                        0,
                    )
                } catch (_: IllegalStateException) {
                    service.cancel(
                        delivery,
                        "The OpenCode page closed. Check the draft before trying again.",
                    )
                    return@invokeLater
                }
                val attemptID = delivery.attemptID
                addAlarmRequest(openProjectAlarm, DRAFT_ACK_TIMEOUT_MILLIS) {
                    service.handleDraftResult(attemptID, "timeout")
                }
            }
        }
        return true
    }

    /** Only the loaded conversation can receive a prompt, even if a view retains its session ID. */
    private fun promptSessionId(connection: OpenCodeServerConnection): String? {
        if (!pageLifecycle.loadSucceeded) return null
        if (
            OpenCodeServerProtocol.isRuneWebUi(connection.version) &&
                !pageLifecycle.receivesEvents(connection.generation)
        )
            return null
        return OpenCodeServerProtocol.promptSessionId(connection, currentPageUrl())
    }

    override fun captureDirectPromptTarget(
        panelGeneration: Long,
    ): OpenCodePromptTargetSnapshot? {
        if (
            isContentDisposed() ||
                !host.isCurrent(this) ||
                !TrustedProjects.isProjectTrusted(project)
        ) {
            return null
        }
        val connection = serverManager.getConnection() ?: return null
        val sessionID = promptSessionId(connection) ?: return null
        if (!displayedSession.acceptsPrompt(connection, sessionID)) return null
        return OpenCodePromptTargetSnapshot(
            panelGeneration,
            serverManager.backendId,
            connection,
            sessionID,
            pageLifecycle.promptRevision,
        )
    }

    /** Recheck the same panel, runtime, workspace and editor file at each dispatch boundary. */
    private fun promptTargetIsCurrent(
        target: OpenCodePromptTarget,
        expected: OpenCodePromptTargetSnapshot,
        file: OpenCodeProjectFile?,
    ): Boolean {
        if (
            isContentDisposed() ||
                project.isDisposed ||
                !host.isCurrent(this) ||
                pageLifecycle.promptRevision != expected.promptRevision ||
                displayedSession.displayedSessionID != expected.sessionID ||
                serverManager !== OpenCodeServerBackendRegistry.getInstance().backendFor(project)
        )
            return false
        return target.isCurrent(
            serverManager.backendId,
            serverManager.getConnection(),
            promptSessionId(target.connection),
            sandboxWorkspaceDirectory(),
            TrustedProjects.isProjectTrusted(project),
            file,
        )
    }

    override fun sendDirectPrompt(request: OpenCodeDirectPromptRequest): Boolean {
        val expected = request.target
        val prompt = request.prompt
        val kind = request.kind
        fun notify(message: String) = notifyOpenCodeDirectPrompt(project, kind, message)
        if (isContentDisposed() || !host.isCurrent(this)) return false
        val connection = serverManager.getConnection()
        if (connection == null) {
            notify(
                "Start this project's OpenCode server and open a conversation, then try again. No prompt was sent.",
            )
            return true
        }
        val currentSessionID = promptSessionId(connection)
        if (currentSessionID == null) {
            notify(
                "Open a conversation for this project in OpenCode Web Panel, then try again. No prompt was sent.",
            )
            return true
        }
        if (displayedSession.displayedSessionID != currentSessionID) {
            notify(
                "Wait for OpenCode to finish changing conversations, then try again. No prompt was sent.",
            )
            return true
        }
        if (
            !expected.matches(
                serverManager.backendId,
                connection,
                currentSessionID,
                pageLifecycle.promptRevision,
            ) || displayedSession.displayedSessionID != expected.sessionID
        ) {
            notify(
                "The conversation target changed. No prompt was sent; try again in the current conversation.",
            )
            return true
        }
        if (!TrustedProjects.isProjectTrusted(project)) {
            notify(
                "${kind.actionName} requires a trusted IDE project. Nothing was sent.",
            )
            return true
        }
        if (explanationInFlight) {
            notify(
                "OpenCode is still confirming the previous request. Wait before trying again; no additional prompt was sent.",
            )
            return true
        }
        val sessionID = expected.sessionID
        val workspaceDirectory = sandboxWorkspaceDirectory()
        val generation = explanationGeneration.incrementAndGet()
        explanationInFlight = true
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching {
                if (!TrustedProjects.isProjectTrusted(project)) {
                    OpenCodeSessionPromptResult.Failure.WORKSPACE_CHANGED
                } else {
                    val target =
                        resolveOpenCodePromptTarget(
                            serverManager.backendId,
                            connection,
                            sessionID,
                            workspaceDirectory,
                        )
                    if (target == null) {
                        OpenCodeSessionPromptResult.Failure.SESSION_NOT_VERIFIED
                    } else {
                        fun stillCurrent() =
                            explanationGeneration.get() == generation &&
                                promptTargetIsCurrent(target, expected, request.file)
                        OpenCodeServerProtocol.sendPromptToVerifiedSession(
                            target.connection,
                            target.sessionID,
                            target.directory,
                            prompt,
                            ::stillCurrent,
                            sameDirectory = target::sameDirectory,
                        )
                    }
                }
            }
                .onFailure { error ->
                    thisLogger().warn("Could not send an explanation prompt", error)
                }
                .getOrDefault(
                    OpenCodeSessionPromptResult.Failure.PROMPT_NOT_CONFIRMED,
                )
            ApplicationManager.getApplication().invokeLater {
                if (
                    explanationGeneration.get() != generation ||
                        isContentDisposed() ||
                        !host.isCurrent(this)
                ) {
                    return@invokeLater
                }
                explanationInFlight = false
                when (result) {
                    OpenCodeSessionPromptResult.Sent -> Unit
                    OpenCodeSessionPromptResult.Failure.INVALID_REQUEST ->
                        notify(
                            "The explanation request was invalid. Select a smaller region and try again. No prompt was sent.",
                        )
                    OpenCodeSessionPromptResult.Failure.UNSUPPORTED_SERVER ->
                        notify(
                            "This OpenCode version does not support ${kind.actionName}. Nothing was sent.",
                        )
                    OpenCodeSessionPromptResult.Failure.WORKSPACE_CHANGED ->
                        notify(
                            "Project trust or the conversation target changed. No prompt was sent; try again in the current trusted project.",
                        )
                    OpenCodeSessionPromptResult.Failure.SESSION_NOT_VERIFIED ->
                        notify(
                            "OpenCode could not verify this conversation's project and Location. No prompt was sent.",
                        )
                    OpenCodeSessionPromptResult.Failure.PROMPT_NOT_CONFIRMED ->
                        notify(
                            "OpenCode did not confirm the prompt. Check the conversation before trying again.",
                        )
                }
            }
        }
        return true
    }

    private fun refreshCommandMenus() {
        if (
            isContentDisposed() ||
                project.isDisposed ||
                serverManager.getWireProtocol() != OpenCodeWireProtocol.V2_CLI ||
                !OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals()
        )
            return
        OpenCodeProjectRuntime.getInstance(project).commands.warm(invalidate = true)
    }

    override fun sendCustomCommand(request: OpenCodeCustomCommandRequest): Boolean {
        val expected = request.target
        fun notify(message: String, type: NotificationType = NotificationType.WARNING) =
            notifyOpenCodeCustomCommand(project, message, type)
        if (isContentDisposed() || !host.isCurrent(this)) return false
        val connection = serverManager.getConnection()
        if (connection == null) {
            notify(
                "Start this project's OpenCode server and open a conversation, then try again. No command was sent.",
            )
            return true
        }
        val currentSessionID = promptSessionId(connection)
        if (currentSessionID == null) {
            notify(
                "Open a conversation for this project in OpenCode Web Panel, then try again. No command was sent.",
            )
            return true
        }
        if (
            displayedSession.displayedSessionID != currentSessionID ||
                !expected.matches(
                    serverManager.backendId,
                    connection,
                    currentSessionID,
                    pageLifecycle.promptRevision,
                ) ||
                displayedSession.displayedSessionID != expected.sessionID
        ) {
            notify(
                "The conversation target changed. No command was sent; try again in the current conversation.",
            )
            return true
        }
        if (!TrustedProjects.isProjectTrusted(project)) {
            notify("Custom commands require a trusted IDE project. Nothing was sent.")
            return true
        }
        if (customCommandInFlight) {
            notify(
                "OpenCode is still confirming the previous command. No additional command was sent.",
            )
            return true
        }

        val generation = customCommandGeneration.incrementAndGet()
        customCommandInFlight = true
        val workspaceDirectory = sandboxWorkspaceDirectory()
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching {
                if (!TrustedProjects.isProjectTrusted(project)) {
                    OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED
                } else {
                    val target =
                        resolveOpenCodePromptTarget(
                            serverManager.backendId,
                            connection,
                            expected.sessionID,
                            workspaceDirectory,
                        )
                    val catalog = OpenCodeProjectRuntime.getInstance(project).commands
                    val sources = catalog.current()
                    if (target == null || sources == null) {
                        OpenCodeCustomCommandSendResult.Failure.SESSION_NOT_VERIFIED
                    } else {
                        fun stillCurrent() =
                            customCommandGeneration.get() == generation &&
                                sources == catalog.current() &&
                                promptTargetIsCurrent(target, expected, request.file)
                        OpenCodeCustomCommandService.send(
                            target,
                            request.command,
                            request.arguments,
                            OpenCodeCustomCommandApprovalStore.getInstance(),
                            sources,
                            request.shellConfirmed,
                            ::stillCurrent,
                        )
                    }
                }
            }
                .onFailure { error ->
                    thisLogger().warn("Could not send an approved OpenCode command", error)
                }
                .getOrDefault(OpenCodeCustomCommandSendResult.Failure.PROMPT_NOT_CONFIRMED)
            ApplicationManager.getApplication().invokeLater {
                if (
                    customCommandGeneration.get() != generation ||
                        isContentDisposed() ||
                        !host.isCurrent(this)
                ) {
                    return@invokeLater
                }
                customCommandInFlight = false
                // A definition can disappear between confirmation and dispatch, before OpenCode
                // broadcasts its next registry update. Refresh shortcuts only, never the command.
                if (
                    (result == OpenCodeCustomCommandSendResult.Failure.NOT_DISCOVERED ||
                        result == OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED ||
                        result == OpenCodeCustomCommandSendResult.Failure.COMMAND_CHECK_FAILED) &&
                        serverManager.getConnection() == connection
                )
                    refreshCommandMenus()
                when (result) {
                    OpenCodeCustomCommandSendResult.Sent ->
                        notify(
                            "/${request.commandName} was sent to the current conversation.",
                            NotificationType.INFORMATION,
                        )
                    OpenCodeCustomCommandSendResult.Failure.NOT_DISCOVERED ->
                        notify(
                            "OpenCode hasn’t loaded /${request.commandName} for this project. Wait for the command list to refresh and try again. Nothing was sent.",
                        )
                    OpenCodeCustomCommandSendResult.Failure.SOURCE_CHANGED ->
                        notify(
                            "OpenCode could not verify the approved definition. Refresh commands in This Project and review the current revision. Nothing was sent.",
                        )
                    OpenCodeCustomCommandSendResult.Failure.APPROVAL_REQUIRED ->
                        notify(
                            "This command revision needs approval in project settings. Nothing was sent.",
                        )
                    OpenCodeCustomCommandSendResult.Failure.WORKSPACE_CHANGED ->
                        notify(
                            "Project trust, the command, or the conversation target changed. Nothing was sent; try again.",
                        )
                    OpenCodeCustomCommandSendResult.Failure.INVALID_REQUEST ->
                        notify(
                            "Review the command and its arguments, then try again. Nothing was sent.",
                        )
                    OpenCodeCustomCommandSendResult.Failure.UNSUPPORTED_SERVER ->
                        notify("Custom commands require OpenCode 2.x. Nothing was sent.")
                    OpenCodeCustomCommandSendResult.Failure.COMMAND_CHECK_FAILED ->
                        notify(
                            "Could not verify commands for this project. Check the OpenCode connection and try again. Nothing was sent.",
                        )
                    OpenCodeCustomCommandSendResult.Failure.SESSION_NOT_VERIFIED ->
                        notify(
                            "OpenCode could not verify this conversation's project and Location. Nothing was sent.",
                        )
                    OpenCodeCustomCommandSendResult.Failure.PROMPT_NOT_CONFIRMED ->
                        notify(
                            "OpenCode did not confirm /${request.commandName}. Check the conversation before trying again; the command is not retried automatically.",
                        )
                }
            }
        }
        return true
    }

    private fun scheduleFlushPendingChatInput(
        delayMillis: Int = OpenCodeChatInputService.COMPOSER_DELAY_MILLIS,
    ) {
        val service = OpenCodeChatInputService.getInstance(project)
        addAlarmRequest(openProjectAlarm, delayMillis) { service.dispatchPending() }
    }

    /**
     * The page can load before project registration finishes. Retry on load or when the user
     * returns to the panel, without navigating away from the displayed chat.
     */
    private fun retryMissingLocation(document: Long, attempt: Int = 0) {
        if (!serverManager.ownsProcess || !host.isCurrent(this) || isContentDisposed()) return
        val target = serverManager.getConnection() ?: return
        val check = pageLifecycle.beginLocationCheck(document, target) ?: return
        locationAlarm.cancelAllRequests()
        addAlarmRequest(locationAlarm, LOCATION_RETRY_DELAYS[attempt]) {
            try {
                if (pageLifecycle.documentRevision == document)
                    serverManager.recoverLocation(target)
            } finally {
                // Release waiting drafts even when registration is unavailable or cancelled.
                ApplicationManager.getApplication().invokeLater {
                    if (
                        !pageLifecycle.finishLocationCheck(check) ||
                            isContentDisposed() ||
                            !host.isCurrent(this)
                    )
                        return@invokeLater
                    val current = serverManager.getConnection() ?: return@invokeLater
                    if (!target.sameProcess(current) || pageLifecycle.documentRevision != document)
                        return@invokeLater
                    if (current.needsLocation && attempt < LOCATION_RETRY_DELAYS.lastIndex) {
                        retryMissingLocation(document, attempt + 1)
                        return@invokeLater
                    }
                    if (!current.needsLocation) {
                        localStorageBridge.installSync(currentPageUrl())
                        if (OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals())
                            OpenCodeProjectRuntime.getInstance(project).commands.warm()
                        recheckDisplayedSession(invalidateNavigation = false)
                        interruptedSessionRecovery.checkAndContinue()
                    }
                    scheduleFlushPendingChatInput(0)
                }
            }
        }
    }

    override val component: JComponent
        get() = contentPanel

    override val preferredFocus: JComponent
        get() =
            when {
                startupErrorPanel.component.isVisible -> startupErrorPanel.preferredFocus
                lifecycleStatusPanel.cancelButton.isVisible -> lifecycleStatusPanel.cancelButton
                idleCard.component.isVisible && idleCard.startButton.isVisible ->
                    idleCard.startButton
                else -> browser.component
            }

    override fun onHostChanged() {
        if (isContentDisposed()) return
        runCatching { browser.cefBrowser.notifyScreenInfoChanged() }
        browserFocusSync.reassertIfFocused()
        systemNotifications.browserAddressChanged()
    }

    fun onPanelShown() {
        if (isContentDisposed()) return
        if (pageLifecycle.loadSucceeded) retryMissingLocation(pageLifecycle.documentRevision)
        if (displayedSession.needsLookup()) retrySessionLookup()
        if (serverManager is OpenCodeSharedServiceBackend && !panelBackendIsStale())
            serverManager.panelShown(project)
    }

    private fun updateLifecycleIndicator(
        state: OpenCodeServerLifecycleState = serverManager.getLifecycleState(),
    ) {
        if (state != OpenCodeServerLifecycleState.RUNNING) {
            resetAgentStatusTracking()
        }
        val sbx = serverManager as? SbxOpenCodeServerBackend
        val starting = state.starting
        val progress = serverManager.getStartupProgress()
        val loggingEnabled = OpenCodeSettingsState.getInstance().enableServerLogs
        val logAvailable = loggingEnabled && serverManager.hasCurrentServerLog()
        if (starting || state == OpenCodeServerLifecycleState.STOPPED) {
            idleCard.show(
                state,
                stage = sbx?.startupStage(),
                progress = progress,
                shared = !serverManager.ownsProcess,
                logAvailable = logAvailable,
            )
            showCenterCard(IDLE_CARD)
        } else {
            idleCard.stopProgressAnimation()
        }
        val now = System.currentTimeMillis()
        val storedRecovery = lastPanelRecovery ?: sbx?.lastRecoveryNotice()
        val recovery =
            visibleRecoveryNotice(
                storedRecovery,
                state,
                pageLifecycle.painted,
                pageLifecycle.loadInProgress,
                now,
            )
        if (storedRecovery != null && recovery == null) lastPanelRecovery = null
        val model =
            OpenCodeLifecycleStripModel(
                state = state,
                pageOpening =
                    shouldShowPageOpeningStatus(
                        pageLifecycle.loadInProgress,
                        pageLifecycle.painted,
                    ),
                cancelled = sbx?.lastFailure() == SbxFailureKind.CANCELLED,
                stage = progress?.stage ?: sbx?.startupStage(),
                elapsedMillis = if (starting) progress?.elapsedMillis else null,
                recovery = recovery,
                progress = if (starting) progress else null,
                loggingEnabled = loggingEnabled,
                logAvailable = logAvailable,
                shared = !serverManager.ownsProcess,
                retrying =
                    (serverManager as? OpenCodeSharedServiceBackend)?.state?.retrying == true,
            )
        val relayout = lifecycleStatusPanel.update(model, now)
        stripTickAlarm.cancelAllRequests()
        if (shouldTickLifecycleStrip(model)) {
            addAlarmRequest(stripTickAlarm, 1_000) {
                if (!isContentDisposed()) updateLifecycleIndicator()
            }
        }
        if (relayout) {
            contentPanel.revalidate()
            contentPanel.repaint()
        }
    }

    private fun notePanelRecovery(reason: String) {
        lastPanelRecovery = OpenCodeRecoveryNotice(reason, System.currentTimeMillis())
    }

    private fun applyHostLook() {
        val background = UIUtil.getPanelBackground()
        fun paint(component: JComponent) {
            component.isOpaque = true
            component.background = background
        }
        paint(contentPanel)
        paint(centerCardPanel)
        paint(idleCard.component)
        paint(browser.component)
    }

    private fun warnIfOpenCodeVersionIsUnsupported() {
        if (project.isDisposed || !serverManager.ownsProcess) return
        // A 2.x sandbox can upgrade in the VM (npm release) or reset to Docker's latest image,
        // unless the spec pins one.
        val spec =
            if (OpenCodeServerBackend.isNative(serverManager.backendId)) null
            else sandboxSpec(project)
        val dockerKit = spec?.openCodeVersion == SbxOpenCodeVersion.V2 && spec.openCodeImage == null
        OpenCodeReleaseUpdates.checkAndIndicate(
            project,
            serverManager.getServerVersion(),
            dockerImage = dockerKit,
        ) {
            if (!isContentDisposed()) host.updateHeading()
        }
        warnIfSandboxCreateIsStale()
        val group =
            NotificationGroupManager.getInstance()
                .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID) ?: return
        val installedVersion = serverManager.consumeUnsupportedServerVersionWarning()
        if (installedVersion != null) {
            group
                .createNotification(
                    "OpenCode update required",
                    "OpenCode Web Panel requires OpenCode ${OpenCodeServerProtocol.MINIMUM_SUPPORTED_OPENCODE_VERSION} or later. " +
                        "Installed version: ${StringUtil.escapeXmlEntities(installedVersion)}.",
                    NotificationType.WARNING,
                )
                .notify(project)
        }
        if (!serverManager.consumeV2ProtocolWarning()) return
        group
            .createNotification(
                "Permission requests may not appear",
                "This OpenCode version may not show permission requests in the IDE. " +
                    "Update the OpenCode Web Panel plugin when a matching release is available.",
                NotificationType.WARNING,
            )
            .notify(project)
    }

    private fun warnIfSandboxCreateIsStale() {
        if (project.isDisposed) return
        val sandbox = serverManager as? SbxOpenCodeServerBackend ?: return
        val reasons = sandbox.consumeCreateStaleWarning()
        if (reasons.isEmpty()) return
        val group =
            NotificationGroupManager.getInstance()
                .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID) ?: return
        val detail = StringUtil.escapeXmlEntities(reasons.joinToString("; "))
        val retention =
            OpenCodeServerBackendRegistry.getInstance()
                .directoryFor(project)
                ?.let(::sandboxSessionRetentionSummary)
                .orEmpty()
        val notification =
            group.createNotification(
                "Sandbox settings pending",
                "Pending changes: $detail. Reset Sandbox recreates the VM to apply them. $retention",
                NotificationType.WARNING,
            )
        notification.addAction(
            object : NotificationAction("Reset Sandbox") {
                override fun actionPerformed(
                    e: com.intellij.openapi.actionSystem.AnActionEvent,
                    notification: com.intellij.notification.Notification,
                ) {
                    notification.expire()
                    if (project.isDisposed || panelBackendIsStale()) return
                    requestOpenCodeSandboxAction(project, sandbox) {
                        confirmOpenCodeSandboxReset(project, it)
                    }
                }
            },
        )
        notification.notify(project)
    }

    override fun restartServer(expected: OpenCodeServerBackend?) {
        ApplicationManager.getApplication().invokeLater {
            if (host.isDisposed) return@invokeLater
            if (expected != null && openCodeBackend(project) !== expected) return@invokeLater
            // Resolve again after the EDT hop: a replacement may have finished in the meantime.
            if (!host.isCurrent(this)) {
                OpenCodeProjectRuntime.getInstance(project).restart(expected)
                return@invokeLater
            }
            if (isContentDisposed()) return@invokeLater
            // A plain Start after Stop keeps the parked browser.
            val replace =
                panelBackendIsStale() ||
                    (serverManager.ownsProcess &&
                        serverManager.getLifecycleState().manualStartState() ==
                            OpenCodeServerLifecycleState.RESTARTING)
            restartOpenCodeServer()
            if (replace) schedulePanelReplacement()
        }
    }

    private fun restartOpenCodeServer() = startAndLoadContent(manual = true)

    override fun checkAndLoadContent() = startAndLoadContent(manual = false)

    private fun startAndLoadContent(manual: Boolean) {
        if (isContentDisposed()) return
        if (panelBackendIsStale()) {
            schedulePanelReplacement()
            return
        }
        // A manual Connect rechecks the registration; only opening a panel can auto-start a
        // service.
        val start = if (manual) serverManager::restartServer else serverManager::ensureStarted
        // A server generation may change during launch. Only the latest request owns this panel.
        val request = Any()
        pendingServerStart = request
        start(
            project,
            sandboxWorkspaceDirectory(),
            { !isContentDisposed() && host.isCurrent(this) && pendingServerStart === request },
            {
                pendingServerStart = null
                warnIfOpenCodeVersionIsUnsupported()
                loadProjectPage()
            },
            {
                pendingServerStart = null
                val current = serverManager.getLifecycleState()
                if (shouldShowStartupError(current)) showErrorInBrowser()
                else reloadContentAfterRecovery(current)
            },
        )
    }

    /**
     * Reloads the embedded OpenCode web UI (the SPA) in place without touching the server, so a
     * glitchy or stale page can be refreshed without interrupting sessions in this or any other
     * project's panel. Falls back to a full load when nothing valid is currently shown (the server
     * was down or the page was cleared to about:blank).
     */
    fun reloadOpenCodePage() {
        if (isContentDisposed()) return
        val serverUrl = serverManager.getBrowserUrl()
        if (serverUrl == null && !serverManager.ownsProcess) return
        if (
            serverUrl == null ||
                loadedServerRootUrl == null ||
                !OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, browser.cefBrowser.url)
        ) {
            checkAndLoadContent()
            return
        }
        thisLogger().info("Reloading OpenCode page")
        applyBrowserZoom()
        beginPageLoad(reloadTarget())
        ensureCefBrowser()
        loadAfterDocumentStartScripts(serverUrl) {
            browser.cefBrowser.reload()
            armPageLoadWatchdog(serverUrl)
        }
    }

    /**
     * Escape hatch for corrupted OpenCode web state: clears the IDE-side mirrored localStorage
     * snapshot and the page's local/session storage, then reloads. This is the recovery path for a
     * bad persisted value — e.g. a mirrored snapshot that would otherwise be restored on every
     * load, or a seeded project state the SPA can no longer read. The browser profile is shared by
     * every project's panel, so the effect is application-wide by design.
     */
    fun resetOpenCodeWebState() {
        if (isContentDisposed()) return
        OpenCodeSettingsState.getInstance().setLocalStorageSnapshot(serverManager.backendId, "{}")
        val serverUrl = serverManager.getBrowserUrl()
        if (serverUrl != null && isBrowserOnOpenCodeServerPage(serverUrl)) {
            browser.cefBrowser.executeJavaScript(
                OpenCodeBrowserSnippets.buildClearOpenCodeWebStateScript(),
                OpenCodeServerProtocol.buildServerRootUrl(serverUrl),
                0,
            )
        }
        reloadOpenCodePage()
    }

    /**
     * Reloads the OpenCode page after the server recovered without this panel's involvement, e.g.
     * an automatic health-check restart or a restart initiated from another project window. Without
     * this, the panel would stay on the idle card installed by [clearStaleBrowserPage].
     */
    private fun reloadContentAfterRecovery(state: OpenCodeServerLifecycleState) {
        if (
            state != OpenCodeServerLifecycleState.RUNNING ||
                pendingServerStart != null ||
                !host.isCurrent(this)
        )
            return
        val connection = serverManager.getConnection() ?: return
        if (serverManager is OpenCodeSharedServiceBackend && !serverManager.verified(project)) {
            // Another IDE project can keep this Location running after our own alias moved.
            if (panelBackendIsStale()) {
                schedulePanelReplacement()
                return
            }
            clearStaleBrowserPage(OpenCodeServerLifecycleState.FAILED)
            startupErrorPanel.showFailure(
                OpenCodeSettingsState.getInstance().executablePath(),
                failureMessage =
                    "The OpenCode directory changed. Check the directory in This Project and reconnect.",
                shared = true,
            )
            showCenterCard(ERROR_CARD)
            return
        }
        val loaded = loadedServerRootUrl
        if (loaded != null && loadedServerGeneration == connection.generation) {
            if (OpenCodeServerProtocol.isOpenCodeServerPage(connection.browserUrl, loaded)) return
            // A live sandbox remap changes the origin without replacing serve. Every attached
            // panel follows its own verified conversation. Never start a server from this event.
            if (serverManager is SbxOpenCodeServerBackend) {
                if (panelBackendIsStale()) return
                val page = currentPageUrl()
                val session =
                    if (
                        pageLifecycle.loadSucceeded &&
                            OpenCodeServerProtocol.isOpenCodeServerPage(loaded, page)
                    )
                        displayedSession.sessionForPortChange(connection, page)
                    else null
                clearDisplayedSession()
                loadProjectPageAt(connection, session)
                return
            }
        }
        if (panelBackendIsStale()) schedulePanelReplacement()
        else {
            warnIfOpenCodeVersionIsUnsupported()
            loadProjectPage()
        }
    }

    // A fast external restart can publish RESTARTING and RUNNING before the EDT handles either.
    private var loadedServerGeneration = 0L

    /**
     * Handles a failed main-frame load of the OpenCode page (e.g. the server died between health
     * checks and the browser shows a connection error). Verifies the server immediately: reloads on
     * a transient failure, or triggers the regular restart recovery right away.
     */
    private fun recoverFromLoadError(reason: String) {
        if (!host.beginBrowserRecovery(this)) return
        notePanelRecovery("page failed to load ($reason)")
        thisLogger().warn("OpenCode page failed to load ($reason); verifying server health")
        reloadWhenHealthy()
    }

    private fun reloadWhenHealthy(failedRouteRevision: Long? = null) {
        val revision = pageLifecycle.documentRevision
        serverManager.verifyServerNow(
            callbackActive = {
                !isContentDisposed() &&
                    pageLifecycle.documentRevision == revision &&
                    (failedRouteRevision == null ||
                        pageLifecycle.browserRevision == failedRouteRevision)
            },
            onHealthy = {
                if (
                    serverManager is OpenCodeSharedServiceBackend &&
                        !serverManager.verified(project)
                )
                    reloadContentAfterRecovery(serverManager.getLifecycleState())
                else reloadOpenCodePageOrLoad()
            },
        )
    }

    /** Resolve ownership on the EDT: a callback can outlive its browser or precede installation. */
    private fun recoverFromRendererCrash() {
        ApplicationManager.getApplication().invokeLater {
            if (!isContentDisposed()) host.rendererTerminated(this)
        }
    }

    /**
     * Dispose this panel and install a fresh JCEF browser. Deferred so a message-bus handler is not
     * disposing itself mid-delivery. Stop→Start must not call this.
     */
    private fun schedulePanelReplacement(load: Boolean = true) {
        if (isContentDisposed() || panelReplacementScheduled) return
        panelReplacementScheduled = true
        ApplicationManager.getApplication().invokeLater {
            try {
                if (isContentDisposed() || !host.isCurrent(this)) return@invokeLater
                host.resetBrowserRecovery()
                host.replacePanel(load)
            } finally {
                panelReplacementScheduled = false
            }
        }
    }

    /** Reload only when CEF is already on the live server page; otherwise a full load. */
    private fun reloadOpenCodePageOrLoad() {
        val serverUrl = serverManager.getBrowserUrl()
        if (serverUrl != null && isBrowserOnOpenCodeServerPage(serverUrl)) {
            beginPageLoad(reloadTarget())
            ensureCefBrowser()
            loadAfterDocumentStartScripts(serverUrl) {
                browser.cefBrowser.reloadForRecovery()
                armPageLoadWatchdog(serverUrl)
            }
        } else {
            loadProjectPage()
        }
    }

    /**
     * Watchdog reload for a silently stalled page: plain CEF reload (never `loadHTML`), so no new
     * resource-map entries accumulate and the shared profile stays the same. The in-place reload is
     * the cheap first step before the watchdog escalates to a panel recreation.
     */
    private fun reloadStalledOpenCodePage() {
        if (isContentDisposed()) return
        val serverUrl = serverManager.getBrowserUrl() ?: return
        notePanelRecovery("stalled renderer heartbeat")
        thisLogger().info("Reloading stalled OpenCode page")
        rendererWatchdog.noteReloadedForStall()
        beginPageLoad(reloadTarget())
        ensureCefBrowser()
        loadAfterDocumentStartScripts(serverUrl) {
            browser.cefBrowser.reload()
            armPageLoadWatchdog(serverUrl)
        }
    }

    /**
     * The watchdog gave up after the recreate budget was spent. The panel itself may still be
     * frozen; make the failure card the way out so the user has a Retry instead of a dead view.
     */
    private fun showRendererGiveUpCard() {
        host.showFailure()
    }

    private fun loadProjectPage() {
        if (isContentDisposed()) return
        val connection = serverManager.getConnection() ?: return
        val serverUrl = connection.browserUrl
        // Home, never a restored ses_ — OpenCode 2 404s missing ids as "cannot be found".
        // The id-less /server/<key>/session shell mounts chrome but leaves <main> empty.
        thisLogger().info("Loading OpenCode project page")
        thisLogger()
            .info(
                "jcef loadProjectPage backend=${serverManager.backendId} server=$serverUrl current=${safeBrowserUrl()} created=$cefBrowserCreated queries=${allJsQueries().count { it.isAvailable }}/${allJsQueries().size}",
            )
        openProjectScriptScheduled = false
        pageLifecycle.forgetTarget()
        // No pre-load script scheduling here: onLoadStart cancels the alarm and resets the
        // per-page flags anyway, and onLoadStart/onLoadEnd (re)schedule everything for the new
        // document. The resets above only cover the case where the load never starts.
        injections.resetScheduled()
        openProjectAlarm.cancelAllRequests()
        applyBrowserZoom()
        // Events that fired before this panel started caring never reached the tracker.
        agentStatusTracker.seed()

        loadProjectPageAt(connection, sessionId = null)
    }

    private fun loadProjectPageAt(connection: OpenCodeServerConnection, sessionId: String?) {
        if (isContentDisposed()) return
        val serverUrl = connection.browserUrl
        val url =
            OpenCodeServerProtocol.buildServerSessionUrl(
                serverUrl,
                sessionId,
                connection.version,
                openCodeServerDirectory(connection),
            )
        loadedServerRootUrl = url
        loadedServerGeneration = connection.generation
        showCenterCard(BROWSER_CARD)
        beginPageLoad(url)
        ensureCefBrowser()
        loadAfterDocumentStartScripts(serverUrl) {
            if (!connection.sameProcess(serverManager.getConnection()))
                return@loadAfterDocumentStartScripts
            // Same host:port after Stop (fixed port) is a CEF no-op if we only loadURL again.
            // Explicitly reload the dead document; a new port takes the loadURL path.
            val current = browser.cefBrowser.url
            thisLogger().info("jcef navigate target=$url current=$current")
            if (OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(serverUrl, current, url)) {
                browser.cefBrowser.reloadForRecovery()
            } else {
                loadBrowserUrl(url, current)
            }
            thisLogger().info("jcef navigate issued current=${safeBrowserUrl()}")
            armPageLoadWatchdog(serverUrl)
        }
    }

    private fun loadBrowserUrl(url: String, current: String? = browser.cefBrowser.url) {
        // Stop resets page readiness but keeps the browser. JBCefBrowser can still suppress a
        // return to the original URL after a session change. Only a cold browser needs its queue.
        if (serverManager.ownsProcess && current.isNullOrBlank()) browser.loadURL(url)
        else browser.cefBrowser.loadURL(url)
    }

    private fun installDocumentStartScripts(serverUrl: String): CompletableFuture<Boolean> {
        val script = injections.documentStartScript(serverUrl)
        val guarded =
            OpenCodeDocumentStartInjector.guardForOrigin(
                script,
                OpenCodeServerProtocol.buildServerRootUrl(serverUrl),
            )
        return documentStartInjector.installAsync(
            guarded,
            bypassServiceWorker = !serverManager.ownsProcess,
        )
    }

    private fun loadAfterDocumentStartScripts(
        serverUrl: String,
        cancelIfDocumentRevisionChanges: Long? = null,
        load: () -> Unit,
    ) {
        val generation = pageLifecycle.invalidatePendingLoad()
        val waitMillis =
            if (documentStartInjector.hasInstalledScript()) {
                DOCUMENT_START_INSTALL_TIMEOUT_MILLIS
            } else {
                OpenCodePageLoadWatchdog.DOCUMENT_START_WAIT_BEFORE_LOAD_MILLIS
            }
        val timeout =
            CompletableFuture.supplyAsync(
                { false },
                CompletableFuture.delayedExecutor(waitMillis, TimeUnit.MILLISECONDS),
            )
        val install = runCatching {
            installDocumentStartScripts(serverUrl)
        }
            .getOrElse { error ->
                thisLogger()
                    .info("Could not start OpenCode document-start install: ${error.message}")
                CompletableFuture.completedFuture(false)
            }
        install
            .thenCombine(syncBrowserColorScheme()) { installed, _ -> installed }
            .applyToEither(timeout) { it }
            .whenComplete { installed, error ->
                if (error != null) {
                    thisLogger().info("OpenCode document-start install failed: ${error.message}")
                } else if (!installed) {
                    thisLogger()
                        .info(
                            "OpenCode document-start script was unavailable; using onLoadStart fallback",
                        )
                }
                ApplicationManager.getApplication().invokeLater {
                    if (
                        isContentDisposed() ||
                            !pageLifecycle.acceptsPendingLoad(
                                generation,
                                cancelIfDocumentRevisionChanges,
                            )
                    )
                        return@invokeLater
                    if (serverManager.getBrowserUrl() != serverUrl) return@invokeLater
                    val keepCurrent =
                        OpenCodeDocumentStartInjector.shouldKeepCurrentPage(
                            installed = installed == true,
                            hasInstalledScript = documentStartInjector.hasInstalledScript(),
                            currentPageIsOpenCode =
                                OpenCodeServerProtocol.isOpenCodeServerPage(
                                    serverUrl,
                                    browser.cefBrowser.url,
                                ),
                        )
                    if (keepCurrent) {
                        thisLogger()
                            .warn(
                                "Keeping the current OpenCode page because its document-start script could not be replaced",
                            )
                        pageLifecycle.keepCurrentPage()
                        updateLifecycleIndicator()
                        return@invokeLater
                    }
                    pageLifecycle.willNavigate()
                    load()
                }
            }
    }

    private fun ensureCefBrowser() {
        if (!cefBrowserCreated) {
            browser.createImmediately()
            cefBrowserCreated = true
        }
    }

    override fun prepareBrowserForReplacement(): CompletableFuture<Unit> {
        cefBrowserCreated = true
        thisLogger()
            .info(
                "jcef prepare replacement queries=${allJsQueries().count { it.isAvailable }}/${allJsQueries().size}",
            )
        return createOpenCodeBrowserBeforeReplacement(browser).thenApply {
            thisLogger().info("jcef replacement browser created url=${safeBrowserUrl()}")
        }
    }

    private fun safeBrowserUrl(): String {
        return runCatching { browser.cefBrowser.url }.getOrDefault("<unavailable>")
    }

    /**
     * Hides the Opening strip without treating the document as loaded for the renderer watchdog.
     */
    private fun dismissPageOpeningStatus(pageUrl: String?) {
        val serverUrl = serverManager.getBrowserUrl()
        if (!OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, pageUrl)) return
        if (!pageLifecycle.loadInProgress) return
        clearPageLoadWatchdog()
        updateLifecycleIndicator()
    }

    private fun clearPageLoadWatchdog() {
        pageLifecycle.dismissOpening()
        pageLoadWatchdogAlarm.cancelAllRequests()
    }

    private fun beginPageLoad(targetUrl: String? = null, resetRetryBudget: Boolean = true) {
        pageLifecycle.begin(targetUrl, resetRetryBudget)
        updateLifecycleIndicator()
    }

    private fun armPageLoadWatchdog(serverUrl: String) {
        val token = pageLifecycle.armWatchdog()
        // Own alarm: onLoadStart cancels openProjectAlarm. Arming cannot undo onLoadEnd.
        pageLoadWatchdogAlarm.cancelAllRequests()
        addAlarmRequest(pageLoadWatchdogAlarm, PAGE_LOAD_WATCHDOG_MILLIS) {
            when (pageLifecycle.timeout(token)) {
                OpenCodePageLifecycle.Timeout.NONE -> return@addAlarmRequest
                OpenCodePageLifecycle.Timeout.GAVE_UP -> {
                    thisLogger()
                        .warn(
                            "OpenCode page failed to load after ${OpenCodePageLoadWatchdog.MAX_RETRIES} retries",
                        )
                    updateLifecycleIndicator()
                    return@addAlarmRequest
                }
                OpenCodePageLifecycle.Timeout.RETRY -> Unit
            }
            thisLogger()
                .warn(
                    "OpenCode page load timed out; retrying (${pageLifecycle.retryCount}/${OpenCodePageLoadWatchdog.MAX_RETRIES})",
                )
            val liveUrl = serverManager.getBrowserUrl()
            if (liveUrl != serverUrl) return@addAlarmRequest
            val target =
                OpenCodePageLoadWatchdog.retryTarget(
                    liveUrl,
                    pageLifecycle.targetUrl,
                    browser.cefBrowser.url,
                )
            val stalledDocumentRevision = pageLifecycle.documentRevision
            beginPageLoad(target, resetRetryBudget = false)
            ensureCefBrowser()
            loadAfterDocumentStartScripts(
                liveUrl,
                cancelIfDocumentRevisionChanges = stalledDocumentRevision,
            ) {
                // JBCefBrowser coalesces duplicate requested URLs. The timed-out request is
                // still recorded as loading, so retry through raw CEF after cancelling it.
                browser.cefBrowser.stopLoad()
                browser.cefBrowser.loadURL(target)
                armPageLoadWatchdog(liveUrl)
            }
        }
    }

    private fun clearStaleBrowserPage(state: OpenCodeServerLifecycleState) {
        if (
            state != OpenCodeServerLifecycleState.STOPPED &&
                state != OpenCodeServerLifecycleState.FAILED &&
                state != OpenCodeServerLifecycleState.RESTARTING
        ) {
            return
        }
        loadedServerRootUrl = null
        clearDisplayedSession()
        pageLifecycle.reset()
        pageLoadWatchdogAlarm.cancelAllRequests()
        openProjectAlarm.cancelAllRequests()
        if (serverManager.ownsProcess) {
            runCatching { browser.cefBrowser.stopLoad() }
        } else if (state != OpenCodeServerLifecycleState.RESTARTING && cefBrowserCreated) {
            // A shared SPA would otherwise keep its own SSE and auto-approval active after
            // Disconnect. A preceding stopLoad can cancel this navigation in OOP JCEF.
            runCatching { browser.cefBrowser.loadURL("data:text/html,Disconnected") }
        }
        if (shouldHideEmbeddedPage(state)) {
            idleCard.show(state, shared = !serverManager.ownsProcess)
            showCenterCard(IDLE_CARD)
        }
    }

    private fun applyBrowserZoom(
        zoomPercent: Int = OpenCodeSettingsState.getInstance().uiZoomPercent,
    ) {
        if (browser.cefBrowser.isSplitBrowser()) return
        val zoomPercent = OpenCodeSettingsState.sanitizeUiZoomPercent(zoomPercent)
        browser.cefBrowser.zoomLevel = OpenCodeServerProtocol.toCefZoomLevel(zoomPercent)
    }

    private fun isOpenCodeProjectDestination(frameUrl: String?): Boolean {
        val serverUrl = serverManager.getBrowserUrl() ?: return false
        if (!OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, frameUrl)) return false
        val projectDirectory = openCodeServerDirectory()?.takeIf { it.isNotBlank() } ?: return true
        // Directoryless routes (/server/<id>/session..., /new-session) do not reveal which
        // project they show, so they are NOT accepted as a destination here: the open-project
        // script must keep running and decide in-page against the SPA's own project state.
        // Blanket-accepting them stranded panels on another project's workspace, e.g. after a
        // project-directory rename or when another IDE project used the shared browser
        // profile last.
        return OpenCodeHostPaths.sameServerDirectory(
            serverManager.backendId,
            OpenCodeServerProtocol.routeDirectoryFromUrl(frameUrl),
            projectDirectory,
        )
    }

    /**
     * True when the browser is on a session-less project shell (legacy `/encodedDir/session` or
     * 1.18 `/server/<key>/session` without an id). The open-project script must keep running there
     * so it can seed the project and navigate to a concrete session when one is known.
     */
    private fun isOpenCodeProjectRootRoute(frameUrl: String?): Boolean {
        val serverUrl = serverManager.getBrowserUrl() ?: return false
        if (!OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, frameUrl)) return false
        val route = frameUrl?.let(OpenCodeServerProtocol::navigationRoute) ?: return false
        if (route.sessionID != null) return false
        val path = runCatching { java.net.URI(frameUrl).path?.trimEnd('/') }.getOrNull().orEmpty()
        if (path.endsWith("/session") && path.contains("/server/")) return true
        val projectDirectory = openCodeServerDirectory()?.takeIf { it.isNotBlank() } ?: return false
        val projectUrl = OpenCodeServerProtocol.buildProjectUrl(serverUrl, projectDirectory)
        return frameUrl.trimEnd('/') == projectUrl.trimEnd('/')
    }

    private fun scheduleOpenProjectScript() {
        if (openProjectScriptScheduled) return

        val serverUrl = serverManager.getBrowserUrl() ?: return
        val script = injections.buildOpenProjectSeed(serverUrl) ?: return
        openProjectScriptScheduled = true
        val rootUrl = OpenCodeServerProtocol.buildServerRootUrl(serverUrl)
        scriptScheduler.schedule(script, rootUrl) {
            val frameUrl = currentPageUrl()
            if (!OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, frameUrl))
                return@schedule false
            val onProjectRootRoute = isOpenCodeProjectRootRoute(frameUrl)
            val onProjectDestination = isOpenCodeProjectDestination(frameUrl)
            !onProjectDestination || onProjectRootRoute
        }
    }

    /**
     * Applies a status transition reported by [agentStatusTracker] to the tool-window badge. Runs
     * on the event-stream reader thread or a pooled thread; the badge update dispatches to the EDT
     * itself. File/VCS refresh is handled separately by [workspaceRefreshCoordinator] so it works
     * even when the badge is disabled.
     */
    private fun onAgentStatusChanged(state: String, presentationRevision: Long) {
        ApplicationManager.getApplication().invokeLater {
            if (isContentDisposed()) return@invokeLater
            if (!OpenCodeSettingsState.getInstance().showAgentStatusBadge) return@invokeLater
            if (!agentStatusTracker.isCurrentPresentation(state, presentationRevision))
                return@invokeLater
            applyAgentStatusBadgeIcon(state)
        }
    }

    /** Resets the visible badge without touching tracked state; the watchdog still reads it. */
    private fun resetAgentStatusBadge() {
        if (isContentDisposed()) return
        applyAgentStatusBadgeIcon(OpenCodeAgentStatusState.IDLE)
    }

    private fun applyAgentStatusBadgeIcon(state: String) {
        if (host.isCurrent(this)) host.updateAgentStatus(state, toolWindowIconSupplier)
    }

    /** Server stopped or the directory changed — tracked state no longer applies to this panel. */
    private fun resetAgentStatusTracking() {
        if (isContentDisposed()) return
        agentStatusTracker.reset()
        resetAgentStatusBadge()
    }

    /**
     * Enables or disables the visible badge. The tracker's state must survive a disable: the
     * renderer watchdog reads its busy flag to stretch stall timeouts during an agent turn.
     */
    private fun applyAgentStatusBadge(enabled: Boolean) {
        if (!enabled) {
            resetAgentStatusBadge()
            return
        }
        applyAgentStatusBadgeIcon(agentStatusTracker.currentState())
        agentStatusTracker.seed()
    }

    private fun isBrowserOnOpenCodeServerPage(serverUrl: String): Boolean {
        return OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, browser.cefBrowser.url)
    }

    /**
     * Applies the mirrored page cursor to the whole browser component tree: in off-screen rendering
     * the deepest Swing component under the pointer decides the visible cursor, and the platform
     * may have left a stale cursor on it.
     */
    private fun resetMirroredBrowserCursor() {
        browserCursorEpoch.incrementAndGet()
        applyBrowserCursor(Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR))
    }

    private fun applyBrowserCursor(cursor: Cursor) {
        fun apply(component: Component) {
            component.cursor = cursor
            if (component is Container) component.components.forEach(::apply)
        }
        apply(browser.component)
    }

    private fun applyIdeThemeSync() {
        if (isContentDisposed()) return
        val serverUrl = serverManager.getBrowserUrl() ?: return
        if (pageLifecycle.loadInProgress || isBrowserOnOpenCodeServerPage(serverUrl)) {
            syncBrowserColorScheme()
        }
    }

    private fun syncBrowserColorScheme(): CompletableFuture<Boolean> {
        val dark =
            if (OpenCodeSettingsState.getInstance().syncThemeWithIde) {
                LafManager.getInstance().currentUIThemeLookAndFeel?.isDark == true
            } else null
        return documentStartInjector.setColorScheme(dark)
    }

    /** Code navigation piggybacks on file-link navigation, so a toggle here re-applies both. */
    private fun applyFileLinkNavigation(enabled: Boolean) {
        injections.codeNavigationFeature.scheduled = false
        injections.applyFeature(injections.fileLinkFeature, enabled)
        if (enabled && OpenCodeSettingsState.getInstance().enableCodeNavigation) {
            injections.applyFeature(injections.codeNavigationFeature, enabled = true)
        }
    }

    private fun navigateFromNotification(targetUrl: String) {
        openProjectScriptScheduled = false
        openProjectAlarm.cancelAllRequests()
        val serverUrl = serverManager.getBrowserUrl() ?: return
        beginPageLoad(targetUrl)
        ensureCefBrowser()
        loadAfterDocumentStartScripts(serverUrl) {
            loadBrowserUrl(targetUrl)
            armPageLoadWatchdog(serverUrl)
        }
    }

    private fun openCodeProjectDirectory(
        connection: OpenCodeServerConnection? = serverManager.getConnection(),
    ): String? {
        if (!OpenCodeServerBackend.isNative(serverManager.backendId))
            return connection?.ownedHostDirectory
                ?: serverManager.getBrowserAuth()?.sandboxPaths?.hostDirectory
        return connection?.ownedHostDirectory
            ?: (serverManager as? OpenCodeSharedServiceBackend)?.directory
            ?: OpenCodeServerBackendRegistry.getInstance().directoryFor(project)
    }

    private fun sandboxWorkspaceDirectory(): String? {
        return OpenCodeProjectSettingsState.getInstance(project)
            .effectiveProjectDirectory(project.basePath)
    }

    private fun openCodeServerDirectory(
        connection: OpenCodeServerConnection? = serverManager.getConnection(),
    ): String? {
        return OpenCodeHostPaths.serverDirectory(
            serverManager.backendId,
            openCodeProjectDirectory(connection),
            connection?.locationDirectory,
        )
    }

    /** In-memory hints only. The worker rechecks the physical workspace before either POST. */
    internal fun navigationAnalysisUnavailableReason(directory: String): String? {
        if (isContentDisposed() || !host.isCurrent(this))
            return "The panel changed. Reopen Navigation Misses."
        if (startingNavigationAnalysis) return "A navigation analysis is already starting."
        val connection =
            serverManager.getConnection()
                ?: return "Connect to OpenCode before running an analysis."
        when (connection.wireProtocol) {
            OpenCodeWireProtocol.V1_18 -> Unit
            OpenCodeWireProtocol.V2_CLI -> {
                if (connection.needsLocation || connection.projectID == "global")
                    return "Analysis requires a verified OpenCode project."
            }
            else -> return "This OpenCode server does not support navigation analysis."
        }
        val backend = serverManager.backendId
        val current =
            connection.locationDirectory
                ?: OpenCodeHostPaths.serverDirectory(backend, connection.ownedHostDirectory)
        val recorded = OpenCodeHostPaths.serverDirectory(backend, directory)
        return if (OpenCodeHostPaths.sameReportedDirectory(backend, recorded, current)) null
        else "Select an entry from the current OpenCode working directory."
    }

    fun analyzeNavigationMiss(selection: OpenCodeNavigationMiss) {
        if (isContentDisposed() || startingNavigationAnalysis) return
        val revision = pageLifecycle.promptRevision
        if (!TrustedProjects.isProjectTrusted(project)) {
            showNavigationAnalysisMessage("Navigation analysis requires a trusted IDE project.")
            return
        }
        val connection = serverManager.getConnection()
        if (connection == null) {
            showNavigationAnalysisMessage("Start this project's OpenCode server, then try again.")
            return
        }
        val directory = selection.openCodeDirectory ?: return
        val serverDirectory =
            OpenCodeHostPaths.serverDirectory(serverManager.backendId, directory) ?: return
        // A quick revoke/grant or tab switch can outlive a disk read or the session creation POST.
        fun currentPanel() =
            !isContentDisposed() &&
                !project.isDisposed &&
                host.isCurrent(this) &&
                revision == pageLifecycle.promptRevision
        fun stillCurrent() =
            currentPanel() &&
                project.isCurrentOpenCodeWorkspace(serverManager, connection, serverDirectory) &&
                currentPanel()

        startingNavigationAnalysis = true
        val log = OpenCodeNavigationMissLog.getInstance(project)
        ApplicationManager.getApplication().executeOnPooledThread {
            val savedMiss =
                try {
                    log.readForAnalysis(selection)
                } catch (_: IOException) {
                    null
                }
            val result = savedMiss?.let {
                OpenCodeServerProtocol.startNavigationAnalysis(
                    connection,
                    serverDirectory,
                    it.analysisPrompt(),
                    ::stillCurrent,
                )
            }
            ApplicationManager.getApplication().invokeLater {
                startingNavigationAnalysis = false
                if (!currentPanel() || !TrustedProjects.isProjectTrusted(project))
                    return@invokeLater
                when (result) {
                    null ->
                        showNavigationAnalysisMessage(
                            "The saved log entry could not be read or has changed. Reopen Navigation Misses and select it again.",
                        )
                    is OpenCodeNavigationAnalysisResult.Started -> {
                        if (connection == serverManager.getConnection()) {
                            loadProjectPageAt(connection, result.sessionID)
                        }
                    }
                    OpenCodeNavigationAnalysisResult.Failure.UNSUPPORTED_SERVER ->
                        showNavigationAnalysisMessage(
                            "This OpenCode server does not support navigation analysis.",
                        )
                    OpenCodeNavigationAnalysisResult.Failure.SHARING_NOT_DISABLED ->
                        showNavigationAnalysisMessage(
                            "For private analysis on this OpenCode version, set \"share\": \"disabled\" " +
                                "in OpenCode's configuration and restart the server.",
                        )
                    OpenCodeNavigationAnalysisResult.Failure.WORKSPACE_CHANGED ->
                        showNavigationAnalysisMessage(
                            "The OpenCode server or workspace changed. Pick a miss from the current workspace.",
                        )
                    OpenCodeNavigationAnalysisResult.Failure.SESSION_NOT_VERIFIED ->
                        showNavigationAnalysisMessage(
                            "OpenCode could not confirm a private search-only session. No prompt was sent.",
                        )
                    OpenCodeNavigationAnalysisResult.Failure.PROMPT_NOT_CONFIRMED ->
                        showNavigationAnalysisMessage(
                            "OpenCode did not confirm the prompt. Check recent conversations before trying again.",
                        )
                }
            }
        }
    }

    private fun showNavigationAnalysisMessage(message: String) {
        Messages.showInfoMessage(project, message, "OpenCode Navigation Analysis")
    }

    /** Opens Chromium's built-in DevTools window for this panel's browser (JBCef built-in). */
    fun openBrowserDevTools() {
        if (isContentDisposed()) return
        browser.openDevtools()
        notifyAboutDevToolsCredentials()
    }

    /**
     * The DevTools window is a separate browser without the panel's auth handlers, so its own
     * server fetches (e.g. source maps) can trigger Chromium's basic-auth prompt. Authenticating it
     * programmatically is a documented dead end — JPMS blocks the reflective browser lookup,
     * out-of-process JCEF hides the DevTools browser from the JVM entirely, and auth-cache priming
     * interfered with the app's own session — so instead tell the user which credentials to enter,
     * with the password one click away.
     */
    private fun notifyAboutDevToolsCredentials() {
        if (!serverManager.ownsProcess) return
        if (devToolsCredentialsNotified) return
        val group =
            NotificationGroupManager.getInstance()
                .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID) ?: return
        devToolsCredentialsNotified = true
        val notification =
            group.createNotification(
                "Browser DevTools sign-in",
                "If DevTools asks you to sign in, use the username \"${OpenCodeServerProtocol.BASIC_AUTH_USERNAME}\" " +
                    "and the OpenCode server password.",
                NotificationType.INFORMATION,
            )
        serverManager.getServerPassword()?.let { password ->
            notification.addAction(
                NotificationAction.createSimple("Copy password") {
                    CopyPasteManager.getInstance().setContents(StringSelection(password))
                },
            )
        }
        notification.addAction(
            NotificationAction.createSimple("Open settings") {
                ShowSettingsUtil.getInstance()
                    .showSettingsDialog(project, OpenCodeSettingsConfigurable::class.java)
            },
        )
        notification.notify(project)
    }

    private fun applyCompactLayout() {
        // Reload removes the current protocol's stylesheet or media-query patch.
        reloadForEarlyFeatureToggle(injections.compactLayoutFeature)
    }

    private fun applyResponseModelLabel() {
        // Only CLI 2.x installs it; other protocols have nothing to add or remove.
        if (serverManager.getWireProtocol() != OpenCodeWireProtocol.V2_CLI) return
        reloadForEarlyFeatureToggle(injections.responseModelLabelFeature)
    }

    private fun applyHideWebsiteButton() {
        // Off → reload so listeners/stylesheets are fully removed (safeguard contract).
        // On → reload so early inject runs before SPA chrome mounts.
        reloadForEarlyFeatureToggle(injections.hideWebsiteButtonFeature)
    }

    private fun applyPathHoverPreview() {
        reloadForEarlyFeatureToggle(injections.pathHoverPreviewFeature)
    }

    private fun forceEventStreamReconnect(wake: OpenCodeSuspendResume) {
        ApplicationManager.getApplication().invokeLater {
            if (isContentDisposed()) return@invokeLater
            if (!injections.eventStreamWatchdogFeature.enabledInSettings()) return@invokeLater
            val connection = serverManager.getConnection() ?: return@invokeLater
            if (!wake.matches(serverManager.backendId, connection)) return@invokeLater
            val serverUrl = connection.browserUrl
            if (!OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, browser.cefBrowser.url))
                return@invokeLater
            browser.cefBrowser.executeJavaScript(
                OpenCodeBrowserSnippets.buildForceEventReconnectScript(),
                OpenCodeServerProtocol.buildServerRootUrl(serverUrl),
                0,
            )
        }
    }

    private fun applyEventStreamWatchdog() {
        // CLI 2.x owns recovery and has no injected patch to install/remove.
        if (serverManager.getWireProtocol() == OpenCodeWireProtocol.V2_CLI) return
        // Off → reload so the patched window.fetch is replaced by the untouched original.
        // On → reload so the patch is in place before the SPA bundle captures window.fetch.
        reloadForEarlyFeatureToggle(injections.eventStreamWatchdogFeature)
    }

    private fun applyChunkLoadRecovery() {
        // Both directions reload: off removes the error listeners entirely (safeguard contract),
        // on puts the listener in place before the SPA bundle can raise the first chunk failure.
        reloadForEarlyFeatureToggle(injections.chunkLoadRecoveryFeature)
    }

    /**
     * Applies a runtime toggle of an early-injected feature. Both directions reload the page: off
     * so previously installed patches are fully removed (safeguard contract, never a "disable"
     * script), on so the script runs before the SPA bundle on the next load start.
     */
    private fun reloadForEarlyFeatureToggle(feature: OpenCodePanelInjections.EarlyInjectedFeature) {
        val wasInjected = feature.scheduled
        val enabled = feature.enabledInSettings()
        feature.scheduled = false
        // Unsupported frontends have nothing to inject. Reload only when an earlier document
        // actually carried the feature and its disable now requires cleanup.
        if (!feature.frontendSupported() && !(wasInjected && !enabled)) return
        val serverUrl = serverManager.getBrowserUrl() ?: return
        if (OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, browser.cefBrowser.url)) {
            beginPageLoad(reloadTarget())
            ensureCefBrowser()
            loadAfterDocumentStartScripts(serverUrl) {
                browser.cefBrowser.reload()
                armPageLoadWatchdog(serverUrl)
            }
        }
    }

    /**
     * Applies a runtime toggle of the renderer watchdog: disabling stops the scheduler and reloads
     * the page so the injected heartbeat is removed (safeguard contract); enabling restarts it on
     * the current heartbeat stream.
     */
    private fun applyRendererWatchdog() {
        if (
            OpenCodeSettingsState.getInstance().recoverStalledRenderer &&
                rendererHeartbeatQuery.isAvailable
        ) {
            rendererWatchdog.start()
        } else {
            rendererWatchdog.stop()
        }
        injections.applyFeature(
            injections.rendererHeartbeatFeature,
            OpenCodeSettingsState.getInstance().recoverStalledRenderer,
        )
    }

    private fun showErrorInBrowser() {
        if (isContentDisposed()) return
        loadedServerRootUrl = null
        pageLifecycle.reset()
        pageLoadWatchdogAlarm.cancelAllRequests()
        updateLifecycleIndicator()
        val sbx = serverManager as? SbxOpenCodeServerBackend
        val failure = sbx?.lastFailure()
        val conflict = if (failure == SbxFailureKind.FOREIGN_SANDBOX) sbx.foreignSandbox() else null
        val recoveryAction =
            when (failure) {
                SbxFailureKind.FOREIGN_SANDBOX ->
                    conflict
                        ?.takeIf { it.canAdopt }
                        ?.let {
                            OpenCodeStartupRecoveryAction(
                                "Adopt Sandbox",
                                "Use the existing OpenCode sandbox without recreating it",
                            ) {
                                if (!panelBackendIsStale())
                                    sbx.resolveSandboxConflict(
                                        project,
                                        it,
                                        SbxConflictResolution.ADOPT,
                                    )
                            }
                        }
                SbxFailureKind.EXPOSURE_UNCONFIRMED ->
                    sbx.pendingExposure()?.let { exposure ->
                        OpenCodeStartupRecoveryAction(
                            "Allow and Start",
                            "Review and allow host access for this project's sandbox",
                        ) {
                            fun current() =
                                !isContentDisposed() &&
                                    !panelBackendIsStale() &&
                                    sbx.pendingExposure() === exposure
                            if (
                                current() &&
                                    confirmOpenCodeSandboxExposure(project, exposure) &&
                                    current() &&
                                    sbx.acknowledgeExposure(exposure)
                            )
                                restartOpenCodeServer()
                        }
                    }
                SbxFailureKind.RECREATE_REQUIRED ->
                    OpenCodeStartupRecoveryAction(
                        "Recreate Sandbox",
                        "Remove this sandbox and create a new one from opencode-sbx.yaml",
                    ) {
                        if (!isContentDisposed() && !panelBackendIsStale()) {
                            requestOpenCodeSandboxAction(project, sbx) {
                                if (sbx.lastFailure() != SbxFailureKind.RECREATE_REQUIRED) null
                                else
                                    confirmOpenCodeSandboxReset(
                                        project,
                                        it,
                                        sbx.pendingRecreateReasons(),
                                    )
                            }
                        }
                    }
                else -> null
            }
        val service = serverManager as? OpenCodeSharedServiceBackend
        val progress = serverManager.getStartupProgress()
        startupErrorPanel.showFailure(
            OpenCodeSettingsState.getInstance().executablePath(),
            serverManager::getCurrentServerLogFile,
            portConflict = progress?.portConflict,
            failureMessage = serverManager.startFailureMessage(),
            failureDetail = serverManager.startFailureDetail(),
            recentOutput = progress?.recentOutput.orEmpty(),
            shared = service != null,
            cancelled = failure == SbxFailureKind.CANCELLED,
            recoveryAction =
                if (service?.canStartService == true)
                    OpenCodeStartupRecoveryAction(
                        "Start OpenCode Service",
                        "Start OpenCode's background service on this computer",
                    ) {
                        if (!panelBackendIsStale()) service.startService(project)
                    }
                else recoveryAction,
            // sbx itself, its sign-in and the network policy are set up on the application page.
            applicationSettingsTab =
                if (service != null) OpenCodeSettingsTab.SERVER
                else
                    OpenCodeSettingsTab.DOCKER_SANDBOXES.takeIf {
                        failure == SbxFailureKind.SBX_NOT_FOUND ||
                            failure == SbxFailureKind.SBX_TOO_OLD ||
                            failure == SbxFailureKind.NOT_AUTHENTICATED ||
                            failure == SbxFailureKind.POLICY_CHECK_FAILED ||
                            failure == SbxFailureKind.POLICY_UNINITIALIZED
                    },
            onReplaceSandbox =
                if (sbx != null && conflict?.canReplace == true) {
                    {
                        if (
                            confirmDiscardForeignSandbox(project, conflict.name) &&
                                !isContentDisposed() &&
                                !panelBackendIsStale()
                        ) {
                            sbx.resolveSandboxConflict(
                                project,
                                conflict,
                                SbxConflictResolution.DELETE_AND_REPLACE,
                            )
                        }
                    }
                } else {
                    null
                },
        )
        showCenterCard(ERROR_CARD)
    }

    private fun showCenterCard(card: String) {
        if (card != ERROR_CARD && startupErrorPanel.component.isVisible) {
            startupErrorPanel.cancelPendingDiagnostics()
        }
        centerCardLayout.show(centerCardPanel, card)
        centerCardPanel.revalidate()
        centerCardPanel.repaint()
    }

    internal fun dispatchOpenCodeCommand(command: OpenCodeBrowserCommand) {
        shortcutHandler.dispatch(command)
    }

    // The last backend navigation is useful for recovery, never for targeting a conversation.
    private fun reloadTarget(): String? = currentPageUrl() ?: browser.cefBrowser.url

    internal fun currentPageUrl(): String? =
        if (splitAddress == null) browser.cefBrowser.url
        else pageLifecycle.splitAddress.takeIf { pageLifecycle.loadSucceeded }

    internal fun isCommandAvailable(command: OpenCodeBrowserCommand): Boolean =
        shortcutHandler.isAvailable(command)

    private fun panelBackendIsStale(): Boolean {
        return OpenCodeServerBackendRegistry.getInstance().backendFor(project).backendId !=
            serverManager.backendId
    }

    private fun loadDisplayedSession(
        connection: OpenCodeServerConnection,
        sessionID: String,
    ): OpenCodeSessionInfo? {
        // Session-by-ID reads on CLI 2.x have no directory parameter.
        val directory =
            if (connection.wireProtocol == OpenCodeWireProtocol.V2_CLI) ""
            else
                OpenCodeHostPaths.serverDirectory(
                    serverManager.backendId,
                    connection.ownedHostDirectory ?: openCodeProjectDirectory(),
                    connection.locationDirectory,
                ) ?: return null
        return OpenCodeServerProtocol.fetchSessionInfo(
            connection.url,
            OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
            directory,
            sessionID,
            wireProtocol = connection.wireProtocol,
        )
    }

    private fun publishForeignSessionWarning(title: String, content: String) {
        if (isContentDisposed()) return
        foreignSessionNotification?.expire()
        val group =
            NotificationGroupManager.getInstance()
                .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID) ?: return
        val notification =
            group.createNotification(
                title,
                StringUtil.escapeXmlEntities(content),
                NotificationType.WARNING,
            )
        foreignSessionNotification = notification
        notification.notify(project)
    }

    private fun expireForeignSessionWarning() {
        foreignSessionNotification?.expire()
        foreignSessionNotification = null
    }

    private fun paintForeignSessionOutline(sessionID: String?) {
        if (isContentDisposed()) return
        // The controller's container survives browser replacement. Keep the border on this panel.
        contentPanel.border =
            if (sessionID == null) {
                null
            } else {
                BorderFactory.createLineBorder(Color(0xFF1744), 2)
            }
        contentPanel.revalidate()
        contentPanel.repaint()
    }

    private fun invalidateExplanation() {
        explanationGeneration.incrementAndGet()
        explanationInFlight = false
        customCommandGeneration.incrementAndGet()
        customCommandInFlight = false
    }

    internal fun projectTrustChanged(trusted: Boolean) {
        // Invalidate captured actions synchronously, including a revoke/grant between EDT turns.
        pageLifecycle.invalidatePromptTarget()
        displayedSession.displayedSessionID?.let(displayedSession::invalidate)
        if (!trusted) {
            navigationRequests.invalidate()
            interruptedSessionRecovery.revokeTrust()
            permissionAutoResponder.clearApprovals()
        }
        systemNotifications.projectTrustChanged(trusted)
        val app = ApplicationManager.getApplication()
        fun refresh() {
            if (isContentDisposed() || !host.isCurrent(this)) return
            if (!trusted) injections.invalidateNavigation()
            clearDisplayedSession()
            if (TrustedProjects.isProjectTrusted(project)) {
                onDisplayedSessionChanged(
                    currentPageUrl(),
                    force = true,
                    revision = pageLifecycle.browserRevision,
                )
            }
        }
        if (app.isDispatchThread) refresh() else app.invokeLater { refresh() }
    }

    private fun clearDisplayedSession() {
        invalidateExplanation()
        sessionRetryAlarm.cancelAllRequests()
        clearAutoAcceptPreview()
        nativeAutoAcceptRevision++
        nativeAutoAcceptSession = null
        nativeAutoAcceptState = null
        displayedSession.onDisplayedSessionChanged(null, force = true)
        if (!isContentDisposed()) host.refreshPromptAvailability()
    }

    private fun recheckDisplayedSession(invalidateNavigation: Boolean) {
        val id = displayedSession.displayedSessionID
        val document = pageLifecycle.documentRevision
        if (invalidateNavigation && id != null) navigationRequests.invalidate()
        ApplicationManager.getApplication().invokeLater {
            if (isContentDisposed() || document != pageLifecycle.documentRevision)
                return@invokeLater
            if (id != null && displayedSession.displayedSessionID != id) return@invokeLater
            if (invalidateNavigation && id != null) injections.invalidateNavigation()
            // Same-document URL normalization must not discard a pending session invalidation.
            val revision = pageLifecycle.browserRevision
            onDisplayedSessionChanged(currentPageUrl(), force = true, revision = revision)
        }
    }

    private fun onDisplayedSessionChanged(
        url: String?,
        force: Boolean = false,
        revision: Long,
    ) {
        val refresh =
            when (pageLifecycle.sessionUpdate(revision)) {
                OpenCodePageLifecycle.SessionUpdate.STALE -> return
                OpenCodePageLifecycle.SessionUpdate.CHANGED_ONLY -> force
                OpenCodePageLifecycle.SessionUpdate.REFRESH -> true
            }
        if (noteSettingsRoute(url, revision)) {
            clearAutoAcceptPreview()
        }
        val connection = serverManager.getConnection()
        if (
            connection == null ||
                !TrustedProjects.isProjectTrusted(project) ||
                !OpenCodeServerProtocol.isOpenCodeServerPage(connection.browserUrl, url)
        ) {
            clearDisplayedSession()
            return
        }
        // A tab owned by another Solid server cannot supply a local session or a global draft.
        val sessionID =
            (url?.let(OpenCodeServerProtocol::navigationRoute) ?: return clearDisplayedSession())
                .sessionID
        val changed = sessionID != displayedSession.displayedSessionID
        if (changed) invalidateExplanation()
        // Returning from an unrelated tab to Home also restores the global permission report.
        if (!changed && !refresh && sessionID != null) {
            // A Settings overlay may keep the underlying session ID.
            host.refreshPromptAvailability()
            return
        }
        sessionRetryAlarm.cancelAllRequests()
        clearAutoAcceptPreview()
        nativeAutoAcceptRevision++
        nativeAutoAcceptSession = null
        nativeAutoAcceptState = null
        if (connection.wireProtocol == OpenCodeWireProtocol.V2_CLI) {
            if (sessionID == null) refreshNativeAutoAcceptState()
            else if (changed && OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals())
                OpenCodeProjectRuntime.getInstance(project).commands.warm()
        } else {
            sessionID?.let(permissionAutoResponder::prepareSession)
        }
        displayedSession.onDisplayedSessionChanged(sessionID, refresh)
        host.refreshPromptAvailability()
    }

    /**
     * One user-facing toggle for both OpenCode generations. OpenCode 1.x answers here from the JVM;
     * OpenCode 2 runs its own `permissions.autoaccept` command, so the panel never keeps a second
     * state and stays in sync with the web app.
     */
    internal fun togglePermissionAutoAccept() {
        val connection = serverManager.getConnection() ?: return
        val url = currentPageUrl() ?: return
        if (autoAcceptUnavailableReason() != null) return
        if (connection.wireProtocol != OpenCodeWireProtocol.V2_CLI) {
            val id = OpenCodeServerProtocol.promptSessionId(connection, url) ?: return
            if (
                connection == serverManager.getConnection() &&
                    url == currentPageUrl() &&
                    displayedSession.acceptsPrompt(connection, id)
            )
                permissionAutoResponder.setEffectivelyEnabled(
                    id,
                    !permissionAutoResponder.isEffectivelyEnabled(id),
                )
            return
        }
        val frontend = knownFrontend() ?: return
        val directory = connection.locationDirectory ?: return
        val enabled = nativeAutoAcceptPreview ?: nativeAutoAcceptState ?: return
        val target =
            OpenCodeBrowserShortcutHandler.PermissionTarget(
                connection,
                url,
                nativeAutoAcceptSession,
            )
        val revision = pageLifecycle.browserRevision
        // Preview the check mark in this EDT turn. The web client owns the actual setting.
        checkingAutoAccept = target
        nativeAutoAcceptPreview = !enabled
        autoAcceptPreviewAlarm.cancelAllRequests()
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            val verified = runCatching {
                !isContentDisposed() &&
                    host.isCurrent(this) &&
                    (target.session == null ||
                        target.session.stillOwns(
                            serverManager.backendId,
                            directory,
                            loadDisplayedSession(connection, target.session.info.id),
                        )) &&
                    project.isCurrentOpenCodeWorkspace(serverManager, connection, directory)
            }
                .getOrDefault(false)
            app.invokeLater {
                if (checkingAutoAccept !== target) return@invokeLater
                checkingAutoAccept = null
                if (
                    !verified ||
                        revision != pageLifecycle.browserRevision ||
                        target.session !== nativeAutoAcceptSession ||
                        autoAcceptUnavailableReason() != null ||
                        !shortcutHandler.dispatch(OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT, target)
                ) {
                    clearAutoAcceptPreview()
                    if (!isContentDisposed() && host.isCurrent(this)) {
                        if (!verified) recheckDisplayedSession(invalidateNavigation = true)
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID)
                            ?.createNotification(
                                "Auto-Accept unchanged",
                                "Check the current project, conversation and OpenCode keymap, then try again.",
                                NotificationType.INFORMATION,
                            )
                            ?.notify(project)
                    }
                    return@invokeLater
                }
                addAlarmRequest(
                    autoAcceptPreviewAlarm,
                    frontend.shortcuts.autoAcceptPreviewMillis,
                ) {
                    nativeAutoAcceptPreview = null
                }
            }
        }
    }

    /** Latest state OpenCode 2's page reported for the displayed conversation's project. */
    // Unknown until this document reports the saved value for this selection. The native
    // command inverts state, so treating an unread setting as "off" can invert user intent.
    @Volatile private var nativeAutoAcceptState: Boolean? = null
    @Volatile private var nativeAutoAcceptPreview: Boolean? = null
    @Volatile private var nativeAutoAcceptSession: OpenCodeAutoAcceptSession? = null
    @Volatile
    private var checkingAutoAccept: OpenCodeBrowserShortcutHandler.PermissionTarget? = null
    private var nativeAutoAcceptRevision = 0L

    private fun clearAutoAcceptPreview() {
        checkingAutoAccept = null
        autoAcceptPreviewAlarm.cancelAllRequests()
        nativeAutoAcceptPreview = null
    }

    private fun refreshNativeAutoAcceptState() {
        val connection = serverManager.getConnection() ?: return
        if (connection.wireProtocol != OpenCodeWireProtocol.V2_CLI) return
        val revision = ++nativeAutoAcceptRevision
        val frontend = knownFrontend() ?: return
        val script =
            frontend.storage.buildAutoAcceptStateScript(
                autoAcceptStateQuery.inject("'$revision:' + state"),
                projectID =
                    nativeAutoAcceptSession?.info?.projectID?.takeIf {
                        OpenCodeAutoAcceptSession.supportsProjectScope(connection)
                    },
            ) ?: return
        if (connection != serverManager.getConnection()) return
        browser.cefBrowser.executeJavaScript(
            script,
            OpenCodeServerProtocol.buildServerRootUrl(connection.browserUrl),
            0,
        )
    }

    internal fun isPermissionAutoAcceptEnabled(): Boolean {
        val connection = serverManager.getConnection() ?: return false
        val url = currentPageUrl()
        if (connection.wireProtocol == OpenCodeWireProtocol.V2_CLI) {
            if (
                !OpenCodeBrowserShortcutHandler.isAutoAcceptDispatchAllowed(
                    connection,
                    url,
                    serverManager.ownsProcess,
                    nativeAutoAcceptSession,
                    knownFrontend(),
                )
            )
                return false
            val id = nativeAutoAcceptSession?.info?.id
            if (
                id != null &&
                    displayedSession.access(connection, id).let {
                        it == null || it == OpenCodeSessionAccess.NONE
                    }
            )
                return false
            return nativeAutoAcceptPreview ?: nativeAutoAcceptState ?: false
        }
        val sessionID = OpenCodeServerProtocol.promptSessionId(connection, url) ?: return false
        if (!displayedSession.acceptsPrompt(connection, sessionID)) return false
        permissionAutoResponder.prepareSession(sessionID)
        return permissionAutoResponder.isEffectivelyEnabled(sessionID)
    }

    internal fun autoAcceptScope(): OpenCodeAutoAcceptScope {
        if (!serverManager.ownsProcess) return OpenCodeAutoAcceptScope.PROJECT
        val connection = serverManager.getConnection() ?: return OpenCodeAutoAcceptScope.UNKNOWN
        if (permissionAutoResponder.isAvailable()) return OpenCodeAutoAcceptScope.CONVERSATION
        if (connection.wireProtocol != OpenCodeWireProtocol.V2_CLI)
            return OpenCodeAutoAcceptScope.UNKNOWN
        if (
            !OpenCodeAutoAcceptSession.supportsProjectScope(connection) ||
                OpenCodeServerProtocol.sessionIdForPage(connection.browserUrl, currentPageUrl()) ==
                    null
        )
            return OpenCodeAutoAcceptScope.GLOBAL
        val projectID =
            nativeAutoAcceptSession?.info?.projectID ?: return OpenCodeAutoAcceptScope.UNKNOWN
        return if (projectID == "global") OpenCodeAutoAcceptScope.GLOBAL
        else OpenCodeAutoAcceptScope.PROJECT
    }

    // Address callbacks can be missed, or a busy service can outlast the initial retry series.
    // Re-read the route on the EDT. Never queue a permission change for a later conversation.
    private fun retrySessionLookup() {
        val revision = pageLifecycle.browserRevision
        ApplicationManager.getApplication().invokeLater {
            if (
                isContentDisposed() ||
                    revision != pageLifecycle.browserRevision ||
                    !host.isCurrent(this)
            ) {
                return@invokeLater
            }
            val connection = serverManager.getConnection() ?: return@invokeLater
            val url = currentPageUrl()
            val id =
                OpenCodeServerProtocol.sessionIdForPage(connection.browserUrl, url)
                    ?: return@invokeLater
            if (!displayedSession.needsLookup(id)) return@invokeLater
            onDisplayedSessionChanged(url, force = true, revision = revision)
        }
    }

    internal fun autoAcceptUnavailableReason(): String? {
        if (isContentDisposed() || !host.isCurrent(this)) return "Open the current OpenCode panel."
        if (!TrustedProjects.isProjectTrusted(project))
            return "Auto-Accept requires a trusted IDE project."
        val connection = serverManager.getConnection() ?: return "Connect to OpenCode first."
        if (
            !pageLifecycle.loadSucceeded ||
                connection.needsLocation ||
                (serverManager is OpenCodeSharedServiceBackend && !serverManager.verified(project))
        )
            return "Waiting for OpenCode to verify this workspace."
        if (checkingAutoAccept != null) return "Checking the permission scope."
        val url = currentPageUrl()
        val owned = serverManager.ownsProcess
        val native = connection.wireProtocol == OpenCodeWireProtocol.V2_CLI
        if (native && !shortcutHandler.isAvailable(OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT)) {
            if (
                settingsBarrier ||
                    OpenCodeBrowserSnippets.isSettingsRoute(knownFrontend(), currentPageUrl())
            ) {
                return "Reload the panel after closing OpenCode Settings to use Auto-Accept."
            }
            return "Waiting for an OpenCode page with a known permission scope."
        }
        val id =
            if (native) OpenCodeServerProtocol.sessionIdForPage(connection.browserUrl, url)
            else OpenCodeServerProtocol.promptSessionId(connection, url)
        val session = nativeAutoAcceptSession
        if (id == null) {
            if (!native) return "Open a conversation first."
            if (
                owned &&
                    displayedSession.displayedSessionID == null &&
                    OpenCodeBrowserShortcutHandler.isAutoAcceptDispatchAllowed(
                        connection,
                        url,
                        owned,
                        session,
                        knownFrontend(),
                    )
            )
                return nativeAutoAcceptStateUnavailableReason()
            if (owned) return "Waiting for OpenCode to finish changing conversations."
            return "Open a conversation first. On Home or a draft, OpenCode changes the global default."
        }
        val access = displayedSession.access(connection, id)
        if (access == null || native && session?.isCurrent(connection, url) != true) {
            retrySessionLookup()
            return "Checking the conversation’s OpenCode project."
        }
        if (access == OpenCodeSessionAccess.NONE)
            return "Open an active conversation in this project’s OpenCode directory."
        if (native) {
            checkNotNull(session).unavailableReason(connection, owned)?.let {
                return it
            }
            if (
                !OpenCodeBrowserShortcutHandler.isAutoAcceptDispatchAllowed(
                    connection,
                    url,
                    owned,
                    session,
                    knownFrontend(),
                )
            )
                return "Open the conversation in this panel first."
            return nativeAutoAcceptStateUnavailableReason()
        }
        permissionAutoResponder.prepareSession(id)
        return if (
            owned &&
                permissionAutoResponder.isAvailable() &&
                (permissionAutoResponder.isLineagePrepared(id) ||
                    permissionAutoResponder.isEffectivelyEnabled(id))
        )
            null
        else "Waiting for OpenCode to verify this conversation and its parent."
    }

    private fun nativeAutoAcceptStateUnavailableReason(): String? =
        if (nativeAutoAcceptState == null) "Waiting for OpenCode’s current Auto-Accept setting."
        else null

    private fun isContentDisposed(): Boolean {
        return disposed || host.isDisposed
    }

    private fun addAlarmRequest(alarm: Alarm, delayMillis: Int, request: () -> Unit) {
        if (isContentDisposed() || alarm.isDisposed) return
        alarm.addRequest(
            { if (!isContentDisposed()) request() },
            delayMillis,
        )
    }

    override fun dispose() {
        disposed = true
        startupErrorPanel.cancelPendingDiagnostics()
        idleCard.stopProgressAnimation()
        pageLifecycle.reset()
        clearDisplayedSession()
        permissionAutoResponder.dispose()
        openProjectAlarm.cancelAllRequests()
        pageLoadWatchdogAlarm.cancelAllRequests()
        panelRecoveryAlarm.cancelAllRequests()
        repaintAlarm.cancelAllRequests()
        systemNotifications.dispose()
        if (isApplicationShutdownInProgress()) return
        Disposer.dispose(browser)
    }

    private fun isApplicationShutdownInProgress(): Boolean {
        return applicationClosing || ApplicationManager.getApplication()?.isDisposed == true
    }
}
