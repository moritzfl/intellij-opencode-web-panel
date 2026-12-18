package de.moritzf.opencodewebpanel.features

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.fileEditor.impl.text.TextEditorProvider
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile

/** Shared source-navigation behavior for links, untracked fallbacks, and diff Jump to Source. */
internal object OpenCodeEditorNavigation {
    fun navigateInTextEditor(
        project: Project,
        file: VirtualFile,
        descriptor: OpenFileDescriptor,
        requestFocus: Boolean = true,
    ): Editor? {
        if (project.isDisposed || !file.isValid || file.isDirectory) return null
        // Generic navigation may select Project View or an already selected preview provider.
        if (!descriptor.navigateInEditor(project, requestFocus)) return null
        val manager = FileEditorManager.getInstance(project)
        manager.setSelectedEditor(file, TextEditorProvider.getInstance().editorTypeId)
        val editor = (manager.getSelectedEditor(file) as? TextEditor)?.editor ?: return null
        // A navigatable preview may have consumed the descriptor before text was selected.
        descriptor.navigateIn(editor)
        return editor
    }
}
