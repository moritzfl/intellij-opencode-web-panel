package de.moritzf.opencodewebpanel.settings

import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.BrowseFolderDescriptor.Companion.asBrowseFolderDescriptor
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.io.NioFiles
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.nio.file.Path

/** Browsing is available in Auto mode, but cancelling must not switch it to Custom. */
internal fun TextFieldWithBrowseButton.addCustomPathChooser(
    descriptor: FileChooserDescriptor,
    project: Project? = null,
    selectCustom: () -> Unit,
) {
    addActionListener {
        FileChooser.chooseFile(
            descriptor,
            project,
            textField,
            initialFile(descriptor),
        ) { chosenFile ->
            // Set the path first so entering Custom does not prefill the detected path.
            textField.text = chosenFileText(descriptor, chosenFile)
            selectCustom()
        }
    }
}

private fun TextFieldWithBrowseButton.initialFile(
    descriptor: FileChooserDescriptor,
): VirtualFile? {
    val current = textField.text.trim()
    if (current.isBlank()) return null
    val browseDescriptor = descriptor.asBrowseFolderDescriptor()
    val expanded = browseDescriptor.convertTextToPath?.invoke(current) ?: current
    val initialPath = runCatching { NioFiles.toPath(expanded) }.getOrNull() ?: return null
    if (!initialPath.isAbsolute) return null
    var path: Path? = initialPath
    while (true) {
        val currentPath = path ?: break
        LocalFileSystem.getInstance().findFileByNioFile(currentPath)?.let {
            return it
        }
        path = currentPath.parent
    }
    return null
}

private fun chosenFileText(
    descriptor: FileChooserDescriptor,
    chosenFile: VirtualFile,
): String {
    val browseDescriptor = descriptor.asBrowseFolderDescriptor()
    return browseDescriptor.convertFileToText?.invoke(chosenFile)
        ?: browseDescriptor.convertPathToText?.invoke(chosenFile.path)
        ?: chosenFile.presentableUrl
}
