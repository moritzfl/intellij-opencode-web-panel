package de.moritzf.opencodewebpanel.settings

import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.text.StringUtil
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.JBUI
import de.moritzf.opencodewebpanel.server.SbxCli
import java.awt.Component
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.util.EventObject
import java.util.concurrent.CancellationException
import javax.accessibility.AccessibleContext
import javax.swing.AbstractCellEditor
import javax.swing.Icon
import javax.swing.JComponent
import javax.swing.JTable
import javax.swing.table.TableCellEditor

/**
 * A path cell that can be typed or picked. [browse] gets the cell's text and answers the text to
 * store, or null when the chooser was cancelled; a picked path is committed at once.
 */
internal class SbxBrowsePathCellEditor(
    placeholder: String,
    private val browse: (current: String) -> String?,
) : AbstractCellEditor(), TableCellEditor {
    private var edit = 0L
    private val pathField =
        TextFieldWithBrowseButton().apply {
            (textField as? JBTextField)?.emptyText?.text = placeholder
            textField.accessibleContext.accessibleDescription = placeholder
            addActionListener {
                val before = edit
                val current = textField.text
                val chosen = browse(current) ?: return@addActionListener
                // Reset or changing the workspace can replace the editor during a modal chooser.
                if (before != edit || current != textField.text) return@addActionListener
                text = chosen
                stopCellEditing()
            }
        }

    /** The text field, so a new row can be typed into right away. */
    val focusTarget: JComponent
        get() = pathField.textField

    // One click selects the row; editing takes a double click, F2 or typing.
    override fun isCellEditable(event: EventObject?): Boolean =
        event !is MouseEvent || event.clickCount >= 2

    override fun getTableCellEditorComponent(
        table: JTable,
        value: Any?,
        isSelected: Boolean,
        row: Int,
        column: Int,
    ): Component {
        edit++
        pathField.textField.accessibleContext.accessibleName = table.getColumnName(column)
        pathField.text = value as? String ?: ""
        return pathField
    }

    override fun cancelCellEditing() {
        edit++
        super.cancelCellEditing()
    }

    override fun stopCellEditing(): Boolean {
        edit++
        return super.stopCellEditing()
    }

    // TextFieldWithBrowseButton.getText expands ~, which makes the shared spec machine-specific.
    override fun getCellEditorValue(): Any = SbxCli.posixPath(pathField.textField.text)
}

/** What a look at the disk said about a path cell. */
internal data class SbxPathState(val problem: String? = null, val file: Boolean = false)

/** Resolve and stat each mount once per check, including the read-only shorthand. */
internal fun hostPathState(raw: String, workspace: String): SbxPathState {
    val host =
        try {
            resolveHostPath(SbxCli.withoutReadOnlySuffix(raw), workspace)
        } catch (error: IllegalArgumentException) {
            return SbxPathState(error.message ?: "Cannot resolve this host path.")
        }
    return try {
        SbxPathState(
            file = Files.readAttributes(host, BasicFileAttributes::class.java).isRegularFile,
        )
    } catch (_: NoSuchFileException) {
        SbxPathState("Not on this computer: $host. A start skips this mount.")
    }
}

/**
 * Looks at a path cell's target without touching the disk on the EDT: renderers run on every paint,
 * and a check of a network or automounted path can stall. Each text is checked once off the EDT,
 * then the table repaints.
 */
internal class SbxPathChecks(private val check: (text: String, workspace: String) -> SbxPathState) {
    // EDT only. A present null marks a check in flight for this version of the form.
    private var results = mutableMapOf<Pair<String, String>, SbxPathState?>()

    /** Null until the check of this text has finished. */
    fun state(raw: String?, workspace: String?, repaint: JComponent): SbxPathState? {
        val text = raw.orEmpty()
        if (text.isBlank() || workspace == null) return null
        val key = workspace to text
        val snapshot = results
        if (key in snapshot) return snapshot[key]
        snapshot[key] = null
        val application = ApplicationManager.getApplication()
        application.executeOnPooledThread {
            val found =
                try {
                    check(text, workspace)
                } catch (cancelled: CancellationException) {
                    application.invokeLater({ snapshot.remove(key) }, ModalityState.any())
                    throw cancelled
                } catch (error: Exception) {
                    SbxPathState(error.message ?: "Cannot check this path.")
                }
            application.invokeLater(
                {
                    if (snapshot !== results) return@invokeLater
                    snapshot[key] = found
                    repaint.repaint()
                },
                ModalityState.any(),
            )
        }
        return null
    }

