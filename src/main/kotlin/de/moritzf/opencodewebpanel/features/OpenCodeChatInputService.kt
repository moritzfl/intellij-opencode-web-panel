package de.moritzf.opencodewebpanel.features

import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsListener
import de.moritzf.opencodewebpanel.configuration.OpenCodeUiSetting
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import java.io.File
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import org.jetbrains.annotations.TestOnly

/**
 * Project-scoped hand-off point between IDE actions and the embedded OpenCode chat. The panel
 * controller registers a dispatcher for its current browser; texts sent when the panel is not ready
 * are queued and flushed by the content once the OpenCode project page has loaded.
 */
@Service(Service.Level.PROJECT)
class OpenCodeChatInputService : Disposable {
    /**
     * Null means the panel is still waiting for a chat. An unsuitable page must never bind later.
     */
    internal sealed interface Destination

    internal data object Unavailable : Destination

    /** A draft can belong to a new chat without a session ID. Never queue server credentials. */
    internal data class Target(
        val panelGeneration: Long,
        val serverGeneration: Long,
        val route: OpenCodeServerProtocol.NavigationRoute,
        val revision: Long,
        val draftID: String? = null,
        val documentRevision: Long = 0,
        val sandboxShadowedRoots: List<Path> = emptyList(),
    ) : Destination {
        val home: Boolean
            get() = route.sessionID == null && route.directory == null && draftID == null

        // A native New session click on Solid Home may open a draft in this document.
        // Never transfer an invocation to a restored conversation or a replacement browser.
        fun opens(next: Target, openedID: String?) =
            home &&
                openedID != null &&
                next.draftID == openedID &&
                next.route.sessionID == null &&
                next.revision == revision + 1 &&
                panelGeneration == next.panelGeneration &&
                serverGeneration == next.serverGeneration &&
                sandboxShadowedRoots == next.sandboxShadowedRoots &&
                documentRevision == next.documentRevision
    }

    internal class Batch(
        val id: String,
        val invocationID: String,
        val text: String,
        val draft: Draft?,
    ) {
        var attempts = 0
        var waitingForRetry = false
    }

    internal data class Delivery(val attemptID: String, val batch: Batch)

    private val lock = Any()
    private var dispatcher: ((Delivery) -> Boolean)? = null
    @Volatile private var targetProvider: (() -> Destination?)? = null
    @Volatile private var activator: (() -> Unit)? = null
    private val pending = ArrayDeque<Batch>()
    private var inFlight: Delivery? = null
    private var nextBatchID = 0L
    private var nextAttemptID = 0L
    @Volatile private var draftGeneration = 0L
    private val timers by lazy { Alarm(Alarm.ThreadToUse.SWING_THREAD, this) }
    private val preparation by lazy {
        // A cold draft can outlive a disable/re-enable before the browser even exists.
        ApplicationManager.getApplication()
            .messageBus
            .connect(this)
            .subscribe(
                OpenCodeSettingsListener.TOPIC,
                object : OpenCodeSettingsListener {
                    override fun uiSettingChanged(setting: OpenCodeUiSetting, enabled: Boolean) {
                        if (setting == OpenCodeUiSetting.CHAT_FILE_DROP && !enabled)
                            discardPending()
                    }
                },
            )
        AppExecutorUtil.createBoundedApplicationPoolExecutor(
            "OpenCode Draft Preparation",
            AppExecutorUtil.getAppExecutorService(),
            1,
            this,
        )
    }

    internal enum class Status {
        WAITING,
        READY,
        CANCELLED,
    }

    /** One action owns all its files, even across a rejected delivery or a late acknowledgement. */
    internal inner class Draft(private val project: Project) {
        val startedAtMillis = System.currentTimeMillis()
        private val settings = OpenCodeProjectSettingsState.getInstance(project)
        private val workspace = settings.effectiveProjectDirectory(project.basePath)
        private val generation = draftGeneration
        private val deadline = System.nanoTime() + TimeUnit.MINUTES.toNanos(2)
        val remainingMillis: Int
            get() =
                TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).toInt().coerceAtLeast(0)

        var target: Target? = null
            private set

        var openedID: String? = null
        val onHome: Boolean
            get() = target?.home == true

        private var cancelled = false
        private var warnedAboutPath = false
        var hostIdentity: Path? = null
            private set

        private var references = emptyList<OpenCodeProjectFile>()

