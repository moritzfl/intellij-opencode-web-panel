package de.moritzf.opencodewebpanel.jcef

import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.Notification
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationType
import com.intellij.notification.Notifications
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogPanel
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.wm.ToolWindow
import com.intellij.ui.UiInterceptors
import com.intellij.util.ui.UIUtil
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsListener
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.features.OpenCodePermissionReviewDialog
import de.moritzf.opencodewebpanel.features.OpenCodeSystemNotifications
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEventListener
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanelController
import java.lang.reflect.Proxy
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.swing.JCheckBox
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue

/** Capture real IDE notifications. Keep requests separate from turn status and dismissals. */
internal class OpenCodeNotificationFixture(
    private val project: Project,
    parent: Disposable,
) {
    private val notices = ConcurrentLinkedQueue<Notification>()
    private val turns = ConcurrentLinkedQueue<Notification>()
    private val app = ApplicationManager.getApplication()

    init {
        project.messageBus
            .connect(parent)
            .subscribe(
                Notifications.TOPIC,
                object : Notifications {
                    override fun notify(notification: Notification) {
                        if (notification.groupId != OpenCodeServerProtocol.NOTIFICATION_GROUP_ID)
                            return
                        when (notification.title) {
                            "Permission required" -> notices += notification
                            "Response ready",
                            "Session error" -> turns += notification
                        }
                    }
                },
            )
    }

    private fun next(): Notification {
        OpenCodeJcefTestHelper.awaitCondition(
            "permission notification for the other conversation",
            15,
        ) {
            notices.isNotEmpty()
        }
        return notices.remove()
    }

    fun assertNoOtherRequests() {
        assertTrue("Unexpected permission notification", notices.isEmpty())
    }

    private fun event(action: NotificationAction) =
        AnActionEvent.createEvent(
            action,
            SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, project),
            null,
            ActionPlaces.UNKNOWN,
            ActionUiKind.NONE,
            null,
        )

    fun nextTurn(title: String, type: NotificationType): Notification {
        OpenCodeJcefTestHelper.awaitCondition("the $title notification", 15) { turns.isNotEmpty() }
        val notice = turns.remove()
        assertEquals(title, notice.title)
        assertEquals(type, notice.type)
        assertEquals(listOf("Show in OpenCode"), notice.actions.map { it.templateText })
        assertFalse(notice.content.contains("private fixture response"))
        return notice
    }

    fun showInOpenCode(notice: Notification) {
        // The smoke harness hosts the panel directly in a JFrame. Only the tool-window
        // activation callback needs a stand-in; the action and browser navigation are real.
        val window =
            Proxy.newProxyInstance(
                ToolWindow::class.java.classLoader,
                arrayOf(ToolWindow::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "activate" -> (args!!.first() as Runnable).run()
                    "isDisposed" -> false
                    else -> null
                }
            } as ToolWindow
        app.invokeAndWait {
            OpenCodePanelController.getInstance(project).attachToolWindow(window)
            val action = notice.actions.single() as NotificationAction
            action.actionPerformed(event(action), notice)
        }
        OpenCodeJcefTestHelper.awaitCondition("notification dismissed after navigation", 15) {
            notice.isExpired
        }
        assertTrue("Unexpected turn notification: ${turns.map { it.title }}", turns.isEmpty())
    }

    fun verifyActionSettings() {
        fun switch(enabled: Boolean) = app.invokeAndWait {
            OpenCodeSettingsState.getInstance().enablePermissionNotificationActions = enabled
            app.messageBus
                .syncPublisher(OpenCodeSettingsListener.TOPIC)
                .systemNotificationsChanged(true)
        }
        val initial = next()
        assertEquals(2, initial.actions.size)
        switch(false)
        val disabled = next()
        assertTrue(initial.isExpired)
        assertEquals(listOf("Show in OpenCode"), disabled.actions.map { it.templateText })
        switch(true)
        assertTrue(disabled.isExpired)
    }

    private val eventExecutor: Executor
        get() =
            OpenCodeSystemNotifications::class
                .java
                .getDeclaredField("eventExecutor")
                .apply { isAccessible = true }
                .get(null) as Executor

    /** A single request for a shared Location must always have at most one active review. */
    fun verifySharedReview(sibling: OpenCodeNotificationFixture): Notification {
        val notice = next()
        fun flushNotifications() {
            val drained = CountDownLatch(1)
            eventExecutor.execute { app.invokeLater { drained.countDown() } }
            OpenCodeJcefTestHelper.await(drained, "pending review reconciliation")
        }
        flushNotifications()
        sibling.assertNoOtherRequests()
        assertFalse(notice.isExpired)
        val replacement =
            try {
                app.invokeAndWait { TrustedProjects.setProjectTrusted(project, false) }
                assertTrue(notice.isExpired)
                sibling.next()
            } finally {
                app.invokeAndWait { TrustedProjects.setProjectTrusted(project, true) }
            }
        assertEquals(notice.content, replacement.content)
        assertEquals(2, replacement.actions.size)
        flushNotifications()
        assertFalse(replacement.isExpired)
        assertNoOtherRequests()
        sibling.assertNoOtherRequests()
        return replacement
    }

    /** The next review must be a fresh notification for the still-pending request. */
    fun verifyTrustChanges(backendId: String, directory: String, other: Project? = null) {
        val notice = next()
        fun revoke(target: Project) = app.invokeAndWait {
            try {
                TrustedProjects.setProjectTrusted(target, false)
                assertFalse(TrustedProjects.isProjectTrusted(target))
                assertEquals(target === project, notice.isExpired)
            } finally {
                TrustedProjects.setProjectTrusted(target, true)
            }
        }
        other?.let(::revoke)
        // Hold the serial worker as if it were loading another session. The old event must
        // still be invalid when trust is restored before the queue gets to it.
        val release = CountDownLatch(1)
        eventExecutor.execute { release.await(15, TimeUnit.SECONDS) }
        try {
            val queued =
                OpenCodeGlobalEvent(
                    directory,
                    "session.error",
                    "evt_before_safe_mode",
                    JsonObject().apply { addProperty("errorType", "provider.quota") },
                    backendId,
                )
            app.messageBus.syncPublisher(OpenCodeGlobalEventListener.TOPIC).eventReceived(queued)
            revoke(project)
        } finally {
            release.countDown()
        }
        assertTrue(notice.isExpired)
    }

    fun allowOnce(sessionID: String, resource: String, pattern: String?, pending: () -> Boolean) {
        val notice = next()
        // Reconciliation shares the notification queue, so delivery of this fresh request is a
        // barrier.
        assertFalse(
            "Delivered a stale alert after Safe Mode",
            turns.any { it.content == "Provider quota reached" },
        )
        assertEquals(
            listOf("Review permission…", "Show in OpenCode"),
            notice.actions.map { it.templateText },
        )
        val action = notice.actions.first() as NotificationAction
        val event = event(action)
        fun review(allow: Boolean) {
            val intercepted = CompletableFuture<Unit>()
            app.invokeAndWait {
                UiInterceptors.register(
                    object :
                        UiInterceptors.UiInterceptor<OpenCodePermissionReviewDialog>(
                            OpenCodePermissionReviewDialog::class.java,
                        ) {
                        override fun doIntercept(dialog: OpenCodePermissionReviewDialog) {
                            try {
                                // The intercepted test peer has no native content pane.
                                val requested = dialog.preferredFocusedComponent as JTextArea
                                val center =
                                    SwingUtilities.getAncestorOfClass(
                                        DialogPanel::class.java,
                                        requested,
                                    ) as DialogPanel
                                val areas =
                                    UIUtil.findComponentsOfType(center, JTextArea::class.java)
                                        .associateBy { it.accessibleContext.accessibleName }
                                assertEquals(requested, areas.getValue("Requested access"))
                                assertFalse(requested.isEditable)
                                assertTrue(requested.text.contains("Session ID: $sessionID"))
                                assertTrue(
                                    requested.text.contains("Resource: ${JsonPrimitive(resource)}"),
                                )
                                val always =
                                    UIUtil.findComponentsOfType(center, JCheckBox::class.java)
                                        .filter { it.text.orEmpty().startsWith("Always allow") }
                                if (pattern == null) {
                                    assertNull(areas["Proposed project rule"])
                                    assertTrue(always.isEmpty())
                                } else {
                                    val saved = areas.getValue("Proposed project rule")
                                    assertFalse(saved.isEditable)
                                    assertTrue(saved.text.contains("Pattern: \"$pattern\""))
                                    assertFalse(always.single().isSelected)
                                    // Cancel must discard even a checked project rule.
                                    if (!allow) always.single().doClick()
                                }
                                if (allow) dialog.performOKAction() else dialog.doCancelAction()
                                intercepted.complete(Unit)
                            } catch (error: Throwable) {
                                dialog.close(DialogWrapper.CANCEL_EXIT_CODE)
                                intercepted.completeExceptionally(error)
                            }
                        }
                    },
                )
                action.actionPerformed(event, notice)
                action.actionPerformed(event, notice)
            }
            intercepted.get(15, TimeUnit.SECONDS)
            app.invokeAndWait {}
        }
        review(false)
        assertFalse(notice.isExpired)
        assertTrue("Cancel must leave the permission pending", pending())
        review(true)
        OpenCodeJcefTestHelper.awaitCondition(
            "reviewed permission answered once and dismissed",
            15,
        ) {
            notice.isExpired && !pending()
        }
        app.invokeAndWait { action.actionPerformed(event, notice) }
        assertNoOtherRequests()
    }
}
