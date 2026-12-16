package de.moritzf.opencodewebpanel.ui

import com.intellij.icons.AllIcons
import javax.swing.JButton
import javax.swing.Timer

/** Show feedback only after the clipboard write succeeds, including asynchronous path lookups. */
internal class OpenCodeCopyButton(
    private val label: String,
    private val description: String = label,
) : JButton(label, AllIcons.Actions.Copy) {
    private val timer = Timer(1_500) { resetFeedback() }.apply { isRepeats = false }

    init {
        toolTipText = description
        getAccessibleContext().accessibleName = description
    }

    fun copied() {
        text = label.replaceFirst("Copy", "Copied")
        icon = AllIcons.Actions.Checked
        getAccessibleContext().accessibleName = description.replaceFirst("Copy", "Copied")
        timer.restart()
    }

    fun resetFeedback() {
        timer.stop()
        text = label
        icon = AllIcons.Actions.Copy
        getAccessibleContext().accessibleName = description
    }
}
