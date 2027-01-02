package de.moritzf.opencodewebpanel.features

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationActivationListener
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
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
import de.moritzf.opencodewebpanel.server.OpenCodeProtocolResult
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleListener
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceBackend
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Collapses whitespace, truncates, and HTML-escapes a value for use in notification HTML. */
internal fun notificationText(value: String, maxLength: Int = 1000): String {
    return StringUtil.escapeXmlEntities(value.replace(Regex("\\s+"), " ").trim().take(maxLength))
}

/**
 * Shows IDE notifications for OpenCode events (response ready, session error, permission or
 * question asked) and dismisses them once they become obsolete. Events come from the Kotlin-side
 * event stream via a single application-wide subscription. Each panel registers for its own
 * backend.
 *
 * Viewing a conversation dismisses its status notifications. Requests stay until answered.
 */
internal class OpenCodeSystemNotifications(
    private val project: Project,
    private val browser: JBCefBrowser,
    private val serverManager: OpenCodeServerBackend,
    private val currentPanel: () -> Boolean,
    private val navigate: (String) -> Unit,
    private val panelIsInView: () -> Boolean,
    private val activatePanel: (action: () -> Unit) -> Unit,
    private val documentRevision: () -> Long,
    private val currentPageUrl: () -> String?,
    private val legacyAutoAccept: (String) -> Boolean,
    parentDisposable: Disposable,
) {
    @Volatile private var disposed = false
    @Volatile private var notificationEpoch: Long? = null
    private val panelKey = "panel:${nextPanelId.incrementAndGet()}"
    @Volatile private var preferences: Pair<Long, OpenCodeAlertPreferences>? = null

    fun updateAlertPreferences(report: String) {
        if (disposed || report.length > 131100) return
        val revision = report.substringBefore(':').toLongOrNull() ?: return
        if (revision != documentRevision()) return
        val parsed = OpenCodeAlertPreferences.parse(report.substringAfter(':')) ?: return
        if (!disposed && revision == documentRevision()) preferences = revision to parsed
    }

    fun alertPreferences() = preferences?.takeIf { it.first == documentRevision() }?.second

    init {
        val trusted = TrustedProjects.isProjectTrusted(project)
        synchronized(targets) {
            if (trusted) notificationEpoch = trustedEpoch()
            targets.add(this)
        }
        ensureGlobalEventSubscription()
        // A replacement is installed only after its constructor returns.
        ApplicationManager.getApplication().invokeLater {
            if (!disposed && currentPanel()) pendingReconciler.reconcile(serverManager.backendId)
        }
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

    /** Both actions stay bound to the panel that showed the notification. */
    private inner class Actions(
        private val notification: Notification,
        private val payload: OpenCodeServerProtocol.SystemNotificationPayload,
        private val identity: OpenCodeNotificationServerIdentity,
    ) {
        private val app = ApplicationManager.getApplication()
        private var busy = false // EDT only, including while the review dialog is open.

        fun install() {
            if (
                payload.canReviewPermission &&
                    OpenCodeServerProtocol.isPermissionNotification(payload) &&
                    canReview()
            )
                action("Review permission…", ::review)
            action("Show in OpenCode", ::show)
        }

        private fun action(title: String, run: (OpenCodeServerConnection) -> Unit) {
            notification.addAction(
                NotificationAction.createSimple(title) {
                    if (busy || !active()) return@createSimple
                    val connection = serverManager.getConnection() ?: return@createSimple
                    busy = true
                    run(connection)
                },
            )
        }

        private fun active() =
            !notification.isExpired &&
                isCurrentServer(identity) &&
                OpenCodeSettingsState.getInstance().enableSystemNotifications

        private fun canReview() =
            active() && OpenCodeSettingsState.getInstance().enablePermissionNotificationActions

        private fun <T> background(load: () -> T, done: (T) -> Unit) {
            app.executeOnPooledThread {
                val value =
                    try {
                        load()
                    } catch (e: Exception) {
                        app.invokeLater { busy = false }
                        throw e
                    }
                app.invokeLater { if (active()) done(value) else busy = false }
            }
        }

        private fun warn(title: String, message: String) {
            busy = false
            if (!active()) return
            NotificationGroupManager.getInstance()
                .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID)
                .createNotification(title, message, NotificationType.WARNING)
                .notify(project)
        }

        private fun unavailable() =
            warn(
                "Could not verify the permission request",
                "The request, conversation or project may have changed. Check the request in OpenCode.",
            )

        private fun review(connection: OpenCodeServerConnection) {
            val request =
                OpenCodePermissionRequest(
                    identity,
                    connection,
                    payload.sessionID,
                    payload.requestID,
                ) {
                    canReview() && verifiedWorkspace(identity, connection)
                }
            background(request::review) { review ->
                if (!canReview() || review == null || connection != serverManager.getConnection())
                    return@background unavailable()
                val dialog = OpenCodePermissionReviewDialog(project, review)
                dialog.show()
                val response = dialog.decision()
                if (response == null || !canReview()) {
                    busy = false
                    return@background
                }
                background({ request.reply(review, response) }, ::replied)
            }
        }

        private fun replied(result: OpenCodePermissionRequest.Result) {
            when (result) {
                OpenCodePermissionRequest.Result.SENT -> notification.expire()
                OpenCodePermissionRequest.Result.STALE -> unavailable()
                OpenCodePermissionRequest.Result.FAILED ->
                    warn(
                        "Could not confirm the permission response",
                        "Check the request in OpenCode before responding again.",
                    )
            }
        }

        private fun show(connection: OpenCodeServerConnection) {
            background(
                {
                    active() &&
                        verifiedWorkspace(identity, connection) &&
                        (payload.sessionID.isEmpty() ||
                            identity.fetchSession(connection, payload.sessionID) != null) &&
                        verifiedWorkspace(identity, connection)
                },
            ) { verified ->
                busy = false
                if (!verified || connection != serverManager.getConnection()) {
                    warn(
                        "Could not open the conversation",
                        "Check the current project and conversation in OpenCode.",
                    )
                    return@background
                }
                if (payload.sessionID.isEmpty()) activatePanel { notification.expire() }
                else openSession(payload.sessionID, identity, connection, notification)
            }
        }
    }

    private fun isCurrentServer(identity: OpenCodeNotificationServerIdentity) =
        currentIdentity() == identity &&
            isProjectOpen() &&
            TrustedProjects.isProjectTrusted(project) &&
            (serverManager !is OpenCodeSharedServiceBackend || serverManager.verified(project))

    private fun verifiedWorkspace(
        identity: OpenCodeNotificationServerIdentity,
        connection: OpenCodeServerConnection,
    ) =
        isCurrentServer(identity) &&
            project.isCurrentOpenCodeWorkspace(serverManager, connection, identity.directory)

    /** The reader and the EDT must never resolve paths or read the project YAML. */
    private fun currentIdentity(): OpenCodeNotificationServerIdentity? {
        val epoch = notificationEpoch ?: return null
        if (
            disposed ||
                project.isDisposed ||
                !currentPanel() ||
                serverManager.getLifecycleState() != OpenCodeServerLifecycleState.RUNNING
        )
            return null
        val connection = serverManager.getConnection() ?: return null
        if (
            connection.generation <= 0L ||
                connection.needsLocation ||
                connection.wireProtocol == OpenCodeWireProtocol.UNKNOWN
        )
            return null
        val directory =
            connection.locationDirectory
                ?: OpenCodeHostPaths.serverDirectory(
                    serverManager.backendId,
                    connection.ownedHostDirectory,
                )
                ?: return null
        return OpenCodeNotificationServerIdentity(
            connection.generation,
            connection.url,
            epoch,
            directory,
            serverManager.backendId,
            connection.wireProtocol,
            useIdeSounds = !OpenCodeServerProtocol.isRuneWebUi(connection.version),
        )
    }

    /**
     * Under the targets lock. Panels sharing a backend share its event queue and dismissal keys.
     * Losing its last trusted panel invalidates even events still waiting on that queue.
     */
    private fun trustedEpoch(): Long =
        targets.firstNotNullOfOrNull {
            if (it.serverManager.backendId == serverManager.backendId) it.notificationEpoch
            else null
        } ?: nextEpoch.incrementAndGet()

    fun projectTrustChanged(trusted: Boolean) {
        // Expire actions synchronously: a dialog or a pending reply can outlive a revoke/grant.
        synchronized(targets) { notificationEpoch = if (trusted) trustedEpoch() else null }
        if (!trusted) retireNotifications()
        else pendingReconciler.reconcile(serverManager.backendId)
    }

    fun dispose() {
        disposed = true
        synchronized(targets) { targets.remove(this) }
        retireNotifications()
    }

    private fun retireNotifications() {
        dismissByKeyNow(panelKey)
        // IntelliJ may already have expired this project's notifications before panel disposal.
        // A remaining trusted panel must still check the Location for unanswered requests.
        val backendId = serverManager.backendId
        if (identityForBackend(backendId) != null) pendingReconciler.reconcile(backendId)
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
            currentPageUrl(),
        )
    }

    private fun isViewingSession(sessionID: String): Boolean {
        if (!OpenCodeServerProtocol.isSessionId(sessionID)) return false
        return viewedSessionID() == sessionID
    }

    private fun dismissNotificationsForViewedSession() {
        ApplicationManager.getApplication().invokeLater {
            val identity = currentIdentity() ?: return@invokeLater
            val sessionID = viewedSessionID() ?: return@invokeLater
            dismissByKeyNow(identity.key("session:$sessionID"))
        }
    }

    fun browserAddressChanged() {
        dismissNotificationsForViewedSession()
    }

    private fun openSession(
        sessionID: String,
        identity: OpenCodeNotificationServerIdentity,
        connection: OpenCodeServerConnection,
        notification: Notification,
    ) {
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
                notification.isExpired ||
                    !isCurrentServer(identity) ||
                    connection != serverManager.getConnection()
            )
                return@activatePanel
            if (
                !OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(
                    connection.browserUrl,
                    currentPageUrl(),
                    targetUrl,
                )
            ) {
                navigate(targetUrl)
            }
            browser.component.requestFocusInWindow()
            notification.expire()
            // The user is now looking at the notified session; its other notifications
            // (e.g. an earlier "response ready") are obsolete too.
            sessionID.takeIf(OpenCodeServerProtocol::isSessionId)?.let {
                dismissByKeyNow(identity.key("session:$it"))
            }
        }
    }

    companion object {
        private const val RECENT_NOTIFICATION_MILLIS = 30_000L
        private val nextPanelId = AtomicLong()
        private val targets = mutableSetOf<OpenCodeSystemNotifications>()
        private val recentNotificationIds = linkedMapOf<String, Long>()

        // Static because a dismissal applies to whichever panel created the notification.
        private val activeNotifications = OpenCodeActiveNotificationRegistry<Notification>()

        private val globalEventSubscriptionInstalled = AtomicBoolean()
        private val nextEpoch = AtomicLong()
        private val eventProcessor =
            OpenCodeNotificationEventProcessor(::fetchSessionForNotification)
        private val notificationInvalidator =
            OpenCodeNotificationInvalidator(
                registry = activeNotifications,
                resetReducedState = {
                    synchronized(targets) {
                        val epoch = nextEpoch.incrementAndGet()
                        for (target in targets) {
                            if (target.notificationEpoch != null) target.notificationEpoch = epoch
                        }
                    }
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
                enabled = ::alertsEnabled,
                serverIdentity = ::identityForBackend,
                prepareNotification = ::prepareNotification,
                dismiss = ::dismissByKeyNow,
                activeRequestKeys = activeNotifications::keys,
                executeOnUi = { task ->
                    ApplicationManager.getApplication().invokeLater { task() }
                },
            )
        private val eventDispatcher =
            OpenCodeNotificationEventDispatcher(
                enabled = ::alertsEnabled,
                serverIdentity = ::identityForBackend,
                process = eventProcessor::process,
                dispatch = outcomeDispatcher::dispatch,
                executeAsync = { task -> eventExecutor.execute { task() } },
            )
        private val pendingReconciler =
            OpenCodePendingNotificationReconciler(
                enabled = { OpenCodeSettingsState.getInstance().enableSystemNotifications },
                serverIdentity = ::identityForBackend,
                backendIds = {
                    synchronized(targets) {
                        targets.mapTo(mutableSetOf()) { it.serverManager.backendId }
                    }
                },
                load = ::loadPendingNotificationRequests,
                reconcileActiveRequestKeys = outcomeDispatcher::reconcileRequestKeys,
                process = eventProcessor::pending,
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
            Disposer.register(connection) {
                notificationInvalidator.invalidate()
                globalEventSubscriptionInstalled.set(false)
            }
            connection.subscribe(
                OpenCodeGlobalEventListener.TOPIC,
                object : OpenCodeGlobalEventListener {
                    override fun connected(backendId: String) {
                        pendingReconciler.reconcile(backendId)
                    }

                    override fun eventReceived(event: OpenCodeGlobalEvent) {
                        if (event.invalidatesSession) {
                            event.sessionID?.let { sessionInvalidated(event.backendId, it) }
                            return
                        }
                        eventDispatcher.eventReceived(event)
                    }

                    override fun sessionInvalidated(backendId: String, sessionID: String) {
                        val identity = identityForBackend(backendId) ?: return
                        eventExecutor.execute {
                            outcomeDispatcher.dispatch(
                                eventProcessor.invalidate(identity, sessionID),
                                identity,
                            )
                        }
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
                            // Rebuild pending permission actions after their setting changes.
                            dismissByKeyNow("permissions")
                            pendingReconciler.reconcile()
                        } else {
                            notificationInvalidator.invalidate()
                        }
                    }
                },
            )
        }

        private fun targetsFor(backendId: String) =
            synchronized(targets) { targets.filter { it.serverManager.backendId == backendId } }

        private fun identityForBackend(backendId: String) =
            targetsFor(backendId).firstNotNullOfOrNull { it.currentIdentity() }

        private fun connectionFor(identity: OpenCodeNotificationServerIdentity) =
            targetsFor(identity.backendId).firstNotNullOfOrNull { target ->
                target.serverManager.getConnection()?.takeIf { connection ->
                    connection.generation == identity.generation &&
                        connection.url == identity.serverUrl &&
                        connection.wireProtocol == identity.wireProtocol &&
                        target.currentIdentity() == identity
                }
            }

        private fun fetchSessionForNotification(
            identity: OpenCodeNotificationServerIdentity,
            sessionID: String,
        ): OpenCodeSessionInfo? {
            val connection = connectionFor(identity) ?: return null
            return identity.fetchSession(connection, sessionID)?.takeIf {
                connection == connectionFor(identity)
            }
        }

        private fun loadPendingNotificationRequests(
            identity: OpenCodeNotificationServerIdentity,
        ): OpenCodePendingNotificationLoad {
            val connection =
                connectionFor(identity)
                    ?: return OpenCodePendingNotificationLoad(emptyList(), false)
            val permissions =
                identity.pendingRequests(connection, OpenCodeServerProtocol.PERMISSION_LIST_PATH)
            if (connection != connectionFor(identity))
                return OpenCodePendingNotificationLoad(emptyList(), false)
            val questions =
                identity.pendingRequests(connection, OpenCodeServerProtocol.QUESTION_LIST_PATH)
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
                        "permission.asked",
                        request.id,
                        request.sessionID,
                        reviewable = request.permission != null,
                    )
                } +
                    questionValues.orEmpty().map { request ->
                        OpenCodePendingNotificationRequest(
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

        private fun alertsEnabled(identity: OpenCodeNotificationServerIdentity) =
            identity.useIdeSounds || OpenCodeSettingsState.getInstance().enableSystemNotifications

        private fun prepareNotification(
            notification: OpenCodeNotificationEventProcessor.Outcome.Notify,
            identity: OpenCodeNotificationServerIdentity,
        ): (() -> Unit)? {
            val notify = OpenCodeSettingsState.getInstance().enableSystemNotifications
            if (!notify && (!notification.live || !identity.useIdeSounds)) return null
            val connection = connectionFor(identity) ?: return null
            val eligible =
                targetsFor(identity.backendId).filter { it.verifiedWorkspace(identity, connection) }
            if (eligible.isEmpty()) return null
            val current =
                identity.recheck(notification, connection) { connection == connectionFor(identity) }
                    ?: return null
            return {
                val panels = eligible.filter {
                    it.isCurrentServer(identity) &&
                        it.serverManager.getConnection() == connection &&
                        it.alertPreferences()?.silences(current) != true
                }
                if (panels.isNotEmpty()) {
                    panels
                        .firstNotNullOfOrNull {
                            it.alertPreferences()?.soundId(current, identity, it.legacyAutoAccept)
                        }
                        ?.let(OpenCodeSoundPlayer::playById)
                    // Closed tabs can still need IDE attention, e.g. a request from another client.
                    val payload = current.payload
                    if (notify && panels.none { it.isViewingSession(payload.sessionID) })
                        showNow(panels.first(), payload, identity)
                }
            }
        }

        private fun showNow(
            target: OpenCodeSystemNotifications,
            openCodeNotification: OpenCodeServerProtocol.SystemNotificationPayload,
            identity: OpenCodeNotificationServerIdentity,
        ) {
            if (!OpenCodeSettingsState.getInstance().enableSystemNotifications) return
            val requestKey =
                openCodeNotification.requestID
                    .takeIf { OpenCodeServerProtocol.isOpenCodeRecordId(it) }
                    ?.let { identity.key("request:$it") }
            if (requestKey != null && activeNotifications.containsKey(requestKey)) return
            if (requestKey == null && !markRecent(identity.key(openCodeNotification.id))) return
            val group =
                NotificationGroupManager.getInstance()
                    .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID) ?: return
            val title = notificationText(openCodeNotification.title, 200)
            val body = notificationText(openCodeNotification.body, 1000)
            val severity =
                if (openCodeNotification.kind == "error") NotificationType.WARNING
                else NotificationType.INFORMATION
            val ideNotification = group.createNotification(title, body, severity)
            activeNotifications.register(
                "backend:${target.serverManager.backendId}",
                ideNotification,
            )
            ideNotification.whenExpired { activeNotifications.removeItem(ideNotification) }
            activeNotifications.register(target.panelKey, ideNotification)
            if (OpenCodeServerProtocol.isPermissionNotification(openCodeNotification))
                activeNotifications.register("permissions", ideNotification)
            if (openCodeNotification.sessionID.isNotEmpty()) {
                activeNotifications.register(
                    identity.key("owner:${openCodeNotification.sessionID}"),
                    ideNotification,
                )
            }
            target.Actions(ideNotification, openCodeNotification, identity).install()
            OpenCodeServerProtocol.notificationDismissKeys(openCodeNotification).forEach { key ->
                activeNotifications.register(identity.key(key), ideNotification)
            }
            if (!target.isCurrentServer(identity)) {
                ideNotification.expire()
                return
            }
            ideNotification.notify(target.project)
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
