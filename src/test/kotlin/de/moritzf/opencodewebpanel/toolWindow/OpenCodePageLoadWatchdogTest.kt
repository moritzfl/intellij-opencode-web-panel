package de.moritzf.opencodewebpanel.toolWindow

import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodePageLoadWatchdogTest {
    @Test
    fun doesNotRetryWhileTheFirstLoadIsStillInsideTheBudget() {
        assertFalse(
            OpenCodePageLoadWatchdog.shouldRetry(
                succeeded = false,
                retryCount = 0,
                elapsedMillis = 8_000,
                timeoutMillis = 20_000,
            ),
        )
    }

    @Test
    fun retriesAfterTheBudgetIfTheDocumentNeverFinished() {
        assertTrue(
            OpenCodePageLoadWatchdog.shouldRetry(
                succeeded = false,
                retryCount = 0,
                elapsedMillis = 20_000,
            ),
        )
    }

    @Test
    fun doesNotRetryASuccessfulLoad() {
        assertFalse(
            OpenCodePageLoadWatchdog.shouldRetry(
                succeeded = true,
                retryCount = 0,
                elapsedMillis = 60_000,
            ),
        )
    }

    @Test
    fun stopsAfterTheRetryCap() {
        assertFalse(
            OpenCodePageLoadWatchdog.shouldRetry(
                succeeded = false,
                retryCount = OpenCodePageLoadWatchdog.MAX_RETRIES,
                elapsedMillis = 60_000,
            ),
        )
    }

    @Test
    fun exactLoadsKeepTheirBudgetEvenWithoutAnAddressableSession() {
        val origin = "http://127.0.0.1:4096"
        val other = "http://ocwp-other.localhost:4096"
        for (page in listOf("$origin/settings", "$origin/server/foreign/session/ses_1")) {
            assertTrue(OpenCodePageLoadWatchdog.matchesTarget(origin, page, page))
            assertFalse(OpenCodeServerProtocol.isOpenCodeRouteAlreadyOpen(origin, page, page))
        }
        assertFalse(OpenCodePageLoadWatchdog.matchesTarget(origin, other, other))
        assertFalse(OpenCodePageLoadWatchdog.matchesTarget(origin, "$origin/settings", "$origin/"))
        assertTrue(
            OpenCodePageLoadWatchdog.matchesTarget(
                origin,
                OpenCodeServerProtocol.buildServerSessionUrl(origin, "ses_1"),
                "$origin/L3RtcA/session/ses_1",
            ),
        )
    }

    @Test
    fun retriesTheExactRequestedNavigation() {
        val serverUrl = "http://127.0.0.1:4096"
        val notificationTarget =
            OpenCodeServerProtocol.buildServerSessionUrl(serverUrl, "ses_notification") +
                "?tab=review"

        assertEquals(
            notificationTarget,
            OpenCodePageLoadWatchdog.retryTarget(
                serverUrl,
                requestedUrl = notificationTarget,
                currentUrl = OpenCodeServerProtocol.buildServerSessionUrl(serverUrl, "ses_startup"),
            ),
        )
    }

    @Test
    fun retryTargetFallsBackOnlyToAnOpenCodeUrl() {
        val serverUrl = "http://127.0.0.1:4096"
        val current = OpenCodeServerProtocol.buildServerSessionUrl(serverUrl, "ses_current")

        assertEquals(current, OpenCodePageLoadWatchdog.retryTarget(serverUrl, null, current))
        assertEquals(
            "$serverUrl/",
            OpenCodePageLoadWatchdog.retryTarget(serverUrl, "https://example.com", "about:blank"),
        )
    }
}
