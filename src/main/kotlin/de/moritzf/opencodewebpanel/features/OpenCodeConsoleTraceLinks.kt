package de.moritzf.opencodewebpanel.features

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.EditorKind
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.colors.CodeInsightColors
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.event.EditorMouseListener
import com.intellij.openapi.editor.event.EditorMouseMotionListener
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.Key
import com.intellij.openapi.util.TextRange
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import de.moritzf.opencodewebpanel.server.OpenCodeSessionPrompt
import java.awt.Cursor
import java.awt.Graphics
import java.awt.Rectangle
import javax.swing.SwingUtilities

private val LINKS = Key.create<ConsoleTraceLinks>("OpenCodeWebPanel.ConsoleTraceLinks")

/** Keep native console filters, frame hyperlinks, folding, and copied output untouched. */
internal class OpenCodeConsoleEditorListener : EditorFactoryListener {
    override fun editorCreated(event: EditorFactoryEvent) {
        val editor = event.editor
        if (editor.editorKind != EditorKind.CONSOLE) return
        val project = editor.project ?: return
        if (project.isDisposed || project.isDefault || !TrustedProjects.isProjectTrusted(project))
            return
        val service = OpenCodeDirectPromptService.getInstance(project)
        val links = ConsoleTraceLinks(editor)
        Disposer.register(service, links)
        editor.putUserData(LINKS, links)
        editor.document.addDocumentListener(links, links)
        editor.addEditorMouseListener(links, links)
        editor.addEditorMouseMotionListener(links, links)
        service.observeAvailability(links, links::setAvailable)
    }

    override fun editorReleased(event: EditorFactoryEvent) {
        event.editor.getUserData(LINKS)?.let(Disposer::dispose)
    }
}

