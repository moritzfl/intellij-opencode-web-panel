package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.ApplicationRule
import de.moritzf.opencodewebpanel.configuration.OpenCodeCommandOrigin
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval
import de.moritzf.opencodewebpanel.features.ApprovedCustomCommand
import de.moritzf.opencodewebpanel.features.OpenCodeChatInputService
import de.moritzf.opencodewebpanel.features.OpenCodeCustomCommandRequest
import de.moritzf.opencodewebpanel.features.OpenCodeDirectPromptKind
import de.moritzf.opencodewebpanel.features.OpenCodeDirectPromptRequest
import de.moritzf.opencodewebpanel.features.OpenCodeDirectPromptService
import de.moritzf.opencodewebpanel.features.OpenCodePromptTargetSnapshot
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.swing.JButton
import javax.swing.JPanel
import org.junit.Assert.*
import org.junit.ClassRule
import org.junit.Test

class OpenCodePanelControllerTest {
    @Test
    fun chatStaysWithPredecessorUntilSuccessorIsReady() {
        val first = TestPanel()
        val next = TestPanel()
        val candidates = ArrayDeque(listOf(first, next))
        lateinit var controller: OpenCodePanelController
        val project = ProjectManager.getInstance().defaultProject
        val chat = OpenCodeChatInputService.getInstance(project)
        onEdt {
            controller = OpenCodePanelController(project) { candidates.removeFirst() }
            controller.ensurePanel()
            controller.replacePanel()
            OpenCodeProjectRuntime.getInstance(project).restart()
            assertEquals(1, first.restarts)
            assertEquals(0, next.restarts)
            assertTrue(chat.send(listOf("draft")))
            assertEquals(1, first.deliveries.size)
            assertTrue(next.deliveries.isEmpty())
            assertEquals(0, first.disposals)
            assertSame(first.component, controller.component.getComponent(0))
        }
        next.ready.complete(Unit)
        onEdt {
            assertTrue(controller.isCurrent(next))
            OpenCodeProjectRuntime.getInstance(project).restart()
            assertEquals(1, first.restarts)
            assertEquals(1, next.restarts)
            assertEquals(1, first.disposals)
            assertEquals(1, next.loads)
            assertFalse(chat.acknowledge(first.deliveries.single().attemptID, true))
            assertTrue(chat.dispatchPending())
            assertEquals(first.deliveries.single().batch, next.deliveries.single().batch)
            assertTrue(chat.acknowledge(next.deliveries.single().attemptID, true))
            Disposer.dispose(controller)
            assertEquals(1, next.disposals)
            assertFalse(chat.activatePanel())
        }
    }

    @Test
    fun explanationFollowsCurrentPanelAndIsNotQueuedOnDisposal() {
        val first = TestPanel()
        val next = TestPanel()
        val candidates = ArrayDeque(listOf(first, next))
        val project = ProjectManager.getInstance().defaultProject
        val prompts = OpenCodeDirectPromptService.getInstance(project)
        fun request(prompt: String) =
            OpenCodeDirectPromptRequest(
                prompt,
                OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
                prompts.captureTarget()!!,
            )
        lateinit var stale: OpenCodePromptTargetSnapshot
        lateinit var controller: OpenCodePanelController
        onEdt {
            controller = OpenCodePanelController(project) { candidates.removeFirst() }
            controller.ensurePanel()
            controller.replacePanel()
            stale = prompts.captureTarget()!!
            assertTrue(prompts.send(request("first prompt")))
            assertEquals(listOf("first prompt"), first.explanations)
            assertTrue(next.explanations.isEmpty())
        }
        next.ready.complete(Unit)
        onEdt {
            assertFalse(
                prompts.send(
                    OpenCodeDirectPromptRequest(
                        "stale prompt",
                        OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
                        stale,
                    ),
                ),
            )
            assertTrue(next.explanations.isEmpty())
            assertTrue(prompts.send(request("next prompt")))
            assertEquals(listOf("next prompt"), next.explanations)
            Disposer.dispose(controller)
            assertFalse(
                prompts.send(
                    OpenCodeDirectPromptRequest(
                        "not queued",
                        OpenCodeDirectPromptKind.EXPLAIN_SELECTION,
                        stale,
                    ),
                ),
            )
            assertEquals(listOf("next prompt"), next.explanations)
        }
    }

