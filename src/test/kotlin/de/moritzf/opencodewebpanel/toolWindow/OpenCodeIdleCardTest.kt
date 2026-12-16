package de.moritzf.opencodewebpanel.toolWindow

import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeStartupProgress
import javax.swing.JButton
import javax.swing.JProgressBar
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeIdleCardTest {
    @Test
    fun stoppedStateShowsStartButton() {
        onEdt {
            val card = OpenCodeIdleCard {}
            card.show(OpenCodeServerLifecycleState.STOPPED)
            val start = card.startButton
            assertTrue(start.isVisible)
            assertTrue(start.isEnabled)
            assertTrue(start.text == "Start")
            card.show(OpenCodeServerLifecycleState.STOPPED, shared = true)
            assertTrue(start.text == "Connect")
        }
    }

    @Test
    fun restartingStateHidesStartButton() {
        onEdt {
            val card = OpenCodeIdleCard {}
            card.show(OpenCodeServerLifecycleState.RESTARTING)
            assertFalse(card.startButton.isVisible)
        }
    }

    @Test
    fun restartingStateShowsUpgradeStage() {
        onEdt {
            val card = OpenCodeIdleCard {}
            card.show(OpenCodeServerLifecycleState.RESTARTING, stage = "Downloading 50%")
            assertTrue(texts(card).any { it == "Downloading 50%" })
        }
    }

    @Test
    fun startupShowsLiveActivityWithoutMarkupOrDuplicateActions() {
        onEdt {
            val card = OpenCodeIdleCard {}
            card.show(
                OpenCodeServerLifecycleState.STARTING,
                progress =
                    OpenCodeStartupProgress(
                        "Creating sandbox…",
                        "Downloading images may take several minutes.",
                        95_000,
                        95_000,
                        2_000,
                        600_000,
                        listOf("<html>CLI output must stay plain text", "Downloaded image layer"),
                    ),
            )
            val parts = descendants(card.component)
            assertTrue(
                parts.filterIsInstance<JTextArea>().any {
                    it.text.contains("Downloaded image layer")
                },
            )
            assertTrue(
                parts.filterIsInstance<JTextArea>().any { it.text.contains("several minutes") },
            )
            assertTrue(parts.filterIsInstance<JProgressBar>().single().isIndeterminate)
            assertFalse(
                parts.filterIsInstance<JButton>().any {
                    it.isVisible && it.text in setOf("Cancel", "View Log")
                },
            )
            assertTrue(texts(card).any { it.startsWith("Elapsed 1m 35s") })
            card.stopProgressAnimation()
            assertFalse(parts.filterIsInstance<JProgressBar>().single().isIndeterminate)
            card.show(OpenCodeServerLifecycleState.STOPPED)
            assertFalse(parts.filterIsInstance<JProgressBar>().single().isVisible)
        }
    }

    @Test
    fun progressCardUsesAvailableWidthAndWrapsLongExplanations() {
        onEdt {
            for (width in listOf(320, 720)) {
                val card = OpenCodeIdleCard {}
                card.show(
                    OpenCodeServerLifecycleState.STARTING,
                    progress =
                        OpenCodeStartupProgress(
                            "Preparing sandbox…",
                            "A long explanation. ".repeat(20),
                            0,
                            0,
                            0,
                            0,
                            listOf("Preparing…"),
                        ),
                )
                card.component.setSize(width, 600)
                fun layout(container: java.awt.Container) {
                    container.doLayout()
                    container.components.filterIsInstance<java.awt.Container>().forEach(::layout)
                }
                repeat(3) { layout(card.component) }
                val parts = descendants(card.component)
                val log = parts.filterIsInstance<JTextArea>().single { it.rows == 7 }
                assertTrue(
                    "Log must use available width",
                    log.width >= width.coerceAtMost(620) - 64,
                )
                val explanation =
                    parts.filterIsInstance<JTextArea>().single { it.text.startsWith("A long") }
                assertTrue(
                    "The whole explanation must fit",
                    explanation.height >= explanation.preferredSize.height,
                )
                card.stopProgressAnimation()
            }
        }
    }

    private fun descendants(container: java.awt.Container): List<java.awt.Component> =
        container.components.flatMap {
            listOf(it) + if (it is java.awt.Container) descendants(it) else emptyList()
        }

    private fun texts(card: OpenCodeIdleCard) =
        descendants(card.component).filterIsInstance<JTextArea>().map { it.text }

    private fun onEdt(block: () -> Unit) {
        if (SwingUtilities.isEventDispatchThread()) {
            block()
        } else {
            SwingUtilities.invokeAndWait { block() }
        }
    }
}
