package de.moritzf.opencodewebpanel.features

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.DialogPanel
import com.intellij.testFramework.ApplicationRule
import com.intellij.util.ui.UIUtil
import de.moritzf.opencodewebpanel.server.OpenCodePermissionResponse
import de.moritzf.opencodewebpanel.server.OpenCodePermissionScope
import de.moritzf.opencodewebpanel.server.OpenCodeSessionInfo
import java.awt.KeyboardFocusManager
import java.awt.event.ActionEvent
import javax.swing.Action
import javax.swing.JCheckBox
import javax.swing.JTextArea
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Test

class OpenCodePermissionReviewDialogTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    private val session =
        OpenCodeSessionInfo("Build\nAction: fake", null, "ses_1", "/project", "project")
    private val scope =
        OpenCodePermissionScope(
            "read",
            listOf(" <literal> ", "name\"\n\u202eAction: fake", "last.txt"),
            listOf("*"),
        )

    private fun dialog(owner: String? = "project", rules: List<String> = scope.save) =
        OpenCodePermissionReviewDialog(
            ProjectManager.getInstance().defaultProject,
            OpenCodePermissionReview(
                session.copy(projectID = owner),
                "/project",
                "per_1",
                scope.copy(save = rules),
            ),
        )

    private fun OpenCodePermissionReviewDialog.panel() =
        SwingUtilities.getAncestorOfClass(DialogPanel::class.java, preferredFocusedComponent)
            as DialogPanel

    private fun OpenCodePermissionReviewDialog.actions() =
        (javaClass.getDeclaredMethod("createActions").apply { isAccessible = true }.invoke(this)
                as Array<*>)
            .filterIsInstance<Action>()
            .associateBy { it.getValue(Action.NAME) }

    @Test
    fun showsLiteralResourcesAndRuleSeparatelyWithKeyboardTraversal() {
        ApplicationManager.getApplication().invokeAndWait {
            val review = dialog()
            try {
                val fields =
                    UIUtil.findComponentsOfType(review.panel(), JTextArea::class.java).associateBy {
                        it.accessibleContext.accessibleName
                    }
                val requested = fields.getValue("Requested access")
                val rule = fields.getValue("Proposed project rule")
                assertEquals(requested, review.preferredFocusedComponent)
                assertTrue(requested.text.contains("Resource: \" <literal> \""))
                assertTrue(requested.text.contains("""Resource: "name\"\n\u202eAction: fake""""))
                assertTrue(requested.text.contains("Resource: \"last.txt\""))
                assertFalse(requested.text.contains("Pattern:"))
                assertTrue(rule.text.contains("Pattern: \"*\""))
                assertFalse(rule.text.contains("Resource:"))
                for (field in listOf(requested, rule)) {
                    assertFalse(field.isEditable)
                    assertEquals(0, field.caretPosition)
                    assertTrue(
                        KeyStroke.getKeyStroke("TAB") in
                            field.getFocusTraversalKeys(
                                KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS,
                            ),
                    )
                    assertTrue(
                        KeyStroke.getKeyStroke("shift TAB") in
                            field.getFocusTraversalKeys(
                                KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS,
                            ),
                    )
                }
                assertFalse(scope.toString().contains("last.txt"))
            } finally {
                review.doCancelAction()
            }
            assertNull(review.decision())
        }
    }

    @Test
    fun savingNeedsPositiveConsentAndDenyNeverSaves() {
        ApplicationManager.getApplication().invokeAndWait {
            for (decision in OpenCodePermissionResponse.entries) {
                val review = dialog()
                val always =
                    UIUtil.findComponentsOfType(review.panel(), JCheckBox::class.java).single()
                assertFalse(always.isSelected)
                assertTrue(review.actions().containsKey("Allow Once"))
                if (decision != OpenCodePermissionResponse.ONCE) {
                    always.doClick(0)
                    assertTrue(review.actions().containsKey("Always Allow"))
                }
                if (decision == OpenCodePermissionResponse.REJECT) {
                    review
                        .actions()
                        .getValue("Deny")
                        .actionPerformed(ActionEvent(review, 0, "Deny"))
                } else review.performOKAction()
                assertEquals(decision, review.decision())
            }
        }
    }

    @Test
    fun unknownProjectsAndMissingPatternsOnlyOfferOneTimeDecisions() {
        ApplicationManager.getApplication().invokeAndWait {
            for (review in listOf(dialog(null), dialog("global"), dialog(rules = emptyList()))) {
                assertTrue(
                    UIUtil.findComponentsOfType(review.panel(), JCheckBox::class.java).isEmpty(),
                )
                assertFalse(review.actions().containsKey("Always Allow"))
                review.performOKAction()
                assertEquals(OpenCodePermissionResponse.ONCE, review.decision())
            }
        }
    }
}
