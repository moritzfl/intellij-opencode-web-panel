package de.moritzf.opencodewebpanel.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeServerLifecycleTest {

    @Test
    fun sharedHealthRetriesShowAStripWithoutParkingOrReloadingTheDocument() {
        val connected =
            OpenCodeLifecycleStripModel(OpenCodeServerLifecycleState.RUNNING, shared = true)
        val retrying = connected.copy(retrying = true)
        assertEquals("Reconnecting to OpenCode…", formatOpenCodeLifecycleStrip(retrying))
        assertTrue(isOpenCodeLifecycleStripVisible(retrying))
        assertFalse(shouldTickLifecycleStrip(retrying))
        assertNull(parkedEmbeddedCenterCard(retrying.state))
        assertFalse(isOpenCodeLifecycleStripVisible(connected))
    }

    @Test
    fun reloadNeedsARunningServerAndMustNotTriggerAStart() {
        assertFalse(isOpenCodePageReloadEnabled(OpenCodeServerLifecycleState.STARTING))
        assertTrue(isOpenCodePageReloadEnabled(OpenCodeServerLifecycleState.RUNNING))
        assertFalse(isOpenCodePageReloadEnabled(OpenCodeServerLifecycleState.FAILED))
        assertFalse(isOpenCodePageReloadEnabled(OpenCodeServerLifecycleState.RESTARTING))
        assertFalse(isOpenCodePageReloadEnabled(OpenCodeServerLifecycleState.STOPPED))
    }

    @Test
    fun stopActionIsEnabledForRunningOrStartingServer() {
        assertTrue(isOpenCodeServerStopEnabled(OpenCodeServerLifecycleState.STARTING))
        assertTrue(isOpenCodeServerStopEnabled(OpenCodeServerLifecycleState.RUNNING))
        assertTrue(isOpenCodeServerStopEnabled(OpenCodeServerLifecycleState.RESTARTING))
        assertFalse(isOpenCodeServerStopEnabled(OpenCodeServerLifecycleState.FAILED))
        assertFalse(isOpenCodeServerStopEnabled(OpenCodeServerLifecycleState.STOPPED))
    }

    @Test
    fun staleLifecycleEventsAreIgnored() {
        assertTrue(
            shouldApplyPublishedLifecycleState(
                OpenCodeServerLifecycleState.STOPPED,
                OpenCodeServerLifecycleState.STOPPED,
            ),
        )
        assertFalse(
            shouldApplyPublishedLifecycleState(
                OpenCodeServerLifecycleState.STOPPED,
                OpenCodeServerLifecycleState.RUNNING,
            ),
        )
        assertFalse(
            shouldApplyPublishedLifecycleState(
                OpenCodeServerLifecycleState.RUNNING,
                OpenCodeServerLifecycleState.STOPPED,
            ),
        )
    }

    @Test
    fun stopAndRestartHideTheEmbeddedPageWithoutACefNavigation() {
        assertTrue(shouldHideEmbeddedPage(OpenCodeServerLifecycleState.STOPPED))
        assertTrue(shouldHideEmbeddedPage(OpenCodeServerLifecycleState.RESTARTING))
        assertFalse(shouldHideEmbeddedPage(OpenCodeServerLifecycleState.FAILED))
        assertFalse(shouldHideEmbeddedPage(OpenCodeServerLifecycleState.RUNNING))
        assertFalse(shouldHideEmbeddedPage(OpenCodeServerLifecycleState.STARTING))
    }

    @Test
    fun newPanelCreatedDuringRestartParksOnTheIdleCard() {
        assertEquals("idle", parkedEmbeddedCenterCard(OpenCodeServerLifecycleState.RESTARTING))
        assertEquals("idle", parkedEmbeddedCenterCard(OpenCodeServerLifecycleState.STOPPED))
        assertEquals("error", parkedEmbeddedCenterCard(OpenCodeServerLifecycleState.FAILED))
        assertNull(parkedEmbeddedCenterCard(OpenCodeServerLifecycleState.RUNNING))
        assertNull(parkedEmbeddedCenterCard(OpenCodeServerLifecycleState.STARTING))
    }

    @Test
    fun stripStaysVisibleWhileThePageIsOpening() {
        val opening =
            OpenCodeLifecycleStripModel(OpenCodeServerLifecycleState.RUNNING, pageOpening = true)
        assertTrue(isOpenCodeLifecycleStripVisible(opening))
        assertTrue(formatOpenCodeLifecycleStrip(opening).contains("Opening the OpenCode page"))
        assertFalse(isOpenCodeLifecycleStripVisible(opening.copy(pageOpening = false)))
        assertTrue(
            isOpenCodeLifecycleStripVisible(
                opening.copy(state = OpenCodeServerLifecycleState.STARTING),
            ),
        )
        assertTrue(
            isOpenCodeLifecycleStripVisible(
                opening.copy(state = OpenCodeServerLifecycleState.RESTARTING),
            ),
        )
        assertFalse(
            isOpenCodeLifecycleStripVisible(
                opening.copy(state = OpenCodeServerLifecycleState.STOPPED),
            ),
        )
        assertFalse(
            isOpenCodeLifecycleStripVisible(
                opening.copy(state = OpenCodeServerLifecycleState.FAILED),
            ),
        )
    }

    @Test
    fun pageOpeningStripStaysHiddenAfterThePageHasPainted() {
        assertTrue(
            shouldShowPageOpeningStatus(pageLoadInProgress = true, openCodePagePainted = false),
        )
        assertFalse(
            shouldShowPageOpeningStatus(pageLoadInProgress = true, openCodePagePainted = true),
        )
        assertFalse(
            shouldShowPageOpeningStatus(pageLoadInProgress = false, openCodePagePainted = false),
        )
        assertFalse(
            shouldShowPageOpeningStatus(pageLoadInProgress = false, openCodePagePainted = true),
        )
    }

    @Test
    fun startupErrorCardIsShownForFailedStarts() {
        assertTrue(shouldShowStartupError(OpenCodeServerLifecycleState.FAILED))
        assertFalse(shouldShowStartupError(OpenCodeServerLifecycleState.STOPPED))
        assertFalse(shouldShowStartupError(OpenCodeServerLifecycleState.RUNNING))
        assertFalse(shouldShowStartupError(OpenCodeServerLifecycleState.STARTING))
        assertFalse(shouldShowStartupError(OpenCodeServerLifecycleState.RESTARTING))
    }

    @Test
    fun cancelledStripIsNotUnhealthy() {
        val html =
            formatOpenCodeLifecycleStrip(
                OpenCodeLifecycleStripModel(OpenCodeServerLifecycleState.FAILED, cancelled = true),
            )
        assertTrue(html.contains("Cancelled"))
        assertFalse(html.contains("Failed"))
        assertTrue(
            isOpenCodeLifecycleStripVisible(
                OpenCodeLifecycleStripModel(OpenCodeServerLifecycleState.FAILED, cancelled = true),
            ),
        )
        assertFalse(
            shouldTickLifecycleStrip(
                OpenCodeLifecycleStripModel(
                    OpenCodeServerLifecycleState.STOPPED,
                    cancelled = true,
                    recovery = OpenCodeRecoveryNotice("old recovery", 1),
                ),
            ),
        )
    }

    @Test
    fun startingStripFocusesOnCurrentStageRatherThanElapsedAndOldRecovery() {
        val html =
            formatOpenCodeLifecycleStrip(
                OpenCodeLifecycleStripModel(
                    OpenCodeServerLifecycleState.STARTING,
                    stage = "Creating sandbox…",
                    elapsedMillis = 65_000,
                    recovery = OpenCodeRecoveryNotice("sandbox serve was not responding", 1_000),
                ),
                nowMillis = 4_000,
            )
        assertTrue(html.contains("Creating sandbox"))
        assertFalse(html.contains("1m 05s"))
        assertFalse(html.contains("Last recovery"))
        assertFalse(html.contains("sandbox serve was not responding"))
    }

    @Test
    fun recoveryKeepsTheStripVisibleOnARunningServer() {
        val notice = OpenCodeRecoveryNotice("stalled renderer heartbeat", 1)
        val model =
            OpenCodeLifecycleStripModel(OpenCodeServerLifecycleState.RUNNING, recovery = notice)
        assertTrue(isOpenCodeLifecycleStripVisible(model))
        assertTrue(shouldTickLifecycleStrip(model))
        assertTrue(
            formatOpenCodeLifecycleStrip(model, nowMillis = 1)
                .contains("stalled renderer heartbeat"),
        )
        assertEquals(
            notice,
            visibleRecoveryNotice(
                notice,
                OpenCodeServerLifecycleState.RUNNING,
                true,
                false,
                1 + 5_000,
            ),
        )
        assertNull(
            visibleRecoveryNotice(
                notice,
                OpenCodeServerLifecycleState.RUNNING,
                pagePainted = true,
                pageLoadInProgress = false,
                nowMillis = 1 + RECOVERY_BANNER_MILLIS,
            ),
        )
        assertEquals(
            notice,
            visibleRecoveryNotice(
                notice,
                OpenCodeServerLifecycleState.RUNNING,
                true,
                true,
                1 + RECOVERY_BANNER_MILLIS,
            ),
        )
    }

    @Test
    fun restartingStripLeavesElapsedTimeToTheResponsiveLayout() {
        val html =
            formatOpenCodeLifecycleStrip(
                OpenCodeLifecycleStripModel(
                    OpenCodeServerLifecycleState.RESTARTING,
                    stage = "Upgrading OpenCode…",
                    elapsedMillis = 12_000,
                ),
            )
        assertTrue(html.contains("Restarting"))
        assertTrue(html.contains("Upgrading OpenCode"))
        assertFalse(html.contains("12s"))
        assertTrue(
            isOpenCodeLifecycleStripVisible(
                OpenCodeLifecycleStripModel(
                    OpenCodeServerLifecycleState.RESTARTING,
                    stage = "Downloading 50%",
                ),
            ),
        )
    }

    @Test
    fun elapsedFormatterUsesMinutes() {
        assertEquals("0s", formatElapsedMillis(0))
        assertEquals("12s", formatElapsedMillis(12_400))
        assertEquals("1m 05s", formatElapsedMillis(65_000))
        assertEquals("15h 14m", formatElapsedMillis(914 * 60_000))
    }

    @Test
    fun documentLoadTreatsCefStatusZeroAsSuccess() {
        assertTrue(isSuccessfulOpenCodeDocumentLoad(0))
        assertTrue(isSuccessfulOpenCodeDocumentLoad(200))
        assertTrue(isSuccessfulOpenCodeDocumentLoad(304))
        assertFalse(isSuccessfulOpenCodeDocumentLoad(401))
        assertFalse(isSuccessfulOpenCodeDocumentLoad(404))
        assertFalse(isSuccessfulOpenCodeDocumentLoad(500))
    }
}