    @Test
    fun customCommandStaysWithCurrentPanelAndIsNotQueued() {
        val first = TestPanel()
        val next = TestPanel()
        val candidates = ArrayDeque(listOf(first, next))
        val project = ProjectManager.getInstance().defaultProject
        val service = OpenCodeDirectPromptService.getInstance(project)
        lateinit var stale: OpenCodePromptTargetSnapshot
        lateinit var controller: OpenCodePanelController
        val approval = OpenCodeCustomCommandApproval("a".repeat(64), "review", "b".repeat(64))
        val command =
            ApprovedCustomCommand(
                approval,
                "tools",
                OpenCodeCommandOrigin(java.nio.file.Path.of("review.md"), false),
            )
        onEdt {
            controller = OpenCodePanelController(project) { candidates.removeFirst() }
            controller.ensurePanel()
            controller.replacePanel()
            stale = service.captureTarget()!!
            assertTrue(
                service.sendCustomCommand(
                    OpenCodeCustomCommandRequest(command, "HEAD", stale),
                ),
            )
            assertEquals(listOf("review"), first.commands)
        }
        next.ready.complete(Unit)
        onEdt {
            assertFalse(
                service.sendCustomCommand(
                    OpenCodeCustomCommandRequest(command, "HEAD", stale),
                ),
            )
            val current = service.captureTarget()!!
            assertTrue(
                service.sendCustomCommand(
                    OpenCodeCustomCommandRequest(command, "HEAD", current),
                ),
            )
            assertEquals(listOf("review"), next.commands)
            Disposer.dispose(controller)
            assertFalse(
                service.sendCustomCommand(
                    OpenCodeCustomCommandRequest(command, "HEAD", stale),
                ),
            )
        }
    }

    @Test
    fun sessionOrRevisionChangeAfterCaptureRejectsCompletion() {
        val panel = TestPanel()
        val project = ProjectManager.getInstance().defaultProject
        val prompts = OpenCodeDirectPromptService.getInstance(project)
        lateinit var controller: OpenCodePanelController
        lateinit var captured: OpenCodePromptTargetSnapshot
        onEdt {
            controller = OpenCodePanelController(project) { panel }
            controller.ensurePanel()
            captured = prompts.captureTarget()!!
            panel.sessionID = "ses_other"
            assertFalse(
                prompts.send(
                    OpenCodeDirectPromptRequest(
                        "stale session",
                        OpenCodeDirectPromptKind.EXPLAIN_STACK_TRACE,
                        captured,
                    ),
                ),
            )
            assertTrue(panel.explanations.isEmpty())

            panel.sessionID = "ses_test"
            panel.browserRevision++
            assertFalse(
                prompts.send(
                    OpenCodeDirectPromptRequest(
                        "stale revision",
                        OpenCodeDirectPromptKind.EXPLAIN_STACK_TRACE,
                        captured,
                    ),
                ),
            )
            assertTrue(panel.explanations.isEmpty())
            Disposer.dispose(controller)
        }
    }

    @Test
    fun failedReplacementRetainsPanelAndAllowsRetry() {
        val first = TestPanel()
        val failed = TestPanel()
        val retry = TestPanel()
        val candidates = ArrayDeque(listOf(first, failed, retry))
        lateinit var controller: OpenCodePanelController
        onEdt {
            controller =
                OpenCodePanelController(ProjectManager.getInstance().defaultProject) {
                    candidates.removeFirst()
                }
            controller.ensurePanel()
            controller.replacePanel()
        }
        failed.ready.completeExceptionally(IllegalStateException("renderer creation failed"))
        onEdt {
            assertTrue(controller.isCurrent(first))
            assertEquals(0, first.disposals)
            assertEquals(1, failed.disposals)
            controller.replacePanel()
        }
        retry.ready.complete(Unit)
        onEdt {
            assertTrue(controller.isCurrent(retry))
            assertSame(retry.component, controller.component.getComponent(0))
            Disposer.dispose(controller)
        }
    }

