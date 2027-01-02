package de.moritzf.opencodewebpanel.toolWindow

import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol

/**
 * Page-load transitions, independent of CEF, alarms and Swing presentation. UI transitions run on
 * the EDT; CEF callbacks update the volatile revisions, load acknowledgement and event
 * subscription.
 */
internal class OpenCodePageLifecycle(
    private val onReadinessChanged: () -> Unit = {},
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    @Volatile
    var loadSucceeded = false
        private set(value) {
            if (field == value) return
            field = value
            onReadinessChanged()
        }

    var loadInProgress = false
        private set

    var painted = false
        private set

    var gaveUp = false
        private set

    var targetUrl: String? = null
        private set

    var retryCount = 0
        private set

    private var startedAtMillis = 0L
    private var watchdogGeneration = 0L
    private var pendingLoadGeneration = 0L

    /** Originating callback generation; advanced by every full document start and reset. */
    @Volatile
    var documentRevision = 0L
        private set

    @Volatile
    var browserRevision = 0L
        private set

    // Keep navigation and Settings sensitive to every callback. Repeated reports of the same
    // chat can preserve a queued action. In-page checks still have to verify the active tab.
    @Volatile
    var promptRevision = 0L
        private set

    private var lastPromptRoute: OpenCodeServerProtocol.PromptRoute? = null
    private var checkedDocument = -1L
    private var splitSequence = 0L

    @Volatile
    var splitAddress: String? = null
        private set

    /** Remote queries may arrive out of order or after a same-origin reload. */
    @Synchronized
    fun recordSplitAddress(document: Long, sequence: Long, url: String): Boolean {
        if (!loadSucceeded || document != documentRevision || sequence <= splitSequence)
            return false
        splitSequence = sequence
        splitAddress = url
        return true
    }

    enum class SessionUpdate {
        STALE,
        CHANGED_ONLY,
        REFRESH,
    }

    /**
     * The SPA may normalize the URL while onLoadEnd is waiting for the EDT. The first current
     * address after load must recheck the session and install its listeners in this document, even
     * if the session ID is unchanged or was resolved before the page finished loading.
     */
    @Synchronized
    fun sessionUpdate(revision: Long): SessionUpdate {
        if (revision != browserRevision) return SessionUpdate.STALE
        if (!loadSucceeded || checkedDocument == documentRevision) return SessionUpdate.CHANGED_ONLY
        checkedDocument = documentRevision
        return SessionUpdate.REFRESH
    }

    // A Location is shared by every route in the document. A reload or a new serve on the same
    // port must not inherit the previous check, even if its HTTP response is still pending.
    class LocationCheck(val generation: Long, val url: String)

    private var locationCheck: LocationCheck? = null

    @Synchronized
    fun checkingLocation(target: OpenCodeServerConnection): Boolean =
        locationCheck?.let { it.generation == target.generation && it.url == target.url } == true

    @Synchronized
    fun beginLocationCheck(revision: Long, target: OpenCodeServerConnection): LocationCheck? {
        if (
            !loadSucceeded ||
                revision != documentRevision ||
                !target.needsLocation ||
                checkingLocation(target)
        )
            return null
        return LocationCheck(target.generation, target.url).also { locationCheck = it }
    }

    @Synchronized
    fun finishLocationCheck(check: LocationCheck): Boolean {
        if (locationCheck !== check) return false
        locationCheck = null
        return loadSucceeded
    }

    // Rune can finish its initial history read before it subscribes to new messages. The JVM's
    // own event reader cannot tell us whether this particular browser will receive a fast reply.
    @Volatile private var browserEvents: EventSubscription? = null

    class EventSubscription(
        val generation: Long,
        private val changed: (EventSubscription) -> Unit,
    ) {
        private var closed = false

        @Volatile
        var connected = false
            private set(value) {
                if (field == value) return
                field = value
                changed(this)
            }

        @Synchronized
        fun response(status: Int, mimeType: String?) {
            if (closed) return
            connected = status == 200 && mimeType.equals("text/event-stream", ignoreCase = true)
        }

        @Synchronized
        fun closed() {
            closed = true
            connected = false
        }
    }

    /** A late response or close only affects its own request, even after a same-URL reload. */
    @Synchronized
    fun subscribing(revision: Long, generation: Long): EventSubscription? {
        if (revision != documentRevision) return null
        val previous = browserEvents
        val next = EventSubscription(generation) { if (browserEvents === it) onReadinessChanged() }
        browserEvents = next
        if (previous?.connected == true) onReadinessChanged()
        return next
    }

    fun receivesEvents(generation: Long): Boolean =
        browserEvents?.let { it.generation == generation && it.connected } == true

    // Once the first request starts, Rune owns the handshake and all subsequent reconnects.
    val awaitingFirstEventRequest: Boolean
        get() = loadSucceeded && browserEvents == null

    @Synchronized
    fun documentStarted(): Long {
        locationCheck = null
        browserEvents = null
        splitAddress = null
        splitSequence = 0
        documentRevision++
        addressChanged()
        loadSucceeded = false
        return documentRevision
    }

    @Synchronized
    fun addressChanged(route: OpenCodeServerProtocol.PromptRoute? = null) {
        browserRevision++
        if (route == null || route != lastPromptRoute) invalidatePromptTarget()
        lastPromptRoute = route
    }

    /** A session can move to another Location without changing the address. */
    @Synchronized
    fun invalidatePromptTarget() {
        promptRevision++
    }

    fun begin(target: String? = null, resetRetryBudget: Boolean = true) {
        loadSucceeded = false
        loadInProgress = true
        gaveUp = false
        if (target != null) targetUrl = target
        if (resetRetryBudget) {
            retryCount = 0
            startedAtMillis = nowMillis()
        } else if (startedAtMillis == 0L) {
            startedAtMillis = nowMillis()
        }
    }

    /** A CEF navigation or renderer exit can race an EDT load completion, even at the same URL. */
    @Synchronized
    fun visible(revision: Long): Boolean {
        if (revision != documentRevision) return false
        if (loadSucceeded) return true
        painted = true
        loadSucceeded = true
        gaveUp = false
        dismissOpening()
        return true
    }

    /** SPA address changes hide the strip but are not proof of a loaded/healthy renderer. */
    fun dismissOpening() {
        loadInProgress = false
        watchdogGeneration++
        retryCount = 0
        startedAtMillis = 0L
        targetUrl = null
    }

    @Synchronized
    fun reset() {
        // Queued CEF completions must not acknowledge a document from before Stop/Reset.
        documentStarted()
        invalidatePendingLoad()
        dismissOpening()
        gaveUp = false
        painted = false
    }

    fun keepCurrentPage() {
        loadInProgress = false
        startedAtMillis = 0L
        targetUrl = null
    }

    fun forgetTarget() {
        targetUrl = null
    }

    fun willNavigate() {
        browserEvents = null
        loadSucceeded = false
    }

    fun invalidatePendingLoad(): Long = ++pendingLoadGeneration

    fun acceptsPendingLoad(token: Long, revision: Long? = null): Boolean =
        token == pendingLoadGeneration &&
            (revision == null || (revision == documentRevision && !loadSucceeded))

    fun armWatchdog(): Long = ++watchdogGeneration

    enum class Timeout {
        NONE,
        RETRY,
        GAVE_UP,
    }

    fun timeout(token: Long): Timeout {
        if (token != watchdogGeneration) return Timeout.NONE
        val elapsed = if (startedAtMillis == 0L) 0L else nowMillis() - startedAtMillis
        if (OpenCodePageLoadWatchdog.shouldRetry(loadSucceeded, retryCount, elapsed)) {
            retryCount++
            return Timeout.RETRY
        }
        if (!loadSucceeded && retryCount >= OpenCodePageLoadWatchdog.MAX_RETRIES) {
            loadInProgress = false
            gaveUp = true
            startedAtMillis = 0L
            return Timeout.GAVE_UP
        }
        return Timeout.NONE
    }
}