        fun prepare(prepare: Draft.(String) -> List<String>): List<String> {
            if (generation != draftGeneration || !project.canAddToOpenCodeChat()) return emptyList()
            val current =
                project.openCodeDraftWorkspace(
                    workspace,
                    target?.sandboxShadowedRoots.orEmpty(),
                ) ?: return emptyList()
            hostIdentity = current.directory
            return prepare(current.directory.toString())
        }

        fun prepareFiles(files: List<File>, directory: String): List<String> {
            references =
                files.distinct().map {
                    OpenCodeProjectFile.capture(
                        it,
                        directory,
                        target?.sandboxShadowedRoots.orEmpty(),
                    ) ?: return emptyList()
                }
            return references.map { it.reference }
        }

        /** A cold panel may only now know which host files its guest mounts hide. */
        fun filesCurrent(text: String, connection: OpenCodeServerConnection): Boolean {
            if (references.isEmpty()) return true
            val selected = references.firstOrNull { it.reference == text } ?: return false
            val hidden = connection.sandboxShadowedRoots
            return if (selected === references.first())
                references.all { it.isCurrent(hostIdentity, hidden) }
            else selected.isCurrent(hostIdentity, hidden)
        }

        /** Called on the EDT. Never treat two unresolved destinations as a match. */
        fun status(): Status {
            if (cancelled || generation != draftGeneration || !project.canAddToOpenCodeChat()) {
                cancelled = true
                return Status.CANCELLED
            }
            val current =
                when (val destination = targetProvider?.invoke()) {
                    Unavailable ->
                        return cancel("Open a chat in this project, then add the context again.")
                    is Target -> destination
                    null -> null
                }
            val previous = target
            if (
                workspace != settings.effectiveProjectDirectory(project.basePath) ||
                    previous != null &&
                        previous != current &&
                        (current == null || !previous.opens(current, openedID))
            ) {
                return cancel(
                    "The project or conversation changed. Check the draft before adding the context again.",
                )
            }
            if (remainingMillis == 0) return cancel(EXPIRED)
            target = current
            return if (current == null) Status.WAITING else Status.READY
        }

        fun cancel(message: String): Status {
            if (!cancelled && generation == draftGeneration && !project.isDisposed) {
                notifyOpenCode(project, "Add to OpenCode Chat", message, NotificationType.WARNING)
            }
            cancelled = true
            return Status.CANCELLED
        }