    @Test
    fun repeatedRendererExitsStopAtRetryAndIgnoreStaleCallbacks() {
        val first = TestPanel()
        val second = TestPanel()
        val retry = TestPanel()
        val recovered = TestPanel()
        val candidates = ArrayDeque(listOf(first, second, retry, recovered))
        lateinit var controller: OpenCodePanelController
        onEdt {
            controller =
                OpenCodePanelController(ProjectManager.getInstance().defaultProject) {
                    candidates.removeFirst()
                }
            controller.ensurePanel()
            controller.rendererTerminated(first)
            controller.rendererTerminated(first)
            assertTrue(controller.isCurrent(first))
            assertEquals(2, candidates.size)
        }
        second.ready.complete(Unit)
        onEdt {
            controller.rendererTerminated(first)
            assertTrue(controller.isCurrent(second))
            controller.rendererTerminated(second)
            assertEquals(1, second.disposals)
            assertEquals(2, candidates.size)
            assertNull(OpenCodeDirectPromptService.getInstance(controller.project).captureTarget())
            (controller.preferredFocus() as JButton).doClick(0)
        }
        retry.ready.complete(Unit)
        onEdt {
            assertTrue(controller.isCurrent(retry))
            controller.rendererTerminated(retry)
            assertTrue(candidates.isEmpty())
        }
        recovered.ready.complete(Unit)
        onEdt {
            assertTrue(controller.isCurrent(recovered))
            Disposer.dispose(controller)
            controller.rendererTerminated(recovered)
            assertEquals(1, recovered.disposals)
        }
    }

    @Test
    fun browserRecoveryLimitSurvivesReplacementAndExpiresAtTenSeconds() {
        val first = TestPanel()
        val second = TestPanel()
        val candidates = ArrayDeque(listOf(first, second))
        lateinit var controller: OpenCodePanelController
        onEdt {
            controller =
                OpenCodePanelController(ProjectManager.getInstance().defaultProject) {
                    candidates.removeFirst()
                }
            controller.ensurePanel()
            assertTrue(controller.beginBrowserRecovery(first, 0))
            controller.replacePanel()
            assertFalse(controller.beginBrowserRecovery(first, TimeUnit.SECONDS.toNanos(11)))
        }
        second.ready.complete(Unit)
        onEdt {
            val expires = TimeUnit.SECONDS.toNanos(10)
            assertFalse(controller.beginBrowserRecovery(second, expires - 1))
            assertFalse(controller.beginBrowserRecovery(first, expires))
            assertTrue(controller.beginBrowserRecovery(second, expires))
            Disposer.dispose(controller)
        }
    }

    @Test
    fun failedSuccessorKeepsLivePanelButOffersRetryWhenBothRenderersDied() {
        val first = TestPanel()
        val failed = TestPanel()
        val next = TestPanel()
        val candidates = ArrayDeque(listOf(first, failed, next))
        lateinit var controller: OpenCodePanelController
        onEdt {
            controller =
                OpenCodePanelController(ProjectManager.getInstance().defaultProject) {
                    candidates.removeFirst()
                }
            controller.ensurePanel()
            controller.replacePanel()
            controller.rendererTerminated(failed)
            assertTrue(controller.isCurrent(first))
            assertEquals(0, first.disposals)
            assertEquals(1, failed.disposals)
            controller.replacePanel()
            controller.rendererTerminated(first)
        }
        failed.ready.complete(Unit)
        next.ready.completeExceptionally(IllegalStateException("renderer creation failed"))
        onEdt {
            assertEquals(1, failed.disposals)
            assertEquals(1, next.disposals)
            assertEquals(1, first.disposals)
            assertEquals("Retry", (controller.preferredFocus() as JButton).text)
            Disposer.dispose(controller)
        }
    }

