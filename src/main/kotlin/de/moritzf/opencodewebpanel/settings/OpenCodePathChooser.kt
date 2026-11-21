package de.moritzf.opencodewebpanel.settings

import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.TextBrowseFolderListener
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.vfs.VirtualFile

/** Browsing is available in Auto mode, but cancelling must not switch it to Custom. */
internal fun TextFieldWithBrowseButton.addCustomPathChooser(
    descriptor: FileChooserDescriptor,
    project: Project? = null,
    selectCustom: () -> Unit,
) {
    addBrowseFolderListener(
        object : TextBrowseFolderListener(descriptor, project) {
            override fun onFileChosen(chosenFile: VirtualFile) {
                // Set the path first so entering Custom does not prefill the detected path.
                super.onFileChosen(chosenFile)
                selectCustom()
            }
        },
    )
}