private class ConsoleTraceLinks(private val editor: Editor) :
    DocumentListener, EditorMouseListener, EditorMouseMotionListener, Disposable {
    private val document = editor.document
    private var nextOffset = 0
    private var headTrimmed = false
    private var scheduled = false
    private var hovered: Inlay<*>? = null
    private var available = false

    fun setAvailable(value: Boolean) {
        if (available == value || editor.isDisposed) return
        available = value
        nextOffset = 0
        if (!value) clearLinks() else if (document.textLength > 0) schedule()
    }

    override fun documentChanged(event: DocumentEvent) {
        if (!available) return
        // The console trims old output at the front when its cyclic buffer fills.
        nextOffset =
            if (event.offset == 0 && event.newLength == 0) {
                headTrimmed = true
                (nextOffset - event.oldLength).coerceAtLeast(0)
            } else {
                minOf(nextOffset, event.offset)
            }
        schedule()
    }

    private fun schedule() {
        if (scheduled) return
        scheduled = true
        ApplicationManager.getApplication().invokeLater {
            scheduled = false
            if (!available || editor.isDisposed || editor.getUserData(LINKS) !== this)
                return@invokeLater
            refresh()
        }
    }

    private fun refresh() {
        if (hovered?.isValid == false) hover(null)
        if (document.textLength == 0) {
            nextOffset = 0
            headTrimmed = false
            clearLinks()
            return
        }
        // A later flush can complete a frame or push an existing trace past the limit. Revisit
        // only that exception and advance by a full batch even for a long run of continuations.
        val changed = document.getLineNumber(nextOffset.coerceAtMost(document.textLength))
        val first = document.affectedTraceStart(changed)
        val last = minOf(changed + 255, document.lineCount - 1)
        // A cyclic buffer can cut through a header while leaving its end-of-line inlay alive.
        if (headTrimmed && first > 0) refreshLinks(0, 0)
        headTrimmed = false
        refreshLinks(first, last)
        nextOffset = document.getLineEndOffset(last)
        if (nextOffset < document.textLength) schedule()
    }

    private fun refreshLinks(first: Int, last: Int) {
        val model = editor.inlayModel
        val start = document.getLineStartOffset(first)
        val end = document.getLineEndOffset(last)
        val headers = mutableSetOf<Int>()
        for (line in first..last) {
            if (document.traceEnd(line) != null) headers += document.getLineEndOffset(line)
        }
        for (inlay in
            model.getAfterLineEndElementsInRange(start, end, OpenCodeTraceLink::class.java)) {
            if (!headers.remove(inlay.offset)) {
                if (inlay === hovered) hover(null)
                Disposer.dispose(inlay)
            }
        }
        for (offset in headers) model.addAfterLineEndElement(offset, true, OpenCodeTraceLink())
    }

    override fun mouseClicked(event: EditorMouseEvent) {
        val inlay = event.inlay ?: return
        val mouse = event.mouseEvent
        if (
            !inlay.isValid ||
                inlay.renderer !is OpenCodeTraceLink ||
                event.isConsumed ||
                mouse.isPopupTrigger ||
                mouse.clickCount != 1 ||
                !SwingUtilities.isLeftMouseButton(mouse) ||
                mouse.modifiersEx != 0
        )
            return
        val project = editor.project ?: return
        event.consume()
        val trace = document.openCodeTraceAt(inlay.offset)
        if (trace == null) {
            notifyOpenCodeDirectPrompt(
                project,
                OpenCodeDirectPromptKind.EXPLAIN_STACK_TRACE,
                "The trace changed or exceeds the size limit. Select the relevant frames and try again. Nothing was sent.",
            )
            return
        }
        explainOpenCodeStackTrace(project, trace)
    }

    override fun mouseMoved(event: EditorMouseEvent) {
        hover(event.inlay?.takeIf { it.renderer is OpenCodeTraceLink })
    }

    override fun mouseExited(event: EditorMouseEvent) = hover(null)

    private fun hover(link: Inlay<*>?) {
        if (link === hovered) return
        hovered
            ?.takeIf { it.isValid }
            ?.let {
                (it.renderer as OpenCodeTraceLink).hovered = false
                it.repaint()
            }
        hovered = link
        if (link != null) {
            (link.renderer as OpenCodeTraceLink).hovered = true
            link.repaint()
        }
        (editor as? EditorEx)?.setCustomCursor(
            this,
            link?.let { Cursor.getPredefinedCursor(Cursor.HAND_CURSOR) },
        )
    }

    override fun dispose() {
        editor.putUserData(LINKS, null)
        if (!editor.isDisposed && available) clearLinks()
    }

    private fun clearLinks() {
        hover(null)
        editor.inlayModel
            .getAfterLineEndElementsInRange(0, document.textLength, OpenCodeTraceLink::class.java)
            .forEach(Disposer::dispose)
    }
}

private fun Document.boundedLine(line: Int): String? {
    if (line !in 0 until lineCount) return null
    val start = getLineStartOffset(line)
    val end = getLineEndOffset(line)
    if (end - start > MAX_STACK_TRACE_LINE_CHARS) return null
    return getText(TextRange(start, end))
}

private fun Document.affectedTraceStart(changed: Int): Int {
    val earliest = getLineStartOffset(changed) - OPEN_CODE_EXPLAIN_STACK_TRACE_MAX_CHARS - 1
    var frames = 0
    for (line in changed - 1 downTo 0) {
        if (getLineStartOffset(line) < earliest) break
        val text = boundedLine(line) ?: break
        if (isOpenCodeStackFrame(text)) {
            if (++frames > MAX_STACK_TRACE_FRAMES) break
        } else if (!isOpenCodeTraceDetail(text.trim())) {
            return if (isExceptionHeader(text.trim())) line else changed
        }
    }
    return changed
}

private fun Document.startsTrace(line: Int): Boolean {
    if (line + 1 >= lineCount) return false
    // Avoid allocating a string and running a regular expression for ordinary console output.
    val start = getLineStartOffset(line + 1)
    val end = getLineEndOffset(line + 1)
    if (end - start > MAX_STACK_TRACE_LINE_CHARS) return false
    val chars = charsSequence
    var i = start
    while (i < end && chars[i].isWhitespace()) i++
    if (i + 2 >= end || chars[i] != 'a' || chars[i + 1] != 't' || !chars[i + 2].isWhitespace())
        return false
    if (boundedLine(line)?.trim()?.let(::isExceptionHeader) != true) return false
    return isOpenCodeStackFrame(getText(TextRange(start, end)))
}

