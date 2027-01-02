package de.moritzf.opencodewebpanel.features

import com.intellij.ide.dnd.FileCopyPasteUtil
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.util.SystemInfo
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.util.Alarm
import com.intellij.util.concurrency.AppExecutorUtil
import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserSnippets
import de.moritzf.opencodewebpanel.browser.OpenCodeJsQuery
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import java.awt.Component
import java.awt.Image
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO
import javax.swing.JComponent
import javax.swing.SwingUtilities
import javax.swing.TransferHandler
import org.cef.handler.CefDragHandler

internal fun createOpenCodeDropPreparationExecutor() =
    AppExecutorUtil.createBoundedApplicationPoolExecutor(
        "OpenCode File Drop Preparation",
        1,
    )

private fun readClipboardContents(wayland: Boolean): Transferable? {
    // Wayland AWT can be fresher than the IDE history. On macOS, incidental native
    // flavor reads can disturb JCEF IME, so prefer the IDE clipboard there.
    fun system() = runCatching {
        Toolkit.getDefaultToolkit().systemClipboard.getContents(null)
    }
        .getOrNull()
    fun ide() = runCatching { CopyPasteManager.getInstance().contents }.getOrNull()
    return if (wayland) system() ?: ide() else ide() ?: system()
}

internal class OpenCodeFileDropHandler(
    private val project: Project,
    private val browser: JBCefBrowser,
    private val serverManager: OpenCodeServerBackend,
    private val configuredWorkspace: () -> String?,
    private val browserDocumentRevision: () -> Long,
    private val isDisposed: () -> Boolean,
    private val parentDisposable: Disposable,
    private val currentPageUrl: () -> String? = { browser.cefBrowser.url },
    private val waylandClipboardReader: (() -> OpenCodeWaylandClipboard.Result)? =
        if (OpenCodeWaylandClipboard.isWaylandSession()) OpenCodeWaylandClipboard::read else null,
    private val clipboardContents: () -> Transferable? = {
        readClipboardContents(waylandClipboardReader != null)
    },
) {
    private val dropResultQuery = OpenCodeJsQuery.create(browser as JBCefBrowserBase)
    private val preparationExecutor = createOpenCodeDropPreparationExecutor()
    private val nextDropID = AtomicLong()
    private val pasteAlarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, parentDisposable)
    private val pendingPastes = mutableMapOf<String, PendingPaste>()
    private val macDropFocus =
        if (SystemInfo.isMac) OpenCodeMacDropWindowFocus(parentDisposable, ::dropEnabled) else null

    private fun dropEnabled() =
        !isDisposed() && OpenCodeSettingsState.getInstance().enableChatFileDrop

    internal companion object {
        private const val MAX_DROPPED_FILE_BYTES = 5L * 1024L * 1024L
        private const val MAX_DROPPED_FILES_TOTAL_BYTES = 10L * 1024L * 1024L
        internal const val MAX_DROPPED_PAYLOADS = 32

        /** Reference, file and image counts after applying one combined payload budget. */
        internal fun payloadCounts(references: Int, files: Int, images: Int): IntArray {
            val cappedReferences = references.coerceAtLeast(0).coerceAtMost(MAX_DROPPED_PAYLOADS)
            val cappedFiles =
                files.coerceAtLeast(0).coerceAtMost(MAX_DROPPED_PAYLOADS - cappedReferences)
            val cappedImages =
                images
                    .coerceAtLeast(0)
                    .coerceAtMost(MAX_DROPPED_PAYLOADS - cappedReferences - cappedFiles)
            return intArrayOf(cappedReferences, cappedFiles, cappedImages)
        }

        // Bound for clipboard images before decoding into an ARGB buffer (4 bytes per pixel):
        // covers even large retina screenshots while keeping the transient buffer ~100 MB.
        internal const val MAX_IMAGE_PIXELS = 25_000_000L

        internal fun shouldReadNonFileDropFlavors(droppedFiles: List<File>): Boolean =
            droppedFiles.isEmpty()

        /** A rejected project reference must never fall back to uploading the host file's bytes. */
        internal fun classifyDroppedFiles(
            files: List<File>,
            directory: String?,
            shadowed: List<Path>,
            workspaceRoot: Path? = null,
        ): List<OpenCodeChatFile>? {
            return files.map { file ->
                OpenCodeProjectFile.classify(file, directory, shadowed, workspaceRoot)
                    ?: return null
            }
        }

        internal fun afterDropShouldRestoreBrowserFocus(
            focusInsideBrowser: Boolean,
            focusOwnerMissing: Boolean,
        ): Boolean = focusOwnerMissing || focusInsideBrowser

        internal fun shouldUseDroppedImageFlavor(
            droppedFiles: List<File>,
            projectDirectory: String?,
        ): Boolean {
            if (droppedFiles.isEmpty()) return true
            if (
                droppedFiles.any {
                    OpenCodeServerProtocol.localFileDropText(it, projectDirectory) != null
                }
            )
                return false
            return droppedFiles.none { Files.isRegularFile(it.toPath()) }
        }

        internal fun dispatchContextMatches(
            initialDocumentRevision: Long,
            currentDocumentRevision: Long,
            initialServerGeneration: Long,
            currentServerGeneration: Long,
            initialServerUrl: String,
            currentServerUrl: String?,
            initialDirectory: String?,
            currentDirectory: String?,
            browserUrl: String?,
        ): Boolean {
            val sameDirectory =
                initialDirectory == currentDirectory ||
                    OpenCodeServerProtocol.isSameFilesystemPath(initialDirectory, currentDirectory)
            return initialDocumentRevision == currentDocumentRevision &&
                initialServerGeneration == currentServerGeneration &&
                initialServerUrl == currentServerUrl &&
                sameDirectory &&
                OpenCodeServerProtocol.isOpenCodeServerPage(initialServerUrl, browserUrl)
        }

        internal fun encodeImageToPng(image: Image): ByteArray? {
            // Reject absurd dimensions before allocating the ARGB buffer / PNG encoder input;
            // the compressed-size check downstream comes far too late for that.
            val width = image.getWidth(null)
            val height = image.getHeight(null)
            if (width <= 0 || height <= 0) return null
            if (width.toLong() * height.toLong() > MAX_IMAGE_PIXELS) return null
            val bufferedImage = (image as? BufferedImage) ?: toBufferedImage(image) ?: return null
            return runCatching {
                ByteArrayOutputStream().use { stream ->
                    if (ImageIO.write(bufferedImage, "png", stream)) stream.toByteArray() else null
                }
            }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
        }

        private fun toBufferedImage(image: Image): BufferedImage? {
            val width = image.getWidth(null)
            val height = image.getHeight(null)
            if (width <= 0 || height <= 0) return null
            // Off-screen buffer used only to encode the clipboard image to PNG bytes; it must match
            // the
            // source pixel dimensions exactly, so UIUtil.createImage()'s HiDPI scaling is
            // intentionally avoided.
            @Suppress("UndesirableClassUsage")
            val buffered = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
            val graphics = buffered.createGraphics()
            try {
                graphics.drawImage(image, 0, 0, null)
            } finally {
                graphics.dispose()
            }
            return buffered
        }
    }

    init {
        Disposer.register(parentDisposable) {
            preparationExecutor.shutdownNow()
            pendingPastes.clear()
        }
        dropResultQuery.addHandler { payload ->
            val fields = payload.split('\n')
            ApplicationManager.getApplication().invokeLater {
                if (isDisposed()) return@invokeLater
                val id = fields.firstOrNull().orEmpty()
                val result = fields.getOrNull(1)
                if (id.startsWith("paste-")) {
                    val pending = pendingPastes.remove(id) ?: return@invokeLater
                    pasteAlarm.cancelRequest(pending.timeout)
                    if (!pending.isCurrent()) return@invokeLater
                    when (result) {
                        "native" ->
                            if (pending.allowNativePaste) nativePaste()
                            else
                                showFileDropWarning(
                                    listOf("Paste the files into an open chat input."),
                                )
                        "stale" ->
                            showFileDropWarning(
                                listOf(
                                    "The paste destination changed before the clipboard was ready.",
                                ),
                            )
                        "rejected" ->
                            showFileDropWarning(
                                listOf("The clipboard could not be inserted into this field."),
                            )
                    }
                } else if (result != "1") {
                    showFileDropWarning(
                        listOf("Open a conversation and close any dialog before adding files."),
                    )
                }
            }
            null
        }
    }

    /**
     * False when the drop-acknowledgement channel could not be created (see [OpenCodeJsQuery]).
     * Drops still work, but the page cannot report a rejected batch back to the IDE.
     */
    fun isResultChannelAvailable(): Boolean = dropResultQuery.isAvailable

    fun install() {
        installDragHandler()
        val handler =
            object : TransferHandler() {
                override fun canImport(support: TransferSupport): Boolean {
                    if (!dropEnabled()) return false
                    if (
                        !OpenCodeServerProtocol.isOpenCodeServerPage(
                            serverManager.getBrowserUrl(),
                            currentPageUrl(),
                        )
                    )
                        return false
                    if (
                        !support.isDataFlavorSupported(DataFlavor.javaFileListFlavor) &&
                            !supportsText(support.transferable) &&
                            !supportsImageDrop(support)
                    ) {
                        return false
                    }
                    if (support.isDrop) support.dropAction = COPY
                    return true
                }

                override fun importData(support: TransferSupport): Boolean {
                    if (!canImport(support)) return false
                    val droppedFiles = runCatching {
                        @Suppress("UNCHECKED_CAST")
                        support.transferable.getTransferData(DataFlavor.javaFileListFlavor)
                            as? List<File>
                    }
                        .getOrNull()
                        .orEmpty()
                    // Reading incidental flavors inside a native macOS drop can disturb AWT focus.
                    val readOtherFlavors = shouldReadNonFileDropFlavors(droppedFiles)
                    val pendingImages =
                        if (readOtherFlavors) droppedImages(support.transferable) else emptyList()
                    val text =
                        if (readOtherFlavors) droppedTextPayload(support.transferable) else null
                    val textToDispatch =
                        if (pendingImages.isNotEmpty()) text?.takeIf { it.startsWith("file:") }
                        else text
                    val accepted = dispatchDroppedData(droppedFiles, textToDispatch, pendingImages)
                    if (accepted && support.isDrop) scheduleRestoreInputAfterExternalDrop()
                    return accepted
                }
            }
        installTransferHandler(browser.component, handler)
        (browser.browserComponent as? JComponent)?.let { installTransferHandler(it, handler) }
    }

    private fun installTransferHandler(component: JComponent, handler: TransferHandler) {
        component.transferHandler = handler
        component.components.filterIsInstance<JComponent>().forEach {
            installTransferHandler(it, handler)
        }
    }

    private fun installDragHandler() {
        // macOS screenshot drags sometimes arrive as a CEF-native drag (file
        // promise) instead of going through the Swing TransferHandler. A native
        // OSR drop leaves Chromium holding focus while macOS has no key window ->
        // IDE typing dies. Returning `true` forwards the drag to the embedded
        // component's Swing TransferHandler so the existing restore path always
        // runs.
        val handler = CefDragHandler { _, _, _ -> true }
        browser.jbCefClient.addDragHandler(handler, browser.cefBrowser)
        Disposer.register(parentDisposable) {
            browser.jbCefClient.removeDragHandler(handler, browser.cefBrowser)
        }
    }

    private fun isFocusInsideBrowser(): Boolean {
        val focusOwner = currentFocusOwner() ?: return false
        return isBrowserFocusOwner(focusOwner)
    }

    private fun currentFocusOwner(): Component? {
        val manager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        return manager.permanentFocusOwner ?: manager.focusOwner
    }

    private fun isBrowserFocusOwner(focusOwner: Component): Boolean {
        return browser.component == focusOwner || browser.component.isAncestorOf(focusOwner)
    }

    private fun scheduleRestoreInputAfterExternalDrop() {
        if (macDropFocus == null) {
            ApplicationManager.getApplication().invokeLater {
                if (dropEnabled()) restoreInputAfterExternalDrop()
            }
            return
        }
        val target = browser.browserComponent ?: browser.component
        val window = SwingUtilities.getWindowAncestor(target) ?: return
        ApplicationManager.getApplication().invokeLater {
            if (
                !dropEnabled() ||
                    !target.isShowing ||
                    SwingUtilities.getWindowAncestor(target) !== window
            )
                return@invokeLater
            macDropFocus.afterDrop(target)
            if (window.isFocused) restoreInputAfterExternalDrop(macDropTarget = target)
        }
    }

    private fun restoreInputAfterExternalDrop(
        macDropTarget: Component? = null,
        onRestored: () -> Unit = {},
    ) {
        if (isDisposed()) return
        // Detach JCEF's input method even when the editor now owns focus.
        browser.cefBrowser.setFocus(false)
        val focus = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val owner =
            if (macDropTarget != null) focus.focusOwner ?: focus.permanentFocusOwner
            else currentFocusOwner()
        if (
            !afterDropShouldRestoreBrowserFocus(
                owner != null && isBrowserFocusOwner(owner),
                owner == null,
            )
        ) {
            onRestored()
            return
        }

        // During the macOS drag handoff, clearing the global owner can leave even a focused
        // window discarding all keys. The move to the parent already forces a real transition.
        if (macDropTarget == null) focus.clearGlobalFocusOwner()
        val awayTarget = findFocusRoundTripTarget()
        val host = macDropTarget?.let { SwingUtilities.getWindowAncestor(it) }
        fun returnFocus() {
            if (isDisposed()) return
            if (macDropTarget != null) {
                if (
                    !dropEnabled() ||
                        host?.isFocused != true ||
                        SwingUtilities.getWindowAncestor(macDropTarget) !== host
                )
                    return
                val current = focus.focusOwner
                if (current != null && current !== awayTarget && !isBrowserFocusOwner(current))
                    return
            }
            (macDropTarget ?: browser.component).requestFocusInWindow()
            browser.cefBrowser.setFocus(true)
            onRestored()
        }
        if (awayTarget != null) {
            awayTarget.requestFocusInWindow()
            ApplicationManager.getApplication().invokeLater { returnFocus() }
        } else returnFocus()
    }

    /**
     * Returns a nearby non-browser Swing component that can receive focus so the browser component
     * experiences a real focus transition. Skipping the round trip leaves a stale IME peer attached
     * after a macOS screenshot drop (IDE-wide typing freeze). The tool-window root panel is used
     * when available; otherwise the top-level ancestor's focus traversal root.
     */
    private fun findFocusRoundTripTarget(): Component? {
        val parent = browser.component.parent
        if (parent != null && parent.isShowing) return parent
        return browser.component.topLevelAncestor?.takeIf { it.isShowing }
    }

    /** IDE Paste action. EDT only. */
    fun paste() {
        if (isDisposed()) return
        if (!canBridgePaste() || !pasteClipboardData()) nativePaste()
    }

    private fun canBridgePaste(): Boolean =
        OpenCodeSettingsState.getInstance().enableChatFileDrop &&
            dropResultQuery.isAvailable &&
            OpenCodeServerProtocol.isOpenCodeServerPage(
                serverManager.getBrowserUrl(),
                currentPageUrl(),
            )

    private fun nativePaste() {
        if (!isDisposed())
            (browser.cefBrowser.focusedFrame ?: browser.cefBrowser.mainFrame)?.paste()
    }

    private fun pasteClipboardData(): Boolean {
        val contents = clipboardContents()
        val files =
            contents?.let(::clipboardFiles).orEmpty().distinctBy {
                it.toPath().toAbsolutePath().normalize()
            }
        val pendingImages =
            if (files.isEmpty()) {
                pendingImages(
                    contents,
                    fileNamePrefix = "pasted-image",
                    warningDescription = "pasted image",
                )
            } else {
                emptyList()
            }
        // File/image owners advertise incidental text (paths, HTML captions). Read only one
        // payload, preserving an oversized result as distinct from an unavailable flavor.
        val textResult =
            if (files.isEmpty() && pendingImages.isEmpty()) {
                contents?.let(::droppedTextPayloadResult)
            } else null
        if (textResult === OpenCodeClipboardText.ReadResult.TooLarge) {
            showFileDropWarning(
                listOf(
                    "The clipboard text exceeds the ${OpenCodeClipboardText.MAX_CHARS} character limit.",
                ),
            )
            return true // Consume the oversized paste; never replay it through native Paste.
        }
        val text = (textResult as? OpenCodeClipboardText.ReadResult.Text)?.value
        if (
            files.isEmpty() &&
                pendingImages.isEmpty() &&
                text == null &&
                waylandClipboardReader == null &&
                textResult == null
        )
            return false
        if (dispatchDroppedData(files, text, pendingImages, clipboardPaste = true)) return true
        if (files.isEmpty()) return false
        showFileDropWarning(listOf("Open a conversation before pasting files."))
        return true
    }

    private fun dispatchDroppedData(
        files: List<File>,
        textPlain: String?,
        pendingImages: List<PendingDroppedImage> = emptyList(),
        clipboardPaste: Boolean = false,
    ): Boolean {
        if (
            files.isEmpty() &&
                textPlain.isNullOrEmpty() &&
                pendingImages.isEmpty() &&
                !(clipboardPaste && waylandClipboardReader != null)
        )
            return false
        val workspace = configuredWorkspace()
        val connection = serverManager.getConnection() ?: return false
        val serverUrl = connection.browserUrl
        val initialPageUrl = currentPageUrl() ?: return false
        if (!OpenCodeServerProtocol.isOpenCodeServerPage(serverUrl, initialPageUrl)) return false
        val clipboard = OpenCodeBrowserSnippets.frontend(connection.version).clipboard
        val documentRevision = browserDocumentRevision()
        val batchID = "${if (clipboardPaste) "paste" else "drop"}-${nextDropID.incrementAndGet()}"
        val rootUrl = OpenCodeServerProtocol.buildServerRootUrl(serverUrl)
        val contextIsCurrent = {
            val current = serverManager.getConnection()
            current == connection &&
                !isDisposed() &&
                initialPageUrl == currentPageUrl() &&
                OpenCodeSettingsState.getInstance().enableChatFileDrop &&
                dispatchContextMatches(
                    initialDocumentRevision = documentRevision,
                    currentDocumentRevision = browserDocumentRevision(),
                    initialServerGeneration = connection.generation,
                    currentServerGeneration = current.generation,
                    initialServerUrl = serverUrl,
                    currentServerUrl = current.browserUrl,
                    initialDirectory = workspace,
                    currentDirectory = configuredWorkspace(),
                    browserUrl = currentPageUrl(),
                )
        }
        if (clipboardPaste) {
            val timeout = Runnable {
                if (pendingPastes.remove(batchID) != null && contextIsCurrent()) {
                    // Never retry a timed-out acknowledgement: the page may already have inserted
                    // it.
                    showFileDropWarning(
                        listOf(
                            "The paste could not be confirmed. Check the field before trying again.",
                        ),
                    )
                }
            }
            pendingPastes[batchID] = PendingPaste(contextIsCurrent, timeout)
            pasteAlarm.addRequest(timeout, 30_000)
            browser.cefBrowser.executeJavaScript(
                clipboard.buildCaptureClipboardPasteScript(
                    batchID,
                    enabled = true,
                    requiredPageUrl = initialPageUrl,
                )!!,
                rootUrl,
                0,
            )
        }

        preparationExecutor.execute {
            if (isDisposed()) return@execute
            // Capture above precedes this slow read. Keep the same ordered worker, destination
            // checks and acknowledgement for the Paste action on every platform.
            val wayland = if (clipboardPaste) waylandClipboardReader?.invoke() else null
            if (
                wayland === OpenCodeWaylandClipboard.Result.TooLarge ||
                    (wayland is OpenCodeWaylandClipboard.Result.Text && wayland.value.isEmpty())
            ) {
                ApplicationManager.getApplication().invokeLater {
                    pendingPastes.remove(batchID)?.let { pasteAlarm.cancelRequest(it.timeout) }
                    if (
                        wayland === OpenCodeWaylandClipboard.Result.TooLarge && contextIsCurrent()
                    ) {
                        showFileDropWarning(
                            listOf(
                                "The clipboard text exceeds the ${OpenCodeClipboardText.MAX_CHARS} character limit.",
                            ),
                        )
                    }
                }
                return@execute
            }
            val data =
                when (wayland) {
                    is OpenCodeWaylandClipboard.Result.Text ->
                        PendingDroppedData(emptyList(), wayland.value, emptyList())
                    else -> PendingDroppedData(files, textPlain, pendingImages)
                }
            val nativeFallback =
                wayland === OpenCodeWaylandClipboard.Result.Unavailable &&
                    data.files.isEmpty() &&
                    data.images.isEmpty() &&
                    data.text == null
            fun cancelReferences(
                message: String =
                    "A selected file changed or is unavailable in this workspace. Check the files and try again.",
            ) {
                ApplicationManager.getApplication().invokeLater {
                    pendingPastes.remove(batchID)?.let { pasteAlarm.cancelRequest(it.timeout) }
                    if (!isDisposed()) showFileDropWarning(listOf(message))
                }
            }
            // Text and screenshot pastes need no project I/O. For files, a stale working
            // directory must never cause a project reference to become a binary attachment.
            fun fileWorkspace() =
                OpenCodeHostPaths.connectedWorkspace(serverManager.backendId, connection, workspace)
            val initial =
                if (data.files.isEmpty()) null
                else fileWorkspace() ?: return@execute cancelReferences()
            if (data.files.any(File::isDirectory))
                return@execute cancelReferences(
                    "Select individual files. Folders can’t be added to chat.",
                )
            val projectDirectory = initial?.directory?.toString()
            val classifiedFiles =
                classifyDroppedFiles(
                    data.files,
                    projectDirectory,
                    connection.sandboxShadowedRoots,
                    initial?.root,
                ) ?: return@execute cancelReferences()
            val references = classifiedFiles.filterIsInstance<OpenCodeProjectFile>()
            val fileTextDrops = references.map { it.reference }
            val textDrops =
                if (clipboardPaste) fileTextDrops
                else fileTextDrops.ifEmpty { droppedTextPlainItems(data.files, data.text) }
            val attachments = classifiedFiles.filterIsInstance<OpenCodeChatFile.Attachment>()
            val selection = selectDroppedFiles(attachments)
            val preparedImages =
                if (
                    data.images.isNotEmpty() &&
                        shouldUseDroppedImageFlavor(data.files, projectDirectory)
                ) {
                    prepareDroppedImages(data.images)
                } else {
                    PreparedDroppedImages(emptyList(), emptyList())
                }
            val counts =
                payloadCounts(
                    textDrops.size,
                    selection.acceptedFiles.size,
                    preparedImages.payloads.size,
                )
            val payloadTextDrops = textDrops.take(counts[0])
            val payloadFiles = selection.acceptedFiles.take(counts[1])
            val payloadImages = preparedImages.payloads.take(counts[2])
            val capWarning =
                if (
                    textDrops.size + selection.acceptedFiles.size + preparedImages.payloads.size >
                        MAX_DROPPED_PAYLOADS
                ) {
                    listOf(
                        "At most $MAX_DROPPED_PAYLOADS files and references can be included at once.",
                    )
                } else {
                    emptyList()
                }
            val warnings =
                selection.rejectionMessages + preparedImages.rejectionMessages + capWarning
            val readWarnings = mutableListOf<String>()
            val payloads =
                payloadFiles.mapNotNull { attachment ->
                    droppedFilePayload(attachment).also { payload ->
                        if (payload == null)
                            readWarnings += "${attachment.file.name} changed or could not be read."
                    }
                } + payloadImages
            if (
                initial != null &&
                    (fileWorkspace() != initial ||
                        attachments.any { !it.isCurrent() } ||
                        references.take(counts[0]).any {
                            !it.isCurrent(initial.directory, connection.sandboxShadowedRoots)
                        })
            )
                return@execute cancelReferences()
            if (warnings.isNotEmpty() || readWarnings.isNotEmpty())
                showFileDropWarning(warnings + readWarnings)
            if (!clipboardPaste && payloadTextDrops.isEmpty() && payloads.isEmpty()) return@execute
            ApplicationManager.getApplication().invokeLater {
                if (clipboardPaste) {
                    val pending = pendingPastes[batchID] ?: return@invokeLater
                    // Native Paste reads the full clipboard again, including files the IDE
                    // converted to references or rejected. Only unchanged batches can fall back.
                    pending.allowNativePaste =
                        files.isEmpty() &&
                            warnings.isEmpty() &&
                            payloads.size == payloadFiles.size + payloadImages.size
                }
                if (contextIsCurrent()) {
                    val script =
                        if (clipboardPaste)
                            clipboard.buildClipboardPasteScript(
                                files = payloads,
                                text = data.text,
                                fileReferences = payloadTextDrops,
                                batchId = batchID,
                                resultCallback = dropResultQuery.inject("batchId + '\\n' + result"),
                                enabled = true,
                                nativeFallback = nativeFallback,
                                requiredPageUrl = initialPageUrl,
                            )
                        else
                            clipboard.buildDispatchDroppedFilesScript(
                                payloads,
                                textPlain = payloadTextDrops,
                                enabled = OpenCodeSettingsState.getInstance().enableChatFileDrop,
                                batchId = batchID,
                                resultCallback =
                                    dropResultQuery.inject(
                                        "batchId + '\\n' + (accepted ? '1' : '0')",
                                    ),
                                focusPrompt = isFocusInsideBrowser(),
                                requiredPageUrl = initialPageUrl,
                            )
                    if (script != null) {
                        val dispatch = {
                            if (contextIsCurrent())
                                browser.cefBrowser.executeJavaScript(script, rootUrl, 0)
                        }
                        // Keep the screenshot IME workaround, but finish its focus round trip
                        // before
                        // dispatch. Ordinary text and Linux/Wayland pastes must not reset focus.
                        if (
                            clipboardPaste &&
                                SystemInfo.isMac &&
                                (data.files.isNotEmpty() || data.images.isNotEmpty())
                        ) {
                            restoreInputAfterExternalDrop(onRestored = dispatch)
                        } else dispatch()
                    }
                } else if (!isDisposed()) {
                    pendingPastes.remove(batchID)?.let { pasteAlarm.cancelRequest(it.timeout) }
                    showFileDropWarning(
                        listOf("The OpenCode page changed before the files were ready."),
                    )
                }
            }
        }
        return true
    }

    private fun droppedImages(transferable: Transferable): List<PendingDroppedImage> {
        if (!transferable.isDataFlavorSupported(DataFlavor.imageFlavor)) return emptyList()
        // The file checks that decide whether this image flavor is incidental run later on the
        // pooled preparation thread; only capture the Transferable's image on the EDT here.
        return pendingImages(
            transferable,
            fileNamePrefix = "dropped-image",
            warningDescription = "dropped image",
        )
    }

    private fun pendingImages(
        transferable: Transferable?,
        fileNamePrefix: String,
        warningDescription: String,
    ): List<PendingDroppedImage> {
        val image = transferable?.let(::transferableImage) ?: return emptyList()
        return listOf(PendingDroppedImage(image, fileNamePrefix, warningDescription))
    }

    private fun transferableImage(transferable: Transferable): Image? {
        return runCatching {
            if (transferable.isDataFlavorSupported(DataFlavor.imageFlavor)) {
                transferable.getTransferData(DataFlavor.imageFlavor) as? Image
            } else null
        }
            .getOrNull()
    }

    private fun prepareDroppedImages(images: List<PendingDroppedImage>): PreparedDroppedImages {
        val payloads = mutableListOf<OpenCodeServerProtocol.DroppedFilePayload>()
        val rejectionMessages = mutableListOf<String>()
        for (pending in images) {
            val bytes = encodeImageToPng(pending.image)
            if (bytes == null) {
                rejectionMessages += "The ${pending.warningDescription} could not be read."
                continue
            }
            if (bytes.size > MAX_DROPPED_FILE_BYTES) {
                rejectionMessages +=
                    "The ${pending.warningDescription} is larger than ${formatFileSize(MAX_DROPPED_FILE_BYTES)}."
                continue
            }
            val timestamp = System.currentTimeMillis()
            payloads +=
                OpenCodeServerProtocol.DroppedFilePayload(
                    name = "${pending.fileNamePrefix}-$timestamp.png",
                    mime = "image/png",
                    lastModified = timestamp,
                    base64 = Base64.getEncoder().encodeToString(bytes),
                )
        }
        return PreparedDroppedImages(payloads, rejectionMessages)
    }

    private fun clipboardFiles(transferable: Transferable): List<File> {
        return runCatching { FileCopyPasteUtil.getFileList(transferable).orEmpty() }
            .getOrDefault(emptyList())
    }

    private fun selectDroppedFiles(files: List<OpenCodeChatFile.Attachment>): DroppedFileSelection {
        val acceptedFiles = mutableListOf<OpenCodeChatFile.Attachment>()
        val rejectionMessages = mutableListOf<String>()
        var totalBytes = 0L
        files.forEach { attachment ->
            val file = attachment.file
            val size = attachment.size
            if (size > MAX_DROPPED_FILE_BYTES) {
                rejectionMessages +=
                    "${file.name} is larger than ${formatFileSize(MAX_DROPPED_FILE_BYTES)}."
                return@forEach
            }
            if (totalBytes + size > MAX_DROPPED_FILES_TOTAL_BYTES) {
                rejectionMessages +=
                    "${file.name} would exceed the total drop limit of ${formatFileSize(MAX_DROPPED_FILES_TOTAL_BYTES)}."
                return@forEach
            }
            acceptedFiles += attachment
            totalBytes += size
        }
        return DroppedFileSelection(acceptedFiles, rejectionMessages)
    }

    private fun droppedTextPlainItems(files: List<File>, textPlain: String?): List<String> {
        if (files.isNotEmpty()) return emptyList()
        val text = textPlain?.takeIf { it.isNotBlank() } ?: return emptyList()
        val lines = text.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
        if (lines.size > 1 && lines.all { it.startsWith("file:") }) return lines
        return listOf(text)
    }

    private fun supportsText(transferable: Transferable): Boolean {
        return OpenCodeClipboardText.supports(transferable)
    }

    private fun supportsImageDrop(support: TransferHandler.TransferSupport): Boolean {
        return support.isDrop && support.isDataFlavorSupported(DataFlavor.imageFlavor)
    }

    private fun droppedTextPayload(transferable: Transferable): String? {
        return OpenCodeClipboardText.read(transferable)
    }

    private fun droppedTextPayloadResult(
        transferable: Transferable,
    ): OpenCodeClipboardText.ReadResult? =
        OpenCodeClipboardText.readResult(transferable).takeUnless {
            it === OpenCodeClipboardText.ReadResult.Unavailable
        }

    private fun showFileDropWarning(rejectionMessages: List<String>) {
        if (!ApplicationManager.getApplication().isDispatchThread) {
            ApplicationManager.getApplication().invokeLater {
                if (!isDisposed()) showFileDropWarning(rejectionMessages)
            }
            return
        }
        val group =
            NotificationGroupManager.getInstance()
                .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID) ?: return
        val visibleMessages = rejectionMessages.take(3)
        val remaining = rejectionMessages.size - visibleMessages.size
        val suffix = if (remaining > 0) "; $remaining more skipped" else ""
        group
            .createNotification(
                "Could not add clipboard or dropped content to OpenCode",
                notificationText(visibleMessages.joinToString("; ") + suffix),
                NotificationType.WARNING,
            )
            .notify(project)
    }

    private fun formatFileSize(bytes: Long): String {
        return "${bytes / (1024L * 1024L)} MiB"
    }

    private data class DroppedFileSelection(
        val acceptedFiles: List<OpenCodeChatFile.Attachment>,
        val rejectionMessages: List<String>,
    )

    private class PendingPaste(val isCurrent: () -> Boolean, val timeout: Runnable) {
        var allowNativePaste = false
    }

    private data class PendingDroppedData(
        val files: List<File>,
        val text: String?,
        val images: List<PendingDroppedImage>,
    )

    private data class PendingDroppedImage(
        val image: Image,
        val fileNamePrefix: String,
        val warningDescription: String,
    )

    private data class PreparedDroppedImages(
        val payloads: List<OpenCodeServerProtocol.DroppedFilePayload>,
        val rejectionMessages: List<String>,
    )

    private fun droppedFilePayload(
        attachment: OpenCodeChatFile.Attachment,
    ): OpenCodeServerProtocol.DroppedFilePayload? {
        return runCatching {
            val file = attachment.file
            val path = file.toPath()
            val bytes = attachment.readBytes(MAX_DROPPED_FILE_BYTES) ?: return null
            OpenCodeServerProtocol.DroppedFilePayload(
                name = file.name,
                mime = Files.probeContentType(path) ?: "application/octet-stream",
                lastModified = file.lastModified(),
                base64 = Base64.getEncoder().encodeToString(bytes),
            )
        }
            .getOrNull()
    }
}