        fun pathOnly() {
            if (warnedAboutPath || cancelled || project.isDisposed) return
            warnedAboutPath = true
            notifyOpenCode(
                project,
                "Add to OpenCode Chat",
                "OpenCode could not attach one or more files. Check the paths in the draft before sending.",
                NotificationType.WARNING,
            )
        }
    }

    /** Resolve sandbox paths and format immutable editor snapshots off EDT, in invocation order. */
    internal fun prepareDraft(project: Project, prepare: Draft.(String) -> List<String>) {
        val draft = Draft(project)
        if (draft.status() == Status.CANCELLED) return
        preparation.execute {
            val texts = runCatching { draft.prepare(prepare) }.getOrNull()
            ApplicationManager.getApplication().invokeLater {
                if (draft.status() == Status.CANCELLED) return@invokeLater
                if (texts.isNullOrEmpty()) {
                    draft.cancel(
                        "Could not read the selected context. Check the project directory and try again.",
                    )
                    return@invokeLater
                }
                enqueue(texts, draft)
                activateOpenCodePanel(project)
            }
        }
    }

    internal fun setTargetProvider(provider: (() -> Destination?)?) {
        targetProvider = provider
    }

    internal fun destination() = targetProvider?.invoke()

    internal fun setDispatcher(dispatcher: ((Delivery) -> Boolean)?) {
        synchronized(lock) {
            if (dispatcher == null) requeueInFlightLocked()
            this.dispatcher = dispatcher
        }
    }

    internal fun setActivator(activator: (() -> Unit)?) {
        this.activator = activator
    }

    /** Uses the current panel host; false lets the first IDE action create the tool window. */
    internal fun activatePanel(): Boolean {
        val activate = activator ?: return false
        activate()
        return true
    }

    /** Queue-only test fixtures have no project, filesystem or displayed conversation. */
    @TestOnly internal fun send(texts: List<String>): Boolean = enqueue(texts, null)

    private fun enqueue(texts: List<String>, draft: Draft?): Boolean {
        val invocationID =
            synchronized(lock) {
                val invocation = "action-${nextBatchID + 1}"
                texts
                    .filter { it.isNotBlank() }
                    .forEach { text ->
                        pending.addLast(Batch("chat-${++nextBatchID}", invocation, text, draft))
                    }
                invocation
            }
        if (draft != null) {
            // Home or a failed startup may never trigger another dispatch. Keep only the ID in
            // the timer, so completed drafts and editor text can be collected immediately.
            timers.addRequest({ expireDraft(invocationID) }, draft.remainingMillis)
        }
        return dispatchPending()
    }

    internal fun expireDraft(invocationID: String) {
        val expired =
            synchronized(lock) {
                val active = inFlight?.batch?.takeIf { it.invocationID == invocationID }
                val draft =
                    active?.draft
                        ?: pending.firstOrNull { it.invocationID == invocationID }?.draft
                        ?: return
                if (active != null) inFlight = null
                pending.removeAll { it.invocationID == invocationID }
                draft
            }
        expired.cancel(EXPIRED)
        dispatchPending()
    }

    /** Submits at most one batch; the next stays queued until this one is acknowledged. */
    internal fun dispatchPending(): Boolean {
        while (true) {
            val (submit, delivery) =
                synchronized(lock) {
                    if (inFlight != null) return true
                    val currentDispatcher = dispatcher ?: return false
                    val batch = pending.removeFirstOrNull() ?: return true
                    val delivery = Delivery("chat-attempt-${++nextAttemptID}", batch)
                    inFlight = delivery
                    currentDispatcher to delivery
                }
            val batch = delivery.batch
            val status = batch.draft?.status()
            if (status == Status.CANCELLED) {
                synchronized(lock) { if (inFlight === delivery) inFlight = null }
                continue
            }
            if (status == Status.WAITING || batch.waitingForRetry) {
                retryInFlight(delivery.attemptID)
                return false
            }
            if (batch.draft != null && batch.attempts >= MAX_ATTEMPTS) {
                batch.draft.cancel(
                    "OpenCode could not accept the context. Focus the chat input and try again.",
                )
                synchronized(lock) { if (inFlight === delivery) inFlight = null }
                continue
            }
            val submitted = runCatching { submit(delivery) }.getOrDefault(false)
            if (submitted) batch.attempts++ else retryInFlight(delivery.attemptID)
            return submitted
        }
    }

    /** A slow session lookup or script builder may finish after a discard, retry or navigation. */
    internal fun canDeliver(delivery: Delivery): Boolean {
        if (synchronized(lock) { inFlight !== delivery }) return false
        when (delivery.batch.draft?.status()) {
            Status.READY,
            null -> return true
            Status.WAITING -> {
                retryInFlight(delivery.attemptID)
                return false
            }
            Status.CANCELLED -> Unit
        }
        acknowledge(delivery.attemptID, accepted = true)
        return false
    }

    internal fun cancel(delivery: Delivery, message: String) {
        if (synchronized(lock) { inFlight !== delivery }) return
        delivery.batch.draft?.cancel(message)
        acknowledge(delivery.attemptID, accepted = true)
    }

    /** Returns true only for confirmed non-delivery with a scheduled retry. */
    internal fun handleDraftResult(attemptID: String, result: String): Boolean {
        val delivery =
            synchronized(lock) { inFlight?.takeIf { it.attemptID == attemptID } } ?: return false
        if (result.startsWith("opened:")) {
            val home = delivery.batch.draft?.target
            val id = result.removePrefix("opened:")
            if (home?.home == true && OpenCodeServerProtocol.validDraftId(id)) {
                // Several actions can be waiting for the same first tab. Only the exact draft
                // opened by our native click may accept them, never a tab restored by the SPA.
                return retryAfterDelay(delivery, id)
            }
        }
        when (result) {
            "retry" -> return retryAfterDelay(delivery)
            "accepted",
            "path" -> {
                if (result == "path") delivery.batch.draft?.pathOnly()
                acknowledge(attemptID, accepted = true)
            }
            "foreign" ->
                cancel(
                    delivery,
                    "The draft or its project changed. Check the selected chat and project, then try again.",
                )
            "shell" -> cancel(delivery, "Exit shell mode in OpenCode, then add the context again.")
            "load-failed" ->
                cancel(
                    delivery,
                    "OpenCode could not load New Session. Reload the panel and try again.",
                )
            "caret" ->
                cancel(delivery, "Move the caret to the end of the OpenCode draft and try again.")
            "busy" ->
                cancel(
                    delivery,
                    "Close the picker or dialog and focus the chat input, then try again.",
                )
            "interrupted" ->
                cancel(
                    delivery,
                    "Adding context was interrupted. Check the draft and add any missing context again.",
                )
            "timeout" ->
                cancel(
                    delivery,
                    "OpenCode did not confirm the insertion in time. Check the draft before trying again.",
                )
            else ->
                cancel(
                    delivery,
                    "OpenCode could not finish adding the context. Check the draft before trying again.",
                )
        }
        return false
    }

    /**
     * Page loads, SPA redirects and another Add action can all flush the queue while the tab is
     * still restoring. Only this batch's timer may release it for another insertion attempt.
     */
    private fun retryAfterDelay(delivery: Delivery, openedID: String? = null): Boolean {
        val batchID = delivery.batch.id
        synchronized(lock) {
            if (inFlight !== delivery) return false
            delivery.batch.waitingForRetry = true
            requeueInFlightLocked()
            if (openedID != null) {
                val home = delivery.batch.draft?.target
                for (batch in pending) {
                    val draft = batch.draft ?: continue
                    if (draft.target == home) draft.openedID = openedID
                }
            }
        }
        timers.addRequest({ resumeRetry(batchID) }, COMPOSER_DELAY_MILLIS)
        return true
    }

    private fun resumeRetry(batchID: String) {
        synchronized(lock) {
            val batch = pending.firstOrNull() ?: return
            if (batch.id != batchID) return
            batch.waitingForRetry = false
        }
        dispatchPending()
    }

    /** Completes an accepted batch, or requeues a rejected one for a later page-ready retry. */
    internal fun acknowledge(attemptID: String, accepted: Boolean): Boolean {
        val matched =
            synchronized(lock) {
                val delivery = inFlight?.takeIf { it.attemptID == attemptID } ?: return false
                inFlight = null
                if (!accepted) pending.addFirst(delivery.batch)
                true
            }
        if (accepted) dispatchPending()
        return matched
    }

    internal fun retryInFlight(attemptID: String): Boolean =
        acknowledge(attemptID, accepted = false)

    internal fun requeueInFlight() {
        synchronized(lock) { requeueInFlightLocked() }
    }

    internal fun queuedCount(): Int =
        synchronized(lock) { pending.size + if (inFlight != null) 1 else 0 }

    /**
     * Drops queued and in-flight batches so a later re-enable cannot flush stale IDE-to-chat text.
     */
    internal fun discardPending() {
        synchronized(lock) {
            draftGeneration++
            pending.clear()
            inFlight = null
        }
    }

    override fun dispose() = discardPending()

    private fun requeueInFlightLocked() {
        inFlight?.batch?.let(pending::addFirst)
        inFlight = null
    }

    companion object {
        internal const val COMPOSER_DELAY_MILLIS = 1_500
        private const val MAX_ATTEMPTS = 12
        private const val EXPIRED =
            "OpenCode was not ready in time. Check the draft and add any missing context again."

        fun getInstance(project: Project): OpenCodeChatInputService {
            return project.getService(OpenCodeChatInputService::class.java)
        }
    }
}