    /** After the disk changed under the form: a created kit, a saved descriptor. */
    fun clear() {
        results = mutableMapOf()
    }
}

/**
 * A path with what it is (icon) and, when a start would trip over it, why (inline and tooltip). A
 * path too long for its column loses its middle, which says less than either end.
 */
internal class SbxPathCellRenderer(
    private val state: (text: String, table: JTable) -> SbxPathState?,
    private val icon: (text: String, state: SbxPathState?) -> Icon?,
    private val placeholder: String? = null,
) : ColoredTableCellRenderer() {
    // SimpleColoredComponent derives its name from the painted fragments, including clipping.
    private var fullText = ""

    override fun getAccessibleContext(): AccessibleContext {
        if (accessibleContext == null) {
            accessibleContext =
                object : AccessibleSimpleColoredComponent() {
                    override fun getAccessibleName() = fullText
                }
        }
        return accessibleContext
    }

    override fun customizeCellRenderer(
        table: JTable,
        value: Any?,
        selected: Boolean,
        hasFocus: Boolean,
        row: Int,
        column: Int,
    ) {
        val text = (value as? String).orEmpty()
        // JTable reuses this renderer for every cell, including empty ones.
        if (text.isBlank()) {
            placeholder?.let { append(it, SimpleTextAttributes.GRAYED_ATTRIBUTES) }
            toolTipText = null
            fullText = placeholder.orEmpty()
            return
        }
        val found = state(text, table)
        val trouble = found?.problem
        val shown = if (trouble != null) AllIcons.General.Warning else icon(text, found)
        setIcon(shown)
        // The head of the problem fits the cell; the tooltip has all of it.
        val metrics = getFontMetrics(font)
        val columnWidth = table.columnModel.getColumn(column).width
        val aside =
            trouble
                ?.substringBefore(": ")
                ?.substringBefore(';')
                ?.let { "  " + fitEnd(it, columnWidth / 2, metrics::stringWidth) }
                .orEmpty()
        val room =
            columnWidth -
                (shown?.let { it.iconWidth + iconTextGap } ?: 0) -
                metrics.stringWidth(aside) -
                ipad.left -
                ipad.right -
                JBUI.scale(4)
        append(fitMiddle(text, room, metrics::stringWidth))
        if (aside.isNotEmpty()) append(aside, SimpleTextAttributes.GRAYED_ATTRIBUTES)
        fullText = if (trouble == null) text else "$text. $trouble"
        toolTipText =
            if (trouble != null)
                "<html>${StringUtil.escapeXmlEntities(text)}<br>${StringUtil.escapeXmlEntities(trouble)}</html>"
            else if (text.startsWith("<html", ignoreCase = true))
                "<html>${StringUtil.escapeXmlEntities(text)}</html>"
            else text
    }

    internal companion object {
        fun fitEnd(text: String, room: Int, width: (String) -> Int) =
            fit(text, room, width) { keep ->
                text.substring(0, text.offsetByCodePoints(0, keep)).trimEnd() + "…"
            }

        fun fitMiddle(text: String, room: Int, width: (String) -> Int) =
            fit(text, room, width) { keep ->
                val head = text.offsetByCodePoints(0, keep / 2)
                val tail = text.offsetByCodePoints(text.length, keep / 2 - keep)
                text.substring(0, head) + "…" + text.substring(tail)
            }

        /** Binary search by Unicode code point; repainting a long path must not be quadratic. */
        private inline fun fit(
            text: String,
            room: Int,
            width: (String) -> Int,
            shorten: (Int) -> String,
        ): String {
            if (room <= 0) return ""
            if (width(text) <= room) return text
            if (width("…") > room) return ""
            var low = 0
            var high = text.codePointCount(0, text.length)
            while (low + 1 < high) {
                val mid = low + (high - low) / 2
                if (width(shorten(mid)) <= room) low = mid else high = mid
            }
            return shorten(low)
        }
    }
}