/** Read one contiguous exception, never another thread's trace or an existing selection. */
internal fun Document.openCodeTraceAt(headerEnd: Int): String? {
    if (headerEnd !in 1 until textLength) return null
    val header = getLineNumber(headerEnd)
    if (headerEnd != getLineEndOffset(header)) return null
    val end = traceEnd(header) ?: return null
    return getText(TextRange(getLineStartOffset(header), end))
}

/** Use the same bounds for visibility and activation. */
private fun Document.traceEnd(header: Int): Int? {
    if (!startsTrace(header)) return null
    val start = getLineStartOffset(header)
    var end = getLineEndOffset(header + 1)
    var frames = 1
    for (line in header + 2 until lineCount) {
        val text = boundedLine(line)
        if (text == null) {
            // An unrelated large payload after a trace ends it. Never send a truncated frame
            // or cause, and never materialize an unbounded line on the event thread.
            val offset = getLineStartOffset(line)
            val prefix =
                charsSequence.subSequence(offset, offset + MAX_STACK_TRACE_LINE_CHARS).trimStart()
            if (prefix.isEmpty() || TRACE_PREFIX.containsMatchIn(prefix)) return null
            break
        }
        if (isOpenCodeStackFrame(text)) {
            if (++frames > MAX_STACK_TRACE_FRAMES) return null
        } else if (!isOpenCodeTraceDetail(text.trim())) {
            if (looksLikeOpenCodeFrame(text.trimStart())) return null
            break
        }
        end = getLineEndOffset(line)
        if (end - start > OPEN_CODE_EXPLAIN_STACK_TRACE_MAX_CHARS) return null
    }
    // Escaping tabs can double the text, and the fence can add two full lines. Keep ordinary
    // output allocation-free at block level; only build a prompt here if it could exceed the cap.
    if (
        end - start > OpenCodeSessionPrompt.MAX_PROMPT_CHARS / 4 &&
            '\t' in charsSequence.subSequence(start, end) &&
            buildOpenCodeExplainStackTraceContext(getText(TextRange(start, end))) !is
                OpenCodeExplanation.Ready
    )
        return null
    return end
}

private val TRACE_PREFIX = Regex("""^(?:at\s|Caused by:|Suppressed:|\.\.\.\s)""")

internal class OpenCodeTraceLink : EditorCustomElementRenderer {
    var hovered = false
    private val icon = IconLoader.getIcon("/icons/opencode.svg", OpenCodeTraceLink::class.java)

    private fun font(editor: Editor) =
        UIUtil.getLabelFont().deriveFont(editor.colorsScheme.editorFontSize2D)

    override fun calcWidthInPixels(inlay: Inlay<*>): Int =
        JBUI.scale(12) +
            icon.iconWidth +
            inlay.editor.contentComponent.getFontMetrics(font(inlay.editor)).stringWidth(LABEL)

    override fun paint(
        inlay: Inlay<*>,
        g: Graphics,
        targetRegion: Rectangle,
        textAttributes: TextAttributes,
    ) {
        val editor = inlay.editor
        val x = targetRegion.x + JBUI.scale(8)
        val y = targetRegion.y + (targetRegion.height - icon.iconHeight) / 2
        icon.paintIcon(editor.contentComponent, g, x, y)
        g.font = font(editor)
        g.color =
            editor.colorsScheme
                .getAttributes(CodeInsightColors.HYPERLINK_ATTRIBUTES)
                ?.foregroundColor ?: editor.colorsScheme.defaultForeground
        val textX = x + icon.iconWidth + JBUI.scale(4)
        val baseline = targetRegion.y + editor.ascent
        g.drawString(LABEL, textX, baseline)
        if (hovered)
            g.drawLine(textX, baseline + 1, textX + g.fontMetrics.stringWidth(LABEL), baseline + 1)
    }

    companion object {
        const val LABEL = "Explain with OpenCode"
    }
}
