package de.moritzf.opencodewebpanel.settings

import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.ValidationInfo
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.EditorTextField
import com.intellij.ui.dsl.builder.Align
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.JBUI
import de.moritzf.opencodewebpanel.server.SbxCli
import java.awt.event.ActionEvent
import java.nio.file.Path
import java.util.concurrent.CancellationException
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent

/**
 * Edits a kit's `spec.yaml` without leaving Settings: the Settings dialog is modal, so the file
 * cannot be edited in an editor tab before Apply installs the kit.
 */
internal class SbxKitSpecDialog(
    parent: JComponent,
    private val spec: SbxKitSpecFile,
) : DialogWrapper(parent, true) {
    private val editor =
        EditorTextField(
                EditorFactory.getInstance().createDocument(spec.text),
                spec.project,
                fileType(spec.path),
                false,
                false,
            )
            .apply {
                accessibleContext.accessibleName = "Sandbox kit descriptor"
                setFontInheritedFromLAF(false)
                addSettingsProvider { editor ->
                    editor.setVerticalScrollbarVisible(true)
                    editor.setHorizontalScrollbarVisible(false)
                    editor.settings.isLineNumbersShown = true
                    editor.settings.isUseSoftWraps = true
                }
                preferredSize = JBUI.size(760, 460)
            }
    private var saveProblem: ValidationInfo? = null

    init {
        title =
            if (spec.adding) "Add Extra-Network Kit"
            else "Edit Kit: ${spec.path.parent?.fileName ?: spec.path.fileName}"
        setOKButtonText(if (spec.adding) "Save and Add" else "Save")
        init()
        // Check an existing kit before Save. Keep a failed save visible until the next edit.
        editor.document.addDocumentListener(
            object : DocumentListener {
                override fun documentChanged(event: DocumentEvent) {
                    saveProblem = null
                    initValidation()
                }
            },
            disposable,
        )
        initValidation()
    }

    override fun createCenterPanel(): JComponent = panel {
        row {
            comment(StringUtil.escapeXmlEntities(spec.shownPath)).applyToComponent {
                toolTipText = SbxCli.posixPath(spec.path.toString())
            }
        }
        row { cell(editor).align(Align.FILL) }.resizableRow()
        row {
            comment(
                "Save writes the file immediately. A sandbox that already installed this kit " +
                    "keeps its copy until Reset Sandbox.",
            )
        }
    }

    override fun getPreferredFocusedComponent(): JComponent = editor

    override fun getDimensionServiceKey(): String = "OpenCodeWebPanel.SbxKitSpecDialog"

    override fun createLeftSideActions(): Array<Action> =
        spec.template?.let { text ->
            arrayOf(
                object : AbstractAction("Restore Template") {
                    override fun actionPerformed(event: ActionEvent) {
                        editor.text = StringUtil.convertLineSeparators(text)
                    }
                },
            )
        } ?: emptyArray()

    override fun doValidate(): ValidationInfo? =
        saveProblem
            ?: SbxKitSpecFile.schemaProblem(editor.document.immutableCharSequence)?.let {
                ValidationInfo(it, editor).asWarning().withOKEnabled()
            }

    override fun doOKAction() {
        try {
            spec.save(editor.text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            val problem =
                ValidationInfo(
                        "Could not save ${spec.path.fileName}: ${error.message ?: error.javaClass.simpleName}",
                        editor,
                    )
                    .withOKEnabled()
            saveProblem = problem
            setErrorInfoAll(listOf(problem))
            return
        }
        super.doOKAction()
    }

    private companion object {
        fun fileType(path: Path): FileType =
            FileTypeManager.getInstance()
                .getFileTypeByFileName(path.fileName.toString())
                .takeUnless { it.isBinary } ?: PlainTextFileType.INSTANCE
    }
}
