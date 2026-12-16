package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.ui.components.JBLabel
import de.moritzf.opencodewebpanel.server.OpenCodeLifecycleStripModel
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.SwingUtilities
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeLifecycleStatusPanelTest {
    @Test
    fun repeatedOpeningUpdatesDoNotRequestParentRelayout() {
        onEdt {
            val panel = OpenCodeLifecycleStatusPanel()

            assertTrue(panel.update(OpenCodeServerLifecycleState.RUNNING, pageOpening = true))
            assertFalse(panel.update(OpenCodeServerLifecycleState.RUNNING, pageOpening = true))
        }
    }

    @Test
    fun hidingTheStripAfterThePagePaintsRequestsParentRelayout() {
        onEdt {
            val panel = OpenCodeLifecycleStatusPanel()

            assertTrue(panel.update(OpenCodeServerLifecycleState.RUNNING, pageOpening = true))
            assertTrue(panel.update(OpenCodeServerLifecycleState.RUNNING, pageOpening = false))
            assertFalse(panel.update(OpenCodeServerLifecycleState.RUNNING, pageOpening = false))
        }
    }

    @Test
    fun stoppedHidesTheStripAndRestartingKeepsIt() {
        onEdt {
            val panel = OpenCodeLifecycleStatusPanel()

            assertTrue(panel.update(OpenCodeServerLifecycleState.STARTING))
            assertTrue(panel.component.isVisible)
            assertTrue(panel.update(OpenCodeServerLifecycleState.STOPPED))
            assertFalse(panel.component.isVisible)
            assertTrue(
                panel.update(
                    OpenCodeServerLifecycleState.RESTARTING,
                    stage = "Upgrading OpenCode…",
                ),
            )
            assertTrue(panel.component.isVisible)
        }
    }

    @Test
    fun cancelAndViewLogArePinnedOnlyForTheApplicableRuntime() {
        onEdt {
            var cancelled = false
            var opened = false
            val panel =
                OpenCodeLifecycleStatusPanel(
                    onCancel = { cancelled = true },
                    onViewLog = { opened = true },
                )
            assertTrue(panel.update(OpenCodeServerLifecycleState.STARTING))
            val log =
                panel.component.components
                    .filterIsInstance<JPanel>()
                    .single()
                    .components
                    .filterIsInstance<JButton>()
                    .single { it.text == "View Log" }
            assertTrue(panel.cancelButton.isVisible)
            assertTrue(log.isVisible)
            panel.cancelButton.doClick(0)
            log.doClick(0)
            assertTrue(cancelled && opened)
            val starting = OpenCodeLifecycleStripModel(OpenCodeServerLifecycleState.STARTING)
            panel.update(starting.copy(logAvailable = false))
            assertFalse(log.isEnabled)
            assertTrue(log.toolTipText.contains("this start"))
            panel.update(starting.copy(loggingEnabled = false))
            assertFalse(log.isEnabled)
            assertTrue(log.toolTipText.contains("logging is off"))
            panel.update(starting.copy(shared = true))
            assertFalse(log.isVisible)
            assertTrue(panel.cancelButton.isVisible)
            assertTrue(panel.update(OpenCodeServerLifecycleState.FAILED, cancelled = true))
            assertTrue(panel.component.isVisible)
            assertFalse(panel.cancelButton.isVisible)
            assertFalse(log.isVisible)
        }
    }

    @Test
    fun statusTextDoesNotOverlapButtonsWhenNarrow() {
        onEdt {
            val panel = OpenCodeLifecycleStatusPanel()
            panel.update(
                OpenCodeServerLifecycleState.RESTARTING,
                stage = "Creating sandbox…",
                elapsedMillis = 11_000,
            )
            val strip = panel.component
            strip.setSize(310, strip.preferredSize.height.coerceAtLeast(32))
            strip.doLayout()
            val label =
                strip.components.filterIsInstance<JBLabel>().single { "Restarting" in it.text }
            val buttonBar =
                strip.components.filterIsInstance<JPanel>().single { it.componentCount > 0 }
            assertTrue(
                "status text must yield to Cancel / View log",
                label.bounds.x + label.bounds.width <= buttonBar.bounds.x,
            )
            assertTrue("The short status must fit", label.preferredSize.width <= label.width)
            assertTrue(label.toolTipText.contains("Creating sandbox"))
            strip.setSize(810, strip.height)
            strip.doLayout()
            assertTrue(
                "The stage must return when the panel widens",
                label.text.contains("Creating sandbox"),
            )
            assertTrue(label.text.contains("11s"))
        }
    }

    @Test
    fun failureLeavesRecoveryToTheErrorCard() {
        onEdt {
            val panel = OpenCodeLifecycleStatusPanel()

            assertTrue(panel.update(OpenCodeServerLifecycleState.STARTING))
            assertTrue(panel.update(OpenCodeServerLifecycleState.FAILED))
            assertFalse(panel.component.isVisible)
            assertFalse(panel.update(OpenCodeServerLifecycleState.FAILED))
        }
    }

    private fun onEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) {
            block()
        } else {
            SwingUtilities.invokeAndWait { block() }
        }
    }
}