/** Wait through startup. Only a bare Solid Home can open a new draft on an explicit Add action. */
internal fun draftDestination(
    connection: OpenCodeServerConnection,
    url: String,
    loaded: Boolean,
    panelGeneration: Long,
    revision: Long,
    rejectedSessionID: String?,
    documentRevision: Long = 0,
    checkingLocation: Boolean = false,
): OpenCodeChatInputService.Destination? {
    val unavailable = OpenCodeChatInputService.Unavailable
    if (!loaded && (url.isBlank() || url == "about:blank")) return null
    if (loaded && connection.needsLocation && !checkingLocation) return unavailable
    val (route, draftID) = OpenCodeServerProtocol.promptRoute(connection, url) ?: return unavailable
    if (route.sessionID == null) {
        if (!loaded) return null
        // Rune still needs a startup directory. Only Solid Home supports native draft activation.
        if (route.directory == null && OpenCodeServerProtocol.isRuneWebUi(connection.version))
            return null
    }
    if (
        !connection.needsLocation &&
            rejectedSessionID != null &&
            route.sessionID == rejectedSessionID
    )
        return unavailable
    return OpenCodeChatInputService.Target(
        panelGeneration,
        connection.generation,
        route,
        revision,
        draftID,
        documentRevision,
        connection.sandboxShadowedRoots,
    )
}
