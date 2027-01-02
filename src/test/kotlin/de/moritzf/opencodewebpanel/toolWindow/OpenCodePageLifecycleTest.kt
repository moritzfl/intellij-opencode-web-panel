package de.moritzf.opencodewebpanel.toolWindow

import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodePageLifecycleTest {
    private var now = 1L
    private val page = OpenCodePageLifecycle { now }

    @Test
    fun normalizedAddressStillInstallsTheSessionReporterOnceAfterEachLoad() {
        repeat(2) {
            val document = page.documentStarted()
            page.addressChanged()
            val initial = page.browserRevision
            assertEquals(
                OpenCodePageLifecycle.SessionUpdate.CHANGED_ONLY,
                page.sessionUpdate(initial),
            )
            // Rune dropped a stale directory parameter before onLoadEnd reached the EDT.
            page.addressChanged()
            page.visible(document)
            assertEquals(OpenCodePageLifecycle.SessionUpdate.STALE, page.sessionUpdate(initial))
            assertEquals(
                OpenCodePageLifecycle.SessionUpdate.REFRESH,
                page.sessionUpdate(page.browserRevision),
            )
            page.addressChanged()
            assertEquals(
                OpenCodePageLifecycle.SessionUpdate.CHANGED_ONLY,
                page.sessionUpdate(page.browserRevision),
            )
        }
    }

    @Test
    fun splitAddressesRejectLateChangesAfterSwitchReloadAndStop() {
        val first = page.documentStarted()
        assertFalse(page.recordSplitAddress(first, 1, "loading"))
        page.visible(first)
        assertTrue(page.recordSplitAddress(first, 1, "home"))
        assertTrue(page.recordSplitAddress(first, 3, "second"))
        assertFalse(page.recordSplitAddress(first, 2, "first"))
        assertEquals("second", page.splitAddress)
        val next = page.documentStarted()
        page.visible(next)
        assertNull(page.splitAddress)
        assertFalse(page.recordSplitAddress(first, 4, "stale"))
        assertTrue(page.recordSplitAddress(next, 1, "new"))
        page.reset()
        assertNull(page.splitAddress)
        assertFalse(page.recordSplitAddress(next, 2, "parked"))
    }

    @Test
    fun registrationRetriesBelongToOneLoadedDocumentAndServer() {
        val server =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "",
                "2.6.7",
                OpenCodeWireProtocol.V2_CLI,
                1,
                0,
            )
        val document = page.documentStarted()
        assertNull(page.beginLocationCheck(document, server))
        page.visible(document)
        assertNull(page.beginLocationCheck(document, server.copy(locationDirectory = "/project")))
        assertNull(
            page.beginLocationCheck(
                document,
                server.copy(wireProtocol = OpenCodeWireProtocol.V1_18),
            ),
        )
        val original = checkNotNull(page.beginLocationCheck(document, server))
        assertTrue(page.checkingLocation(server))
        page.addressChanged()
        assertNull(page.beginLocationCheck(document, server))
        assertTrue(page.finishLocationCheck(original))
        assertFalse(page.checkingLocation(server))
        val retry = checkNotNull(page.beginLocationCheck(document, server))
        assertFalse(page.finishLocationCheck(original))
        assertTrue(page.checkingLocation(server))
        val restarted = server.copy(generation = 2)
        assertFalse(page.checkingLocation(restarted))
        val replacement = checkNotNull(page.beginLocationCheck(document, restarted))
        assertFalse(page.finishLocationCheck(retry))
        assertTrue(page.checkingLocation(restarted))
        val reloaded = page.documentStarted()
        assertFalse(page.checkingLocation(restarted))
        page.visible(reloaded)
        assertNull(page.beginLocationCheck(document, restarted))
        val latest = checkNotNull(page.beginLocationCheck(reloaded, restarted))
        assertFalse(page.finishLocationCheck(replacement))
        assertTrue(page.checkingLocation(restarted))
        page.reset()
        assertFalse(page.finishLocationCheck(latest))
        assertFalse(page.checkingLocation(restarted))
    }

    @Test
    fun onlyBareRuneSessionNormalizationPreservesPromptTargets() {
        val origin = "http://ocwp-test.localhost:4096"
        val connection =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "",
                "2.6.7",
                OpenCodeWireProtocol.V2_CLI,
                1,
                0,
                browserUrl = origin,
                locationDirectory = "/my project",
            )
        val original = "$origin/?session=ses_first&directory=%2Fmy+project"
        fun change(url: String, server: OpenCodeServerConnection? = connection) {
            page.addressChanged(OpenCodeServerProtocol.promptRoute(server, url))
        }
        page.documentStarted()
        change(original)
        val initial = page.promptRevision
        change("$origin/?directory=/my%20project&session=ses_first")
        assertEquals(initial, page.promptRevision)
        assertTrue(page.browserRevision > initial)
        page.invalidatePromptTarget()
        val moved = page.promptRevision
        assertTrue(moved > initial)
        change(original)
        assertEquals(moved, page.promptRevision)

        for (different in
            listOf(
                "$origin/?directory=/my+project&session=ses_other",
                "$origin/?directory=/other&session=ses_first",
                "$origin/?directory=/my+project",
                "$origin/?session=ses_first",
                "$original&settings=",
                "$original&view=review",
                "$original&session=ses_first",
                "$original&directory=/my+project",
                "$original#view",
                "$original%",
                original.replace(origin, connection.url),
            )) {
            val before = page.promptRevision
            change(different)
            assertTrue(different, page.promptRevision > before)
            change(original)
            assertTrue("Returning must not revive a capture", page.promptRevision > before)
        }
        for (other in listOf(null, connection.copy(version = "2.5.1"))) {
            val before = page.promptRevision
            change(original, other)
            assertTrue(page.promptRevision > before)
            change(original)
        }
        val beforeReload = page.promptRevision
        page.documentStarted()
        assertTrue(page.promptRevision > beforeReload)
        change(original)
        val beforeStop = page.promptRevision
        page.reset()
        assertTrue(page.promptRevision > beforeStop)
    }

    @Test
    fun lateRuneStartupReplacementKeepsOnlyTheSameProjectDraftInThisDocument() {
        val origin = "http://ocwp-test.localhost:4096"
        val connection =
            OpenCodeServerConnection(
                origin,
                "",
                "2.6.7",
                OpenCodeWireProtocol.V2_CLI,
                1,
                0,
                locationDirectory = "/my project",
            )
        fun change(query: String) {
            page.addressChanged(
                OpenCodeServerProtocol.promptRoute(connection, "$origin/$query"),
            )
        }
        val document = page.documentStarted()
        change("?directory=%2Fmy+project")
        page.visible(document)
        val initial = page.promptRevision
        val browser = page.browserRevision
        val draft = "?directory=/my%20project"
        change(draft)
        assertEquals(initial, page.promptRevision)
        assertTrue(page.browserRevision > browser)
        for (different in
            listOf(
                "",
                "?directory=/other",
                "$draft&settings=1",
                "$draft&view=files",
                "$draft&directory=/my%20project",
                "$draft&session=ses_other",
                "$draft#fragment",
            )) {
            val before = page.promptRevision
            change(different)
            assertTrue(different, page.promptRevision > before)
            change(draft)
            assertTrue(page.promptRevision > before)
        }
        val beforeReload = page.promptRevision
        page.documentStarted()
        change(draft)
        assertTrue(page.promptRevision > beforeReload)
    }

    @Test
    fun duplicateSolidCallbacksCountAsOneHomeToDraftTransition() {
        val origin = "http://127.0.0.1:4096"
        val server =
            OpenCodeServerConnection(origin, "", "1.18.0", OpenCodeWireProtocol.V1_18, 1, 0)
        fun change(path: String) {
            page.addressChanged(OpenCodeServerProtocol.promptRoute(server, "$origin/$path"))
        }
        page.documentStarted()
        change("")
        val home = page.promptRevision
        val browser = page.browserRevision
        change("")
        val draft = "new-session?draftId=one"
        change(draft)
        change(draft)
        assertEquals(home + 1, page.promptRevision)
        assertEquals(browser + 3, page.browserRevision)
        for (away in listOf("", "new-session?draftId=two", "$draft&view=files", "$draft#view")) {
            val before = page.promptRevision
            change(away)
            change(draft)
            assertEquals(before + 2, page.promptRevision)
        }
        val before = page.promptRevision
        page.documentStarted()
        change(draft)
        assertTrue(page.promptRevision > before)
    }

    @Test
    fun browserMustSubscribeBeforeItCanReceiveExternalReplies() {
        val revision = page.documentStarted()
        page.visible(revision)
        assertFalse(page.receivesEvents(1))
        val first = checkNotNull(page.subscribing(revision, 1))
        assertFalse(page.receivesEvents(1))
        first.response(401, "text/event-stream")
        assertFalse(page.receivesEvents(1))
        first.response(200, "text/html")
        assertFalse(page.receivesEvents(1))
        first.response(200, "text/event-stream")
        assertTrue(page.receivesEvents(1))
        page.addressChanged()
        assertTrue(page.receivesEvents(1))
        assertFalse(page.receivesEvents(2))
        val reconnect = checkNotNull(page.subscribing(revision, 1))
        assertFalse(page.receivesEvents(1))
        reconnect.response(200, "text/event-stream")
        first.closed()
        assertTrue(page.receivesEvents(1))
        reconnect.closed()
        assertFalse(page.receivesEvents(1))
        reconnect.response(200, "text/event-stream")
        assertFalse(page.receivesEvents(1))
    }

    @Test
    fun offlineStartupRetriesStopAtTheFirstRequestAndResetOnlyForANewDocument() {
        val revision = page.documentStarted()
        assertFalse(page.awaitingFirstEventRequest)
        page.visible(revision)
        assertTrue(page.awaitingFirstEventRequest)
        val first = checkNotNull(page.subscribing(revision, 1))
        assertFalse(page.awaitingFirstEventRequest)
        first.response(401, "application/json")
        first.closed()
        page.addressChanged()
        assertFalse(page.awaitingFirstEventRequest)
        val next = page.documentStarted()
        assertFalse(page.awaitingFirstEventRequest)
        page.visible(next)
        assertNull(page.subscribing(revision, 1))
        assertTrue(page.awaitingFirstEventRequest)
        page.willNavigate()
        assertFalse(page.awaitingFirstEventRequest)
    }

    @Test
    fun readinessCallbacksReflectTheCurrentDocumentAndStream() {
        val ready = mutableListOf<Boolean>()
        lateinit var lifecycle: OpenCodePageLifecycle
        lifecycle =
            OpenCodePageLifecycle(
                onReadinessChanged = {
                    ready += lifecycle.loadSucceeded && lifecycle.receivesEvents(1)
                },
            )
        val document = lifecycle.documentStarted()
        lifecycle.visible(document)
        lifecycle.visible(document)
        val first = checkNotNull(lifecycle.subscribing(document, 1))
        first.response(200, "text/event-stream")
        first.response(200, "text/event-stream")
        val second = checkNotNull(lifecycle.subscribing(document, 1))
        second.response(200, "text/event-stream")
        first.closed()
        assertTrue(ready.last())
        second.closed()
        assertFalse(ready.last())
        val third = checkNotNull(lifecycle.subscribing(document, 1))
        third.response(200, "text/event-stream")
        assertTrue(ready.last())
        lifecycle.reset()
        assertFalse(ready.last())
        assertEquals(listOf(false, true, false, true, false, true, false), ready)
    }

    @Test
    fun previousDocumentsCannotAcknowledgeAReplacementOrRestart() {
        val revision = page.documentStarted()
        val old = checkNotNull(page.subscribing(revision, 1))
        val next = page.documentStarted()
        old.response(200, "text/event-stream")
        assertFalse(page.visible(revision))
        assertFalse(page.loadSucceeded)
        assertFalse(page.painted)
        assertFalse(page.receivesEvents(1))
        val current = checkNotNull(page.subscribing(next, 1))
        current.response(200, "text/event-stream")
        assertTrue(page.visible(next))
        assertTrue(page.loadSucceeded)
        assertNull(page.subscribing(revision, 1))
        assertTrue(page.receivesEvents(1))
        page.willNavigate()
        assertFalse(page.receivesEvents(1))
        val closing = page.documentStarted()
        val late = checkNotNull(page.subscribing(closing, 1))
        page.reset()
        late.response(200, "text/event-stream")
        assertFalse(page.visible(closing))
        assertFalse(page.loadSucceeded)
        assertFalse(page.receivesEvents(1))
    }

    @Test
    fun addressChangeDismissesOpeningWithoutAcknowledgingRenderer() {
        page.begin("http://localhost:4096/")
        val token = page.armWatchdog()
        page.addressChanged()
        page.dismissOpening()
        assertFalse(page.loadSucceeded)
        assertFalse(page.painted)
        assertFalse(page.loadInProgress)
        now += 30_000
        assertEquals(OpenCodePageLifecycle.Timeout.NONE, page.timeout(token))
    }

    @Test
    fun retriesExhaustAndNewExplicitLoadGetsFreshBudget() {
        page.begin("target")
        repeat(2) {
            val token = page.armWatchdog()
            now += 20_000
            assertEquals(OpenCodePageLifecycle.Timeout.RETRY, page.timeout(token))
            page.begin("target", resetRetryBudget = false)
        }
        now += 20_000
        assertEquals(OpenCodePageLifecycle.Timeout.GAVE_UP, page.timeout(page.armWatchdog()))
        assertTrue(page.gaveUp)
        assertFalse(page.loadInProgress)
        page.begin("new")
        assertFalse(page.gaveUp)
        assertEquals(0, page.retryCount)
        assertEquals(OpenCodePageLifecycle.Timeout.NONE, page.timeout(page.armWatchdog()))
    }

    @Test
    fun completionAndNewDocumentsInvalidateDelayedRetries() {
        val revision = page.documentStarted()
        page.begin("target")
        val pending = page.invalidatePendingLoad()
        assertTrue(page.acceptsPendingLoad(pending, revision))
        page.visible(revision)
        assertFalse(page.acceptsPendingLoad(pending, revision))
        val next = page.documentStarted()
        assertFalse(page.acceptsPendingLoad(pending, revision))
        val token = page.armWatchdog()
        page.visible(next)
        now += 20_000
        assertEquals(OpenCodePageLifecycle.Timeout.NONE, page.timeout(token))
    }

    @Test
    fun stopFailureAndDisposeInvalidatePendingWorkAndClearPresentation() {
        page.begin("target")
        val pending = page.invalidatePendingLoad()
        val watchdog = page.armWatchdog()
        val documentRevision = page.documentRevision
        val browserRevision = page.browserRevision
        page.reset()
        assertEquals(documentRevision + 1, page.documentRevision)
        assertEquals(browserRevision + 1, page.browserRevision)
        val currentPending = page.invalidatePendingLoad()
        assertFalse(page.acceptsPendingLoad(currentPending, documentRevision))
        assertFalse(page.acceptsPendingLoad(pending))
        now += 20_000
        assertEquals(OpenCodePageLifecycle.Timeout.NONE, page.timeout(watchdog))
        assertFalse(page.loadInProgress)
        assertFalse(page.painted)
        assertFalse(page.gaveUp)
        assertNull(page.targetUrl)
    }
}
