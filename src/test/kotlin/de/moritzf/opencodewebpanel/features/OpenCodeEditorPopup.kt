package de.moritzf.opencodewebpanel.features

import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.impl.PresentationFactory
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.actionSystem.impl.Utils
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import java.awt.event.MouseEvent
import org.junit.Assert.assertSame

/** The file editor installs the full editor menu. Bare test editors use BasicEditorPopupMenu. */
internal fun Project.openCodeTestEditor(file: VirtualFile, parent: Disposable): Editor {
    val tab = TextEditorProvider.getInstance().createEditor(this, file) as TextEditor
    Disposer.register(parent, tab)
    return tab.editor
}

/** Exercise installed editor/console popup handlers and IntelliJ's normal action update threads. */
internal fun Editor.openCodePopupActions(): Map<String, () -> Unit> {
    val mouse =
        MouseEvent(
            contentComponent,
            MouseEvent.MOUSE_PRESSED,
            System.currentTimeMillis(),
            MouseEvent.BUTTON3_DOWN_MASK,
            0,
            0,
            1,
            true,
            MouseEvent.BUTTON3,
        )
    val event = EditorMouseEvent(this, mouse, EditorMouseEventArea.EDITING_AREA)
    val group = checkNotNull((this as EditorEx).getPopupActionGroup(event))
    // Supply only the IDE frame's project. The headless DataManager would otherwise use
    // the test file manager's selection instead of the clicked component.
    val context =
        SimpleDataContext.getSimpleContext(
            CommonDataKeys.PROJECT,
            checkNotNull(project),
            Utils.createAsyncDataContext(contentComponent),
        )
    assertSame(this, CommonDataKeys.EDITOR.getData(context))
    return openCodePopupActions(group, context, ActionPlaces.EDITOR_POPUP)
}

/** Registered actions have stable IDs. Dynamic command shortcuts use their displayed names. */
internal fun openCodePopupActions(
    group: ActionGroup,
    context: DataContext,
    place: String,
): Map<String, () -> Unit> = buildMap {
    val manager = ActionManager.getInstance()
    val factory = PresentationFactory()
    val kind = ActionUiKind.POPUP
    fun expand(menu: ActionGroup) = Utils.expandActionGroup(menu, factory, context, place, kind)
    fun addAction(action: AnAction, name: String) {
        check(name !in this) { "Duplicate popup action: $name" }
        val presentation = factory.getPresentation(action)
        check(presentation.isEnabledAndVisible) { "Disabled popup action: $name" }
        put(name) {
            action.actionPerformed(
                AnActionEvent.createEvent(action, context, presentation, place, kind, null),
            )
        }
    }
    for (action in expand(group)) {
        val id = manager.getId(action) ?: continue
        if (!id.startsWith("OpenCodeWebPanel.")) continue
        if (action is ActionGroup) {
            check(factory.getPresentation(action).isEnabledAndVisible) { "Disabled popup: $id" }
            val children = expand(action)
            check(children.isNotEmpty()) { "Empty popup: $id" }
            for (child in children) addAction(child, factory.getPresentation(child).text)
        } else {
            addAction(action, id.substringAfter('.'))
        }
    }
}
