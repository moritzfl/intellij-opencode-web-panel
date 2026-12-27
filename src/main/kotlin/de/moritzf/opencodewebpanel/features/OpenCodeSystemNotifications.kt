package de.moritzf.opencodewebpanel.features

import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.wm.IdeFrame
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.openapi.wm.ex.ToolWindowManagerListener
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.util.concurrency.AppExecutorUtil
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsListener
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEventListener
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodePermissionResponse
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleListener
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Collapses whitespace, truncates, and HTML-escapes a value for use in notification HTML. */
internal fun notificationText(value: String, maxLength: Int = 1000): String {
    return StringUtil.escapeXmlEntities(value.replace(Regex("\\s+"), " ").trim().take(maxLength))
}

/**
 * Shows IDE notifications for OpenCode events (response ready, session error, permission or
 * question asked) and dismisses them once they become obsolete. Events come from the Kotlin-side
 * `/global/event` stream via a single application-wide subscription; each instance registers itself
 * as the routing target for its project directory.
 *
 * A notification is only shown while its project's panel is not in view; viewing the notified
 * session afterwards dismisses it, in either a tool window or an editor.
 */
internal class OpenCodeSystemNotifications(
    private val project: Project,
    private val browser: JBCefBrowser,
    private val serverManager: OpenCodeServerBackend,
    private val projectDirectory: () -> String?,
    private val navigate: (String) -> Unit,
    private val panelIsInView: () -> Boolean,
    private val activatePanel: (action: () -> Unit) -> Unit,
    parentDisposable: Disposable,
) {
    @Volatile private var disposed = false

    init {
        synchronized(targets) { targets.add(this) }
        ensureGlobalEventSubscription()
        OpenCodeSoundService.ensureInstalled()
        pendingReconciler.reconcile(serverManager.backendId)
        // Interacting with the panel that shows a session dismisses that session's
        // notifications: the user has seen what the notification pointed at. The tool-window
        // and application activation listeners cover the ways the panel can come into view.
        project.messageBus
            .connect(parentDisposable)
            .subscribe(
                ToolWindowManagerListener.TOPIC,
                object : ToolWindowManagerListener {
                    override fun stateChanged(toolWindowManager: ToolWindowManager) {
                        dismissNotificationsForViewedSession()
                    }
                },
            )
        ApplicationManager.getApplication()
            .messageBus
            .connect(parentDisposable)
            .subscribe(
                ApplicationActivationListener.TOPIC,
                object : ApplicationActivationListener {
                    override fun applicationActivated(ideFrame: IdeFrame) {
                        dismissNotificationsForViewedSession()
                    }
                },
            )
    }

    private fun permissionReplyAction(
        title: String,
        openCodeNotification: OpenCodeServerProtocol.SystemNotificationPayload,
        response: OpenCodePermissionResponse,
        identity: OpenCodeNotificationServerIdentity,
    ): NotificationAction {
        return object : NotificationAction(title) {
            override fun actionPerformed(e: AnActionEvent, notification: Notification) {
                notification.expire()
                targetFor(openCodeNotification.directory)
                    ?.replyToPermission(openCodeNotification, response, identity)
            }
        }
    }

    private fun replyToPermission(
        openCodeNotification: OpenCodeServerProtocol.SystemNotificationPayload,
        response: OpenCodePermissionResponse,
        identity: OpenCodeNotificationServerIdentity,
    ) {
        if (!isCurrentServer(identity)) return
        val connection = serverManager.getConnection() ?: return
        ApplicationManager.getApplication().executeOnPooledThread {
            if (!isCurrentServer(identity)) return@executeOnPooledThread
            val accepted =
                OpenCodeServerProtocol.replyToPermission(
                    connection.url,
                    OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
                    openCodeNotification.directory,
                    openCodeNotification.sessionID,
                    openCodeNotification.requestID,
                    response,
                    wireProtocol = connection.wireProtocol,
                )
            if (accepted) return@executeOnPooledThread
            ApplicationManager.getApplication().invokeLater {
                if (project.isDisposed || !isCurrentServer(identity)) return@invokeLater
                NotificationGroupManager.getInstance()
                    .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID)
                    ?.createNotification(
                        "Could not send the permission response",
                        "The request may already have been answered in OpenCode.",
                        NotificationType.WARNING,
                    )
                    ?.notify(project)
            }
        }
    }

    private fun isCurrentServer(identity: OpenCodeNotificationServerIdentity): Boolean {
        val connection = serverManager.getConnection() ?: return false
        return !disposed &&
            identity.backendId == serverManager.backendId &&
            serverManager.getLifecycleState() == OpenCodeServerLifecycleState.RUNNING &&
            connection.generation == identity.generation &&
            connection.url == identity.serverUrl &&
            notificationEpoch.get() == identity.notificationEpoch
    }

    fun dispose() {
        disposed = true
        synchronized(targets) { targets.remove(this) }
    }

    // Deliberately independent of the browser's page state: with events read on the JVM,
    // notifications matter most exactly while the page is blank, loading, or crashed.
    private fun isProjectOpen(): Boolean {
        return !disposed &&
            !project.isDisposed &&
            ProjectManager.getInstance().openProjects.contains(project)
    }

    /**
     * IDE-side successor of the notification bridge's in-page focus check: the panel counts as in
     * view while its host is visible and its containing frame is the active window. Must run on the
     * EDT.
     */
    private fun isPanelInView(): Boolean {
        return !disposed && panelIsInView()
    }

    private fun viewedSessionID(): String? {
        if (!isPanelInView()) return null
        return OpenCodeServerProtocol.sessionIdForPage(
            serverManager.getBrowserUrl(),
            browser.cefBrowser.url,
        )
    }

    private fun isViewingSession(sessionID: String): Boolean {
        if (!OpenCodeServerProtocol.isSessionId(sessionID)) return false
        return viewedSessionID() == sessionID
    }

    private fun dismissNotificationsForViewedSession() {
        ApplicationManager.getApplication().invokeLater {
            if (project.isDisposed) return@invokeLater
            val sessionID = viewedSessionID() ?: return@invokeLater
            dismissByKeyNow("${serverManager.backendId}/session:$sessionID")
        }
    }

    fun browserAddressChanged() {
        dismissNotificationsForViewedSession()
    }

    private fun openSession(sessionID: String, identity: OpenCodeNotificationServerIdentity) {
        if (!isCurrentServer(identity)) return
        val connection = serverManager.getConnection() ?: return
        if (!isProjectOpen()) return
        // The Solid server key belongs to the project-specific browser origin. Rune restores
        // the conversation from query parameters on that same origin.
        val targetUrl =
            OpenCodeServerProtocol.buildServerSessionUrl(
                connection.browserUrl,
                sessionID.takeIf(OpenCodeServerProtocol::isSessionId),
                connection.version,
                connection.locationDirectory,
            )
        activatePanel {
            if (
                project.isDisposed ||
                    !isCurrentServer(identity) ||
                    connection != serverManager.getConnection()
            )
                return@activatePanel
            if (
                !OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                    connection.browserUrl,
                    browser.cefBrowser.url,
                    targetUrl,
                )
            ) {
                navigate(targetUrl)
            }
            browser.component.requestFocusInWindow()
            // The user is now looking at the notified session; its other notifications
            // (e.g. an earlier "response ready") are obsolete too.
            sessionID.takeIf(OpenCodeServerProtocol::isSessionId)?.let {
                dismissByKeyNow(identity.key("session:$it"))
            }
        }
    }

    companion object {
        private const val RECENT_NOTIFICATION_MILLIS = 30_000L
        private val targets = mutableSetOf<OpenCodeSystemNotifications>()
        private val recentNotificationIds = linkedMapOf<String, Long>()

        // Static because a dismissal applies to whichever panel created the notification.
        private val activeNotifications = OpenCodeActiveNotificationRegistry<Notification>()

        private val globalEventSubscriptionInstalled = AtomicBoolean()
        private val notificationEpoch = AtomicLong()
        private val eventProcessor =
            OpenCodeNotificationEventProcessor(::fetchSessionForNotification)
        private val notificationInvalidator =
            OpenCodeNotificationInvalidator(
                registry = activeNotifications,
                resetReducedState = {
                    notificationEpoch.incrementAndGet()
                    eventProcessor.reset()
                    synchronized(recentNotificationIds) { recentNotificationIds.clear() }
                },
                expire = { notifications ->
                    ApplicationManager.getApplication().invokeLater {
                        notifications.forEach(Notification::expire)
                    }
                },
            )

        // Single-threaded so events are processed in stream order: a slow session lookup for
        // "permission.asked" must not finish after the matching "permission.replied" dismissal,
        // which would re-create an already-answered actionable notification.
        private val eventExecutor =
            AppExecutorUtil.createBoundedApplicationPoolExecutor(
                "OpenCode Notification Events",
                1,
            )
        private val outcomeDispatcher =
            OpenCodeNotificationOutcomeDispatcher(
                enabled = { OpenCodeSettingsState.getInstance().enableSystemNotifications },
                serverIdentity = ::identityForDirectory,
                notify = ::showNow,
                dismiss = ::dismissByKeyNow,
                activeRequestKeys = activeNotifications::keys,
                executeOnUi = { task ->
                    ApplicationManager.getApplication().invokeLater { task() }
                },
            )
        private val eventDispatcher =
            OpenCodeNotificationEventDispatcher(
                enabled = { OpenCodeSettingsState.getInstance().enableSystemNotifications },
                serverIdentity = ::identityForDirectory,
                process = eventProcessor::process,
                dispatch = outcomeDispatcher::dispatch,
                executeAsync = { task -> eventExecutor.execute { task() } },
            )
        private val pendingReconciler =
            OpenCodePendingNotificationReconciler(
                enabled = { OpenCodeSettingsState.getInstance().enableSystemNotifications },
                serverIdentity = ::identityForDirectory,
                directories = ::targetDirectories,
                load = ::loadPendingNotificationRequests,
                reconcileActiveRequestKeys = outcomeDispatcher::reconcileRequestKeys,
                process = eventProcessor::process,
                dispatch = outcomeDispatcher::dispatch,
                executeAsync = { task -> eventExecutor.execute { task() } },
            )

        /**
         * Installs the single application-wide consumer of the Kotlin event stream. Bound to the
         * [OpenCodeServerBackendRegistry] service so the connection is released on plugin unload;
         * routing and the notifications setting are re-checked per event, so an orphaned
         * subscription cannot show stale notifications.
         */
        private fun ensureGlobalEventSubscription() {
            if (!globalEventSubscriptionInstalled.compareAndSet(false, true)) return
            val connection =
                ApplicationManager.getApplication()
                    .messageBus
                    .connect(OpenCodeServerBackendRegistry.getInstance())
            connection.subscribe(
                OpenCodeGlobalEventListener.TOPIC,
                object : OpenCodeGlobalEventListener {
                    override fun connected(backendId: String) {
                        pendingReconciler.reconcile(backendId)
                    }

                    override fun eventReceived(event: OpenCodeGlobalEvent) {
                        eventDispatcher.eventReceived(event)
                    }
                },
            )
            connection.subscribe(
                OpenCodeServerLifecycleListener.TOPIC,
                object : OpenCodeServerLifecycleListener {
                    override fun stateChanged(
                        state: OpenCodeServerLifecycleState,
                        backendId: String,
                    ) {
                        if (state == OpenCodeServerLifecycleState.RUNNING) return
                        val stale = activeNotifications.removeByKey("backend:$backendId")
                        if (stale.isNotEmpty())
                            ApplicationManager.getApplication().invokeLater {
                                stale.forEach(Notification::expire)
                            }
                    }
                },
            )
            connection.subscribe(
                OpenCodeSettingsListener.TOPIC,
                object : OpenCodeSettingsListener {
                    override fun systemNotificationsChanged(enabled: Boolean) {
                        if (enabled) {
                            pendingReconciler.reconcile()
                        } else {
                            notificationInvalidator.invalidate()
                        }
                    }
                },
            )
        }

        private fun identityForDirectory(directory: String): OpenCodeNotificationServerIdentity? {
            val serverManager = targetFor(directory)?.serverManager ?: return null
            if (serverManager.getLifecycleState() != OpenCodeServerLifecycleState.RUNNING)
                return null
            val connection =
                serverManager.getConnection()?.takeIf { it.generation > 0L } ?: return null
            return OpenCodeNotificationServerIdentity(
                connection.generation,
                connection.url,
                notificationEpoch.get(),
                directory,
                serverManager.backendId,
            )
        }

        private fun fetchSessionForNotification(
            directory: String,
            sessionID: String,
        ): OpenCodeSessionInfo? {
            val serverManager = targetFor(directory)?.serverManager ?: return null
            val connection = serverManager.getConnection() ?: return null
            return OpenCodeServerProtocol.fetchSessionInfo(
                    connection.url,
                    OpenCodeServerProtocol.buildBasicAuthHeader(connection.password),
                    directory,
                    sessionID,
                    wireProtocol = connection.wireProtocol,
                )
                ?.takeIf { connection.sameProcess(serverManager.getConnection()) }
        }

        private fun loadPendingNotificationRequests(
            identity: OpenCodeNotificationServerIdentity,
            directory: String,
        ): OpenCodePendingNotificationLoad {
            if (identityForDirectory(directory) != identity)
                return OpenCodePendingNotificationLoad(emptyList(), false)
            val serverManager =
                targetFor(directory)?.serverManager
                    ?: return OpenCodePendingNotificationLoad(emptyList(), false)
            val connection =
                serverManager.getConnection()?.takeIf {
                    it.url == identity.serverUrl && it.generation == identity.generation
                } ?: return OpenCodePendingNotificationLoad(emptyList(), false)
            val authHeader = OpenCodeServerProtocol.buildBasicAuthHeader(connection.password)
            val wireProtocol = connection.wireProtocol
            val permissions =
                OpenCodeServerProtocol.fetchPendingRequestsResult(
                    identity.serverUrl,
                    authHeader,
                    OpenCodeServerProtocol.PERMISSION_LIST_PATH,
                    directory,
                    wireProtocol = wireProtocol,
                )
            if (identityForDirectory(directory) != identity)
                return OpenCodePendingNotificationLoad(emptyList(), false)
            val questions =
                OpenCodeServerProtocol.fetchPendingRequestsResult(
                    identity.serverUrl,
                    authHeader,
                    OpenCodeServerProtocol.QUESTION_LIST_PATH,
                    directory,
                    wireProtocol = wireProtocol,
                    version = connection.version,
                )
            val permissionValues = (permissions as? OpenCodeProtocolResult.Success)?.value
            val questionValues = (questions as? OpenCodeProtocolResult.Success)?.value
            listOfNotNull(
                    permissions as? OpenCodeProtocolResult.Failure,
                    questions as? OpenCodeProtocolResult.Failure,
                )
                .forEach { failure ->
                    val status = failure.statusCode?.let { ", HTTP $it" }.orEmpty()
                    thisLogger()
                        .warn(
                            "Failed to reconcile pending OpenCode requests (${failure.kind}$status)",
                        )
                }
            val requests =
                permissionValues.orEmpty().map { request ->
                    OpenCodePendingNotificationRequest(
                        directory,
                        "permission.asked",
                        request.id,
                        request.sessionID,
                    )
                } +
                    questionValues.orEmpty().map { request ->
                        OpenCodePendingNotificationRequest(
                            directory,
                            "question.asked",
                            request.id,
                            request.sessionID,
                        )
                    }
            return OpenCodePendingNotificationLoad(
                requests = requests,
                authoritative = permissionValues != null && questionValues != null,
            )
        }

        private fun dismissByKeyNow(key: String) {
            val toExpire = activeNotifications.removeByKey(key)
            if (toExpire.isEmpty()) return
            toExpire.forEach { it.expire() }
        }

        private fun showNow(
            openCodeNotification: OpenCodeServerProtocol.SystemNotificationPayload,
            identity: OpenCodeNotificationServerIdentity,
        ) {
            if (!OpenCodeSettingsState.getInstance().enableSystemNotifications) return
            val target = targetFor(openCodeNotification.directory) ?: return
            if (!target.isCurrentServer(identity)) return
            if (!target.isProjectOpen()) return
            // Suppress only when the user is already looking at *this* session in the panel.
            // A permission on session B must still surface while the panel shows session A.
            if (target.isViewingSession(openCodeNotification.sessionID)) return
            val requestKey =
                openCodeNotification.requestID
                    .takeIf { OpenCodeServerProtocol.isOpenCodeRecordId(it) }
                    ?.let { identity.key("request:$it") }
            if (requestKey != null && activeNotifications.containsKey(requestKey)) return
            if (
                !markRecent(
                    "${target.serverManager.backendId}:${identity.generation}:${openCodeNotification.id}",
                )
            )
                return
            val group =
                NotificationGroupManager.getInstance()
                    .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID) ?: return
            val title = notificationText(openCodeNotification.title, 200)
            val body = notificationText(openCodeNotification.body, 1000)
            val ideNotification =
                group.createNotification(title, body, NotificationType.INFORMATION)
            activeNotifications.register(
                "backend:${target.serverManager.backendId}",
                ideNotification,
            )
            ideNotification.whenExpired { activeNotifications.removeItem(ideNotification) }
            if (
                OpenCodeServerProtocol.isPermissionNotification(openCodeNotification) &&
                    OpenCodeSettingsState.getInstance().enablePermissionNotificationActions
            ) {
                ideNotification.addAction(
                    target.permissionReplyAction(
                        "Allow",
                        openCodeNotification,
                        OpenCodePermissionResponse.ONCE,
                        identity,
                    ),
                )
                ideNotification.addAction(
                    target.permissionReplyAction(
                        "Always Allow",
                        openCodeNotification,
                        OpenCodePermissionResponse.ALWAYS,
                        identity,
                    ),
                )
                ideNotification.addAction(
                    target.permissionReplyAction(
                        "Deny",
                        openCodeNotification,
                        OpenCodePermissionResponse.REJECT,
                        identity,
                    ),
                )
            }
            ideNotification.addAction(
                object : NotificationAction("Show in OpenCode") {
                    override fun actionPerformed(e: AnActionEvent, notification: Notification) {
                        notification.expire()
                        targetFor(openCodeNotification.directory)
                            ?.openSession(openCodeNotification.sessionID, identity)
                    }
                },
            )
            OpenCodeServerProtocol.notificationDismissKeys(openCodeNotification).forEach { key ->
                activeNotifications.register(identity.key(key), ideNotification)
            }
            if (!target.isCurrentServer(identity)) {
                ideNotification.expire()
                return
            }
            ideNotification.notify(target.project)
        }

        private fun targetFor(directory: String): OpenCodeSystemNotifications? {
            if (directory.isBlank()) return null
            val openProjects = ProjectManager.getInstance().openProjects.toSet()
            return synchronized(targets) {
                targets.firstOrNull { target ->
                    !target.project.isDisposed &&
                        openProjects.contains(target.project) &&
                        OpenCodeHostPaths.sameServerDirectory(
                            target.serverManager.backendId,
                            target.projectDirectory(),
                            directory,
                        )
                }
            }
        }

        private fun targetDirectories(): List<String> {
            return synchronized(targets) {
                targets
                    .asSequence()
                    .filter { !it.project.isDisposed }
                    .mapNotNull { it.projectDirectory()?.takeIf(String::isNotBlank) }
                    .distinct()
                    .toList()
            }
        }

        private fun markRecent(id: String): Boolean {
            val now = System.currentTimeMillis()
            return synchronized(recentNotificationIds) {
                recentNotificationIds.entries.removeIf {
                    now - it.value > RECENT_NOTIFICATION_MILLIS
                }
                if (recentNotificationIds.containsKey(id)) {
                    false
                } else {
                    recentNotificationIds[id] = now
                    true
                }
            }
        }
    }
}