    @Test
    fun disposalReleasesPendingBrowserOnceDespiteLateAcknowledgement() {
        val first = TestPanel()
        val next = TestPanel()
        val candidates = ArrayDeque(listOf(first, next))
        onEdt {
            val controller =
                OpenCodePanelController(ProjectManager.getInstance().defaultProject) {
                    candidates.removeFirst()
                }
            controller.ensurePanel()
            controller.replacePanel()
            Disposer.dispose(controller)
        }
        next.ready.complete(Unit)
        onEdt {
            assertEquals(1, first.disposals)
            assertEquals(1, next.disposals)
            assertEquals(0, next.loads)
        }
    }

    @Test
    fun failureCardCanRecoverWithoutReplacingItsHostContainer() {
        val first = TestPanel()
        val failed = TestPanel()
        val next = TestPanel()
        val stale = TestPanel()
        val candidates = ArrayDeque(listOf(first, failed, next, stale))
        lateinit var controller: OpenCodePanelController
        lateinit var retry: JButton
        onEdt {
            controller =
                OpenCodePanelController(ProjectManager.getInstance().defaultProject) {
                    candidates.removeFirst()
                }
            controller.ensurePanel()
            controller.showFailure()
            assertEquals(1, first.disposals)
            assertFalse(controller.component.getComponent(0) === first.component)
            retry = controller.preferredFocus() as JButton
            assertEquals("Retry", retry.text)
            retry.doClick(0)
            assertFalse(retry.isEnabled)
        }
        failed.ready.completeExceptionally(IllegalStateException("renderer creation failed"))
        onEdt {
            assertSame(retry, controller.preferredFocus())
            assertTrue(retry.isEnabled)
            retry.doClick(0)
            assertFalse(retry.isEnabled)
        }
        next.ready.complete(Unit)
        onEdt {
            retry.doClick(0)
            assertEquals(listOf(stale), candidates.toList())
            assertSame(next.component, controller.component.getComponent(0))
            assertSame(next.preferredFocus, controller.preferredFocus())
            Disposer.dispose(controller)
        }
    }

    private class TestPanel : OpenCodePanel {
        override val component = JPanel()
        override val preferredFocus = component
        val ready = CompletableFuture<Unit>()
        val deliveries = mutableListOf<OpenCodeChatInputService.Delivery>()
        val explanations = mutableListOf<String>()
        val commands = mutableListOf<String>()
        var loads = 0
        var restarts = 0
        var disposals = 0
        var sessionID = "ses_test"
        var browserRevision = 0L
        private val connection =
            OpenCodeServerConnection(
                "http://127.0.0.1:4096",
                "pw",
                "2.6.7",
                OpenCodeWireProtocol.V2_CLI,
                1L,
                0L,
                locationDirectory = "/workspace",
            )

        override fun prepareBrowserForReplacement() = ready

        override fun checkAndLoadContent() {
            loads++
        }

        override fun dispatchChatBatch(delivery: OpenCodeChatInputService.Delivery): Boolean {
            deliveries += delivery
            return true
        }

        override fun captureDirectPromptTarget(panelGeneration: Long) =
            OpenCodePromptTargetSnapshot(
                panelGeneration,
                "test",
                connection,
                sessionID,
                browserRevision,
            )

        override fun sendDirectPrompt(request: OpenCodeDirectPromptRequest): Boolean {
            if (!request.target.matches("test", connection, sessionID, browserRevision)) {
                return false
            }
            explanations += request.prompt
            return true
        }

        override fun sendCustomCommand(request: OpenCodeCustomCommandRequest): Boolean {
            if (!request.target.matches("test", connection, sessionID, browserRevision)) {
                return false
            }
            commands += request.commandName
            return true
        }

        override fun onHostChanged() = Unit

        override fun restartServer(expected: OpenCodeServerBackend?) {
            restarts++
        }

        override fun dispose() {
            disposals++
        }
    }

    private fun onEdt(action: () -> Unit) =
        ApplicationManager.getApplication().invokeAndWait(action)

    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }
}
