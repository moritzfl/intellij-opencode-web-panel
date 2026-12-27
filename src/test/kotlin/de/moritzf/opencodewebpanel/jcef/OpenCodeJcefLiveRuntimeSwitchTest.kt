package de.moritzf.opencodewebpanel.jcef

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.intellij.ide.DataManager
import com.intellij.ide.IdeEventQueue
import com.intellij.ide.impl.OpenProjectTask
import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.actionSystem.KeyboardShortcut
import com.intellij.openapi.actionSystem.ex.ActionUtil
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.ComponentManagerEx
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.impl.FileEditorManagerImpl
import com.intellij.openapi.keymap.KeymapManager
import com.intellij.openapi.keymap.impl.ActionProcessor
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.project.ex.ProjectManagerEx
import com.intellij.openapi.project.impl.ProjectImpl
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.impl.IdeGlassPaneImpl
import com.intellij.platform.util.coroutines.childScope
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.replaceService
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.util.Alarm
import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserScriptScheduler
import de.moritzf.opencodewebpanel.browser.OpenCodeBrowserSnippets
import de.moritzf.opencodewebpanel.browser.OpenCodeDocumentStartInjector
import de.moritzf.opencodewebpanel.browser.OpenCodeJsQuery
import de.moritzf.opencodewebpanel.browser.createOpenCodeBrowserBeforeReplacement
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeUiSetting
import de.moritzf.opencodewebpanel.features.OpenCodeChatInputService
import de.moritzf.opencodewebpanel.features.OpenCodeDirectPromptRequest
import de.moritzf.opencodewebpanel.features.OpenCodeFileDropHandler
import de.moritzf.opencodewebpanel.features.OpenCodeWaylandClipboard
import de.moritzf.opencodewebpanel.server.OpenCodeProcessTerminator
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxProcessRunner
import de.moritzf.opencodewebpanel.server.isSuccessfulOpenCodeDocumentLoad
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeBrowserShortcutHandler
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePageLifecycle
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanel
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanelController
import de.moritzf.opencodewebpanel.toolWindow.OpenCodePanelInjections
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.awt.image.BufferedImage
import java.io.File
import java.lang.reflect.Proxy
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.network.CefRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Opt-in, against two isolated real `opencode serve` processes, never the synthetic HTML fixture.
 */
class OpenCodeJcefLiveRuntimeSwitchTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()

    private lateinit var executable: String
    private lateinit var origins: List<String>
    private lateinit var workspace: String
    private lateinit var protocol: OpenCodeWireProtocol
    private lateinit var nativeSession: String
    private val servers = mutableListOf<Process>()

    @Before
    fun setUp() {
        OpenCodeJcefTestHelper.assumeHarnessEnabled()
        val cli =
            System.getenv("OPENCODE_JCEF_EXECUTABLE")
                ?: OpenCodeServerProtocol.detectExecutablePath()
        assumeTrue("Install opencode to run the live JCEF tests", cli != null)
        executable = checkNotNull(cli)
        workspace = temp.newFolder("workspace").toPath().toRealPath().toString()
        origins = listOf(startServer(executable, "native"), startServer(executable, "sandbox"))
        protocol =
            OpenCodeServerProtocol.detectWireProtocol(
                origins[0],
                "Basic b3BlbmNvZGU6cHJvYmUtb25seQ==",
            )
        val v2 = protocol == OpenCodeWireProtocol.V2_CLI
        val path =
            if (v2) "/api/session"
            else "/session?directory=${URLEncoder.encode(workspace, StandardCharsets.UTF_8)}"
        val connection = URI("${origins[0]}$path").toURL().openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 5_000
            connection.readTimeout = 15_000
            connection.requestMethod = "POST"
            connection.setRequestProperty("Authorization", "Basic b3BlbmNvZGU6cHJvYmUtb25seQ==")
            connection.setRequestProperty("Content-Type", "application/json")
            connection.doOutput = true
            val body =
                JsonObject().apply {
                    addProperty("title", "Native fixture session")
                    if (v2)
                        add("location", JsonObject().apply { addProperty("directory", workspace) })
                }
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            nativeSession =
                connection.inputStream.bufferedReader().use {
                    val json = JsonParser.parseString(it.readText()).asJsonObject
                    (if (v2) json.getAsJsonObject("data") else json).get("id").asString
                }
        } finally {
            connection.disconnect()
        }
    }

    @After
    fun tearDown() {
        try {
            ApplicationManager.getApplication().invokeAndWait {
                Disposer.dispose(disposable.disposable)
            }
        } finally {
            servers.forEach { it.destroy() }
            servers.forEach {
                if (!it.waitFor(5, TimeUnit.SECONDS))
                    it.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            }
        }
    }

    private fun startServer(executable: String, name: String): String {
        val root = temp.newFolder(name).toPath().toRealPath()
        Files.createDirectories(root.resolve("config/opencode"))
        Files.createDirectories(root.resolve("home"))
        Files.writeString(
            root.resolve("config/opencode/opencode.json"),
            """{"plugin":[],"mcp":{}}""",
        )
        val log = root.resolve("server.log")
        // OpenCode 1.x tries 4096 first for --port 0. Keep JCEF's origin unique across fixtures.
        val port = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val process =
            ProcessBuilder(
                    executable,
                    "serve",
                    "--hostname",
                    "127.0.0.1",
                    "--port",
                    port.toString(),
                    "--print-logs",
                )
                .directory(Path.of(workspace).toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .apply {
                    environment().clear()
                    environment()
                        .putAll(
                            mapOf(
                                "PATH" to OpenCodeServerProtocol.resolvePath(),
                                "HOME" to root.resolve("home").toString(),
                                "OPENCODE_TEST_HOME" to root.resolve("home").toString(),
                                "XDG_CONFIG_HOME" to root.resolve("config").toString(),
                                "XDG_DATA_HOME" to root.resolve("data").toString(),
                                "XDG_CACHE_HOME" to root.resolve("cache").toString(),
                                "XDG_STATE_HOME" to root.resolve("state").toString(),
                                "OPENCODE_DISABLE_PROJECT_CONFIG" to "1",
                                "OPENCODE_DISABLE_MODELS_FETCH" to "1",
                                "npm_config_offline" to "true",
                                "OPENCODE_DISABLE_AUTOUPDATE" to "1",
                                "OPENCODE_SERVER_PASSWORD" to "probe-only",
                            ),
                        )
                }
                .start()
        servers += process
        var origin: String? = null
        OpenCodeJcefTestHelper.awaitCondition("isolated $name server", 60) {
            val text = Files.readString(log)
            assertTrue("Isolated server exited: $text", process.isAlive)
            origin =
                Regex("listening on (http://127\\.0\\.0\\.1:[0-9]+)")
                    .find(text)
                    ?.groupValues
                    ?.get(1)
            origin != null
        }
        return checkNotNull(origin)
    }

    @Test
    fun idlessSessionRouteReallyRendersAnEmptyMain() {
        val origin = origins[0]
        val browser =
            open(
                origin,
                "$origin/server/${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(origin.toByteArray())}/session",
            )
        OpenCodeJcefTestHelper.awaitCondition("SPA shell mounted") {
            evaluate(browser, "!!document.querySelector('main')") == "true"
        }
        Thread.sleep(1_000)
        assertEquals("0", evaluate(browser, "document.querySelector('main').children.length"))
    }

    @Test
    fun homeRouteSurvivesRepeatedBackendBrowserReplacement() {
        var previous: Disposable? = null
        repeat(6) { index ->
            val origin = origins[index % origins.size]
            val parent = Disposer.newDisposable("live runtime browser $index")
            Disposer.register(disposable.disposable, parent)
            val browser =
                open(
                    origin,
                    OpenCodeServerProtocol.buildServerSessionUrl(origin),
                    parent,
                    beforeLoad =
                        previous?.let { old ->
                            { SwingUtilities.invokeAndWait { Disposer.dispose(old) } }
                        },
                )
            // The region can mount a moment before its text (seen once on CLI 2.3.0); wait for
            // both.
            OpenCodeJcefTestHelper.awaitCondition(
                "real home content after backend replacement $index",
                30,
            ) {
                evaluate(
                    browser,
                    "!!document.querySelector('main [role=region]') && document.body.innerText.length > 20",
                ) == "true"
            }
            previous = parent
        }
    }

    @Test
    fun knownSessionStillOpensWithItsComposer() {
        val browser =
            open(
                origins[0],
                OpenCodeServerProtocol.buildServerSessionUrl(origins[0], nativeSession),
            )
        OpenCodeJcefTestHelper.awaitCondition("known native session composer", 30) {
            evaluate(browser, "!!document.querySelector('main [contenteditable=true]')") == "true"
        }
        assertTrue(browser.cefBrowser.url.contains("/session/$nativeSession"))
    }

    private fun browserBackend(
        connection: OpenCodeServerConnection =
            OpenCodeServerConnection(origins[0], "", null, protocol, 1, 0, workspace),
    ) =
        Proxy.newProxyInstance(
            OpenCodeServerBackend::class.java.classLoader,
            arrayOf(OpenCodeServerBackend::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getBrowserUrl" -> connection.browserUrl
                "getConnection" -> connection
                "getWireProtocol" -> connection.wireProtocol
                "getBackendId" -> OpenCodeServerBackend.NATIVE_ID
                else -> error("Unexpected browser backend call: ${method.name}")
            }
        } as OpenCodeServerBackend

    @Test
    fun clipboardPasteUsesIdeShortcutsWithCaretUndoAndImages() {
        val lifetime =
            Disposer.newCheckedDisposable().also { Disposer.register(disposable.disposable, it) }
        // Keep X11 selection ownership and native image encoders out of the IDE-to-composer test.
        val clipboard = Clipboard("OpenCode paste fixture")
        val settings = OpenCodeSettingsState.getInstance()
        val wasEnabled = settings.enableChatFileDrop
        settings.enableChatFileDrop = true
        val backend = browserBackend()
        lateinit var pasteHandler: OpenCodeFileDropHandler
        val browser =
            open(
                origins[0],
                OpenCodeServerProtocol.buildServerSessionUrl(origins[0], nativeSession),
                onBrowserCreated = {
                    pasteHandler =
                        OpenCodeFileDropHandler(
                            ProjectManager.getInstance().defaultProject,
                            it,
                            backend,
                            { workspace },
                            { 0L },
                            { lifetime.isDisposed },
                            disposable.disposable,
                            waylandClipboardReader = null,
                            clipboardContents = { clipboard.getContents(null) },
                        )
                    assertTrue(pasteHandler.isResultChannelAvailable())
                    pasteHandler.install()
                    OpenCodeBrowserShortcutHandler(it, backend, disposable.disposable)
                        .install(pasteHandler::paste, {})
                },
            )
        val keymap = KeymapManager.getInstance().activeKeymap
        val remapped = KeyboardShortcut(KeyStroke.getKeyStroke("ctrl alt shift V"), null)
        try {
            OpenCodeJcefTestHelper.awaitCondition("clipboard composer") {
                evaluate(browser, "!!document.querySelector('main [contenteditable=true]')") ==
                    "true"
            }
            ApplicationManager.getApplication().invokeAndWait {
                val frame = SwingUtilities.getWindowAncestor(browser.component) as JFrame
                frame.glassPane = IdeGlassPaneImpl(frame.rootPane)
                keymap.addShortcut(IdeActions.ACTION_PASTE, remapped)
            }
            val component = browser.browserComponent as? JComponent ?: browser.component
            assertEquals(
                1,
                ActionUtil.getActions(component).count {
                    it.shortcutSet.shortcuts.contains(remapped)
                },
            )
            assertTrue(
                ActionManager.getInstance()
                    .getAction(IdeActions.ACTION_PASTE)
                    .shortcutSet
                    .shortcuts
                    .contains(remapped),
            )
            fun paste(
                value: Transferable,
                shortcut: KeyboardShortcut = remapped,
            ) {
                ApplicationManager.getApplication().invokeAndWait {
                    clipboard.setContents(value, null)
                    // ApplicationRule's JFrame cannot acquire OS focus reliably. Supply that
                    // component to the real IDE shortcut resolver, then run its selected
                    // action.
                    val event =
                        KeyEvent(
                            component,
                            KeyEvent.KEY_PRESSED,
                            System.currentTimeMillis(),
                            shortcut.firstKeyStroke.modifiers,
                            shortcut.firstKeyStroke.keyCode,
                            KeyEvent.CHAR_UNDEFINED,
                        )
                    val dispatcher = IdeEventQueue.getInstance().keyEventDispatcher
                    dispatcher.context.inputEvent = event
                    dispatcher.context.dataContext =
                        DataManager.getInstance().getDataContext(component)
                    try {
                        dispatcher.updateCurrentContext(component, shortcut)
                        assertSame(component, dispatcher.context.foundComponent)
                        assertTrue(
                            "IDE resolves the remapped Paste shortcut",
                            dispatcher.processAction(event, object : ActionProcessor() {}),
                        )
                    } finally {
                        dispatcher.context.clear()
                    }
                }
            }
            fun draft() =
                evaluate(
                    browser,
                    """(() => {
                        const input = document.querySelector('main [contenteditable=true]');
                        const copy = input.cloneNode(true);
                        const mentions = copy.querySelectorAll('[data-mention="attachment"]');
                        mentions.forEach(mention => mention.remove());
                        const text = copy.textContent.replace(/\u200b/g, '');
                        return mentions.length ? text.trimEnd() : text;
                    })()""",
                )
            // CLI 2.0.32 can render an attachment card instead of an image thumbnail.
            fun attachmentNames() =
                JsonParser.parseString(
                        evaluate(
                            browser,
                            """JSON.stringify(Array.from(document.querySelectorAll(
                                'main img[alt], [data-slot="composer-attachments"] [data-slot="attachment-card-title"]'
                            ), element => element.getAttribute('alt') ?? element.textContent))""",
                        ),
                    )
                    .asJsonArray
                    .map { it.asString }
            OpenCodeJcefTestHelper.awaitCondition("clipboard composer focused") {
                evaluate(
                    browser,
                    """(() => {
                        const input = document.querySelector('main [contenteditable=true]');
                        input.focus();
                        return document.activeElement === input;
                    })()""",
                ) == "true"
            }
            assertEquals(
                "true",
                evaluate(browser, "document.execCommand('insertText', false, 'before OLD after')"),
            )
            OpenCodeJcefTestHelper.awaitCondition("clipboard draft initialized") {
                draft() == "before OLD after"
            }
            assertEquals(
                "OLD",
                evaluate(
                    browser,
                    """(() => {
                        const input = document.querySelector('main [contenteditable=true]');
                        const range = document.createRange(); range.setStart(input.firstChild, 7); range.setEnd(input.firstChild, 10);
                        const selection = getSelection(); selection.removeAllRanges(); selection.addRange(range);
                        window.__pasteEvents = 0;
                        input.addEventListener('paste', () => window.__pasteEvents++);
                        return selection.toString();
                    })()""",
                ),
            )
            paste(StringSelection("NEW"))
            OpenCodeJcefTestHelper.awaitCondition("paste replaces selection once") {
                draft() == "before NEW after"
            }
            assertEquals("1", evaluate(browser, "window.__pasteEvents"))
            evaluate(browser, "document.execCommand('undo')")
            OpenCodeJcefTestHelper.awaitCondition("paste undo") { draft() == "before OLD after" }
            evaluate(browser, "document.execCommand('redo')")
            OpenCodeJcefTestHelper.awaitCondition("paste redo") { draft() == "before NEW after" }

            // Two rapid requests keep order and do not suppress the second paste with a timer.
            evaluate(
                browser,
                """(() => {
                const input = document.querySelector('main [contenteditable=true]');
                const range = document.createRange(); range.selectNodeContents(input); range.collapse(false);
                getSelection().removeAllRanges(); getSelection().addRange(range); return true;
            })()""",
            )
            val defaultPaste =
                KeyboardShortcut(
                    KeyStroke.getKeyStroke(
                        KeyEvent.VK_V,
                        if (com.intellij.openapi.util.SystemInfo.isMac) InputEvent.META_DOWN_MASK
                        else InputEvent.CTRL_DOWN_MASK,
                    ),
                    null,
                )
            paste(StringSelection("A"), shortcut = defaultPaste)
            paste(StringSelection("B"))
            OpenCodeJcefTestHelper.awaitCondition("ordered default and remapped shortcut pastes") {
                draft() == "before NEW afterAB"
            }
            assertEquals("3", evaluate(browser, "window.__pasteEvents"))

            // Replace a selection: Chromium may coalesce consecutive end-of-field inserts
            // into one undo step, so an append would not isolate the whitespace paste.
            evaluate(
                browser,
                """(() => {
                const range = document.createRange(); range.selectNodeContents(document.querySelector('main [contenteditable=true]'));
                getSelection().removeAllRanges(); getSelection().addRange(range); return true;
            })()""",
            )
            paste(StringSelection("  "))
            OpenCodeJcefTestHelper.awaitCondition("whitespace-only paste") { draft() == "  " }
            assertEquals("4", evaluate(browser, "window.__pasteEvents"))
            evaluate(browser, "document.execCommand('undo')")
            OpenCodeJcefTestHelper.awaitCondition("whitespace paste undo") {
                draft() == "before NEW afterAB"
            }
            evaluate(
                browser,
                """(() => {
                const range = document.createRange(); range.selectNodeContents(document.querySelector('main [contenteditable=true]')); range.collapse(false);
                getSelection().removeAllRanges(); getSelection().addRange(range); return true;
            })()""",
            )

            val image =
                BufferedImage(4, 3, BufferedImage.TYPE_INT_ARGB).apply {
                    setRGB(1, 1, 0xffff0000.toInt())
                }
            paste(
                object : Transferable {
                    override fun getTransferDataFlavors() =
                        arrayOf(DataFlavor.imageFlavor, DataFlavor.stringFlavor)

                    override fun isDataFlavorSupported(flavor: DataFlavor) =
                        flavor in transferDataFlavors

                    override fun getTransferData(flavor: DataFlavor): Any =
                        when (flavor) {
                            DataFlavor.imageFlavor -> image
                            DataFlavor.stringFlavor -> "incidental caption"
                            else -> throw UnsupportedFlavorException(flavor)
                        }
                },
            )
            OpenCodeJcefTestHelper.awaitCondition("screenshot clipboard attachment") {
                attachmentNames().count { it.startsWith("pasted-image-") } == 1
            }
            assertEquals("before NEW afterAB", draft())
            assertEquals("5", evaluate(browser, "window.__pasteEvents"))

            fun copiedFile(file: File) =
                object : Transferable {
                    override fun getTransferDataFlavors() = arrayOf(DataFlavor.javaFileListFlavor)

                    override fun isDataFlavorSupported(flavor: DataFlavor) =
                        flavor == DataFlavor.javaFileListFlavor

                    override fun getTransferData(flavor: DataFlavor): Any {
                        if (flavor != DataFlavor.javaFileListFlavor)
                            throw UnsupportedFlavorException(flavor)
                        return listOf(file)
                    }
                }
            val imageFile = temp.newFile("copied-image.png")
            javax.imageio.ImageIO.write(image, "png", imageFile)
            paste(copiedFile(imageFile))
            OpenCodeJcefTestHelper.awaitCondition("copied image file attachment") {
                attachmentNames().count { it == "copied-image.png" } == 1
            }
            assertEquals("before NEW afterAB", draft())
            assertEquals("6", evaluate(browser, "window.__pasteEvents"))

            // A project alias can have a different prefix from the real directory sent by the
            // server. Only a text reference should reach the page, even for an image file.
            val projectImage = Files.copy(imageFile.toPath(), Path.of(workspace, "sample.png"))
            val alias = temp.root.toPath().resolve("workspace-link")
            val selected = runCatching {
                Files.createSymbolicLink(alias, Path.of(workspace)).resolve("sample.png")
            }
                .getOrDefault(projectImage)
            evaluate(
                browser,
                """(() => {
                    document.querySelector('main [contenteditable=true]').focus();
                    window.__fileDrops = [];
                    window.addEventListener('drop', e => {
                      window.__fileDrops.push([e.dataTransfer.getData('text/plain'), e.dataTransfer.files.length]);
                    }, true);
                })()""",
            )
            paste(copiedFile(selected.toFile()))
            OpenCodeJcefTestHelper.awaitCondition("aliased project file pasted as a reference") {
                evaluate(browser, "JSON.stringify(window.__fileDrops)") ==
                    """[["file:sample.png",0]]"""
            }
            assertFalse(attachmentNames().contains("sample.png"))
            assertEquals("6", evaluate(browser, "window.__pasteEvents"))
        } finally {
            ApplicationManager.getApplication().invokeAndWait {
                keymap.removeShortcut(IdeActions.ACTION_PASTE, remapped)
                settings.enableChatFileDrop = wasEnabled
            }
        }
    }

    @Test
    fun waylandPasteSharesDestinationGuardsAndPlainInputFallback() {
        val lifetime =
            Disposer.newCheckedDisposable().also { Disposer.register(disposable.disposable, it) }
        val staleClipboard = StringSelection("stale X11 text")
        val settings = OpenCodeSettingsState.getInstance()
        val wasEnabled = settings.enableChatFileDrop
        settings.enableChatFileDrop = true
        val backend = browserBackend()
        val reads = AtomicInteger()
        val readOnEdt = AtomicReference(false)
        val result =
            AtomicReference<OpenCodeWaylandClipboard.Result>(
                OpenCodeWaylandClipboard.Result.Text("NEW"),
            )
        val blocked = AtomicReference<CountDownLatch?>()
        val started = CountDownLatch(1)
        lateinit var pasteHandler: OpenCodeFileDropHandler
        val browser =
            open(
                origins[0],
                OpenCodeServerProtocol.buildServerSessionUrl(origins[0], nativeSession),
                onBrowserCreated = {
                    pasteHandler =
                        OpenCodeFileDropHandler(
                            ProjectManager.getInstance().defaultProject,
                            it,
                            backend,
                            { workspace },
                            { 0L },
                            { lifetime.isDisposed },
                            disposable.disposable,
                            waylandClipboardReader = {
                                reads.incrementAndGet()
                                readOnEdt.set(
                                    readOnEdt.get() ||
                                        ApplicationManager.getApplication().isDispatchThread,
                                )
                                blocked.get()?.let { gate ->
                                    started.countDown()
                                    gate.await(10, TimeUnit.SECONDS)
                                }
                                result.get()
                            },
                            clipboardContents = { staleClipboard },
                        )
                    pasteHandler.install()
                },
            )
        try {
            OpenCodeJcefTestHelper.awaitCondition("Wayland paste composer") {
                evaluate(browser, "!!document.querySelector('main [contenteditable=true]')") ==
                    "true"
            }
            evaluate(
                browser,
                """(() => {
                const input = document.querySelector('main [contenteditable=true]'); input.focus();
                document.execCommand('insertText', false, 'before OLD after');
                const range = document.createRange(); range.setStart(input.firstChild, 7); range.setEnd(input.firstChild, 10);
                getSelection().removeAllRanges(); getSelection().addRange(range); return true;
            })()""",
            )
            ApplicationManager.getApplication().invokeAndWait { pasteHandler.paste() }
            fun draft() =
                evaluate(
                    browser,
                    "document.querySelector('main [contenteditable=true]').textContent.replace(/\\u200b/g, '')",
                )
            OpenCodeJcefTestHelper.awaitCondition("Wayland text supersedes stale AWT snapshot") {
                draft() == "before NEW after"
            }
            assertFalse(readOnEdt.get())

            // Changing focus while the native source is blocked must not select another composer.
            val gate = CountDownLatch(1)
            blocked.set(gate)
            result.set(OpenCodeWaylandClipboard.Result.Text("WRONG DESTINATION"))
            ApplicationManager.getApplication().invokeAndWait { pasteHandler.paste() }
            assertTrue(started.await(10, TimeUnit.SECONDS))
            evaluate(browser, "document.activeElement.blur()")
            gate.countDown()
            blocked.set(null)
            OpenCodeJcefTestHelper.awaitCondition("stale Wayland paste acknowledged") {
                evaluate(browser, "window.__opencodeIntellijPasteTargets.size") == "0"
            }
            assertEquals("before NEW after", draft())

            evaluate(browser, "document.querySelector('main [contenteditable=true]').focus()")
            var fieldText = "document.querySelector('main [contenteditable=true]').textContent"
            if (
                OpenCodeServerProtocol.detectWireProtocol(
                    origins[0],
                    "Basic b3BlbmNvZGU6cHJvYmUtb25seQ==",
                ) == OpenCodeWireProtocol.V2_CLI
            ) {
                // V2's real Home search is an ordinary input, without a custom paste handler.
                val home = origins[0] + "/"
                OpenCodeJcefTestHelper.invokeAndWaitForLoad(browser, home) { browser.loadURL(home) }
                val input =
                    "document.querySelector('[data-component=home-session-search] input, input[aria-controls=home-session-search-results]')"
                OpenCodeJcefTestHelper.awaitCondition("editable Home search") {
                    evaluate(browser, "!!($input)") == "true"
                }
                evaluate(
                    browser,
                    """(() => { const input = $input; input.focus(); document.execCommand('insertText', false, 'before OLD after'); input.setSelectionRange(7, 10); return true; })()""",
                )
                result.set(OpenCodeWaylandClipboard.Result.Text("NEW"))
                ApplicationManager.getApplication().invokeAndWait { pasteHandler.paste() }
                fieldText = "($input).value"
                OpenCodeJcefTestHelper.awaitCondition("Wayland paste into ordinary input") {
                    evaluate(browser, fieldText) == "before NEW after"
                }
                evaluate(browser, "document.execCommand('undo')")
                OpenCodeJcefTestHelper.awaitCondition("Wayland plain input undo") {
                    evaluate(browser, fieldText) == "before OLD after"
                }
            }

            // Missing wl-paste still uses the captured IDE text through the same insertion path.
            result.set(OpenCodeWaylandClipboard.Result.Unavailable)
            ApplicationManager.getApplication().invokeAndWait { pasteHandler.paste() }
            OpenCodeJcefTestHelper.awaitCondition("Wayland fallback to AWT") {
                evaluate(browser, fieldText).contains("stale X11 text")
            }
            val beforeDisable = reads.get()
            // Disabled handling delegates to Chromium. Keep the system clipboard out of the page.
            evaluate(
                browser,
                "window.addEventListener('paste', e => { e.preventDefault(); e.stopImmediatePropagation() }, { capture: true, once: true })",
            )
            settings.enableChatFileDrop = false
            ApplicationManager.getApplication().invokeAndWait { pasteHandler.paste() }
            assertEquals(beforeDisable, reads.get())
        } finally {
            blocked.get()?.countDown()
            settings.enableChatFileDrop = wasEnabled
        }
    }

    @Test
    fun clipboardScriptsRejectChangedDestinationAndRequestNativeFallback() {
        val browser =
            open(
                origins[0],
                OpenCodeServerProtocol.buildServerSessionUrl(origins[0], nativeSession),
            )
        OpenCodeJcefTestHelper.awaitCondition("clipboard script composer") {
            evaluate(browser, "!!document.querySelector('main [contenteditable=true]')") == "true"
        }
        val capture =
            OpenCodeSolidFrontend.clipboard.buildCaptureClipboardPasteScript("clipboard", true)!!
        val dispatch =
            OpenCodeSolidFrontend.clipboard.buildClipboardPasteScript(
                emptyList(),
                "must not reach the composer",
                emptyList(),
                "clipboard",
                "window.__pasteResult = result",
                true,
            )!!
        evaluate(browser, "document.querySelector('main [contenteditable=true]').focus()")
        browser.cefBrowser.executeJavaScript(capture, origins[0], 0)
        // JCEF script delivery and a DevTools evaluation use different channels. Wait for
        // the intended destination to be captured before changing focus.
        OpenCodeJcefTestHelper.awaitCondition("captured the focused composer") {
            evaluate(
                browser,
                "document.activeElement.isContentEditable && " +
                    "window.__opencodeIntellijPasteTargets?.get('clipboard')?.target === document.activeElement",
            ) == "true"
        }
        evaluate(browser, "document.activeElement.blur()")
        browser.cefBrowser.executeJavaScript(dispatch, origins[0], 0)
        OpenCodeJcefTestHelper.awaitCondition("stale destination rejected") {
            evaluate(browser, "window.__pasteResult") == "stale"
        }
        assertEquals(
            "",
            evaluate(browser, "document.querySelector('main [contenteditable=true]').textContent"),
        )

        // Starting on a non-editable target requests native handling instead of finding an
        // unrelated composer. A stale destination above must never request that fallback.
        browser.cefBrowser.executeJavaScript(capture, origins[0], 0)
        browser.cefBrowser.executeJavaScript(dispatch, origins[0], 0)
        OpenCodeJcefTestHelper.awaitCondition("unsupported target native fallback") {
            evaluate(browser, "window.__pasteResult") == "native"
        }
        assertEquals(
            "",
            evaluate(browser, "document.querySelector('main [contenteditable=true]').textContent"),
        )
    }

    @Test
    fun editorTransfersKeepRealComposerDraftAndCallbacksWithoutReload() {
        ApplicationManager.getApplication()
            .replaceService(
                OpenCodeSettingsState::class.java,
                OpenCodeSettingsState().apply { useSharedService = false },
                disposable.disposable,
            )
        lateinit var query: OpenCodeJsQuery
        lateinit var chatQuery: OpenCodeJsQuery
        lateinit var chat: OpenCodeChatInputService
        val callbacks = AtomicInteger()
        val browser =
            open(
                origins[0],
                OpenCodeServerProtocol.buildServerSessionUrl(origins[0], nativeSession),
                onBrowserCreated = {
                    query = OpenCodeJsQuery.create(it)
                    assertTrue(query.isAvailable)
                    query.addHandler {
                        callbacks.incrementAndGet()
                        null
                    }
                    chatQuery = OpenCodeJsQuery.create(it)
                    assertTrue(chatQuery.isAvailable)
                    chatQuery.addHandler { reply ->
                        val fields = reply.split('\n')
                        chat.acknowledge(fields[0], fields.getOrNull(1) == "1")
                        null
                    }
                },
            )
        OpenCodeJcefTestHelper.awaitCondition("real composer") {
            evaluate(browser, "!!document.querySelector('main [contenteditable=true]')") == "true"
        }
        evaluate(
            browser,
            """(() => {
          const input = document.querySelector('main [contenteditable=true]');
          input.focus(); document.execCommand('insertText', false, 'unsent editor transfer draft');
          window.__transferMarker = 'same document';
          return input.textContent;
        })()""",
        )
        val loads = AtomicInteger()
        browser.jbCefClient.addLoadHandler(
            object : CefLoadHandlerAdapter() {
                override fun onLoadStart(
                    b: CefBrowser?,
                    frame: CefFrame?,
                    type: CefRequest.TransitionType?,
                ) {
                    if (frame?.isMain == true) loads.incrementAndGet()
                }
            },
            browser.cefBrowser,
        )
        val project =
            requireNotNull(
                ProjectManagerEx.getInstanceEx()
                    .newProject(
                        Path.of(workspace),
                        OpenProjectTask.build().withProjectName("Live editor transfer"),
                    ),
            )
        chat = OpenCodeChatInputService.getInstance(project)
        // EditorWindow.closeFile has different selection semantics for closed projects.
        // Open the test project, but skip unrelated installed-IDE startup activities.
        project.putUserData(ProjectImpl.RUN_START_UP_ACTIVITIES, false)
        TrustedProjects.setProjectTrusted(project, true)
        ProjectManagerEx.getInstanceEx()
            .openProject(Path.of(workspace), OpenProjectTask.build().withProject(project))
        Disposer.register(disposable.disposable) {
            ProjectManagerEx.getInstanceEx().forceCloseProject(project)
        }
        lateinit var controller: OpenCodePanelController
        lateinit var source: JFrame
        lateinit var destination: JFrame
        ApplicationManager.getApplication().invokeAndWait {
            // Use the real manager as FileEditorManagerTestCase does.
            val editors =
                FileEditorManagerImpl(
                    project,
                    (project as ComponentManagerEx)
                        .getCoroutineScope()
                        .childScope("Live editor transfer"),
                )
            project.replaceService(FileEditorManager::class.java, editors, disposable.disposable)
            Disposer.register(disposable.disposable, editors)
            controller =
                OpenCodePanelController(project) {
                    object : OpenCodePanel {
                        override fun restartServer(expected: OpenCodeServerBackend?) = Unit

                        override val component = browser.component
                        override val preferredFocus = browser.component

                        override fun prepareBrowserForReplacement() =
                            createOpenCodeBrowserBeforeReplacement(browser)

                        override fun checkAndLoadContent() = Unit // Already on the real session.

                        override fun dispatchChatBatch(
                            delivery: OpenCodeChatInputService.Delivery,
                        ): Boolean {
                            val script =
                                OpenCodeSolidFrontend.clipboard.buildDispatchDroppedFilesScript(
                                    emptyList(),
                                    textPlain = listOf(delivery.batch.text),
                                    enabled = true,
                                    batchId = delivery.attemptID,
                                    resultCallback =
                                        chatQuery.inject(
                                            "batchId + '\\n' + (accepted ? '1' : '0')",
                                        ),
                                )!!
                            browser.cefBrowser.executeJavaScript(script, origins[0], 0)
                            return true
                        }

                        override fun sendDirectPrompt(
                            request: OpenCodeDirectPromptRequest,
                        ): Boolean = false

                        override fun onHostChanged() {
                            browser.cefBrowser.notifyScreenInfoChanged()
                        }

                        override fun dispose() = Unit // The test's disposable owns this browser.
                    }
                }
            Disposer.register(disposable.disposable, controller)
            controller.ensurePanel()
            source =
                JFrame("OpenCode tool window host").apply {
                    setSize(700, 600)
                    add(controller.toolWindowComponent)
                    isVisible = true
                }
            Disposer.register(disposable.disposable) { source.dispose() }
            destination =
                JFrame("OpenCode native editor host").apply {
                    setSize(800, 600)
                    setLocation(710, 0)
                    glassPane = IdeGlassPaneImpl(rootPane)
                    add(editors.component)
                    isVisible = true
                }
            Disposer.register(disposable.disposable) { destination.dispose() }
        }
        try {
            repeat(3) { transfer ->
                ApplicationManager.getApplication().invokeAndWait {
                    controller.moveToEditor()
                    val file = requireNotNull(controller.editorFile)
                    val editors = FileEditorManager.getInstance(project)
                    assertTrue(editors.isFileOpen(file))
                    assertSame(destination, SwingUtilities.getWindowAncestor(controller.component))
                    assertTrue(chat.activatePanel())
                    assertSame(file, controller.editorFile)
                }
                assertEquals(
                    "unsent editor transfer draft",
                    evaluate(
                        browser,
                        "document.querySelector('main [contenteditable=true]').textContent",
                    ),
                )
                assertEquals("same document", evaluate(browser, "window.__transferMarker"))
                browser.cefBrowser.executeJavaScript(
                    query.inject("'alive'")!!,
                    browser.cefBrowser.url,
                    0,
                )
                OpenCodeJcefTestHelper.awaitCondition("callback after editor transfer") {
                    callbacks.get() > transfer
                }
                ApplicationManager.getApplication().invokeAndWait {
                    controller.moveToToolWindow()
                    assertSame(source, SwingUtilities.getWindowAncestor(controller.component))
                }
            }
            ApplicationManager.getApplication().invokeAndWait {
                controller.moveToEditor()
                assertTrue(chat.send(listOf(" context from IDE")))
                assertTrue(chat.activatePanel())
                assertTrue(controller.isInEditor)
            }
            OpenCodeJcefTestHelper.awaitCondition("IDE input acknowledged in editor") {
                chat.queuedCount() == 0
            }
            val deliveredDraft =
                evaluate(
                    browser,
                    "document.querySelector('main [contenteditable=true]').textContent",
                )
            assertTrue(deliveredDraft.contains("unsent editor transfer draft"))
            assertTrue(deliveredDraft.contains("context from IDE"))
            ApplicationManager.getApplication().invokeAndWait {
                FileEditorManager.getInstance(project)
                    .closeFile(requireNotNull(controller.editorFile))
            }
            ApplicationManager.getApplication().invokeAndWait {
                assertFalse(controller.isInEditor)
                assertSame(controller.toolWindowComponent, controller.component.parent)
            }
            assertEquals(0, loads.get())
            assertEquals(
                deliveredDraft,
                evaluate(
                    browser,
                    "document.querySelector('main [contenteditable=true]').textContent",
                ),
            )
        } finally {
            ApplicationManager.getApplication().invokeAndWait { controller.moveToToolWindow() }
        }
    }

    @Test
    fun firstDocumentDeliversRendererHeartbeatsWithoutReload() {
        var previous: Disposable? = null
        val detachedBeforeClose = AtomicInteger()
        repeat(3) { index ->
            // Test first-document callbacks independently of 1.x stalls after an old page
            // disconnects.
            val origin = origins.getOrElse(index) { startServer(executable, "heartbeat-$index") }
            val parent = Disposer.newDisposable("heartbeat browser $index")
            Disposer.register(disposable.disposable, parent)
            val beats = List(10) { AtomicInteger() }
            lateinit var heartbeats: List<String>
            val browser =
                open(
                    origin,
                    "$origin/",
                    parent,
                    spareQueryChannels = 0,
                    onBrowserCreated = { next ->
                        val queries = mutableListOf<OpenCodeJsQuery>()
                        // Children run in reverse registration order, before browser.dispose().
                        Disposer.register(next) {
                            if (!next.isDisposed && queries.none { it.isAvailable }) {
                                detachedBeforeClose.incrementAndGet()
                            }
                        }
                        // Register all ten channels before Chromium creation, while the sibling
                        // lives.
                        heartbeats = beats.map { count ->
                            val query = OpenCodeJsQuery.create(next)
                            queries.add(query)
                            assertTrue(query.isAvailable)
                            query.addHandler {
                                count.incrementAndGet()
                                null
                            }
                            query.inject("visibility")!!
                        }
                    },
                    beforeLoad =
                        previous?.let { old ->
                            { SwingUtilities.invokeAndWait { Disposer.dispose(old) } }
                        },
                )
            assertEquals(
                "Detach the previous browser's routers before close",
                index,
                detachedBeforeClose.get(),
            )
            val heartbeat =
                OpenCodeBrowserSnippets.buildRendererHeartbeatScript(
                    true,
                    heartbeats.joinToString(";"),
                )!!
            browser.cefBrowser.executeJavaScript(heartbeat, origin, 0)
            OpenCodeJcefTestHelper.awaitCondition(
                "all first-document heartbeat channels $index",
                20,
            ) {
                beats.all { it.get() >= 2 }
            }
            assertEquals(
                "true",
                evaluate(browser, "window.__opencodeIntellijRendererHeartbeatInstalled === true"),
            )
            previous = parent
        }
    }

    @Test
    fun panelInjectionLifecycleDeliversHeartbeatsAndRemovesDisabledPatches() {
        val origin = origins[0]
        val connection =
            OpenCodeServerProtocol.probeServerConnection(
                OpenCodeServerConnection(
                    origin,
                    "probe-only",
                    null,
                    OpenCodeWireProtocol.UNKNOWN,
                    0,
                    0,
                ),
            )
        val protocol = connection.wireProtocol
        if (protocol == OpenCodeWireProtocol.V2_CLI) {
            assertEquals(workspace, connection.locationDirectory)
        }
        val settings = OpenCodeSettingsState()
        ApplicationManager.getApplication()
            .replaceService(OpenCodeSettingsState::class.java, settings, disposable.disposable)
        val backend = browserBackend(connection)
        val page = OpenCodePageLifecycle()
        val beats = AtomicInteger()
        lateinit var browser: JBCefBrowser
        lateinit var injections: OpenCodePanelInjections
        lateinit var alarm: Alarm
        lateinit var created: CompletableFuture<Unit>
        SwingUtilities.invokeAndWait {
            browser = OpenCodeJcefTestHelper.createBrowser(disposable.disposable)
            alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, disposable.disposable)
            val queries =
                listOf(
                        OpenCodeUiSetting.FILE_LINK_NAVIGATION,
                        OpenCodeUiSetting.EXTERNAL_LINK_NAVIGATION,
                        OpenCodeUiSetting.CODE_NAVIGATION,
                        OpenCodeUiSetting.DIFF_NAVIGATION,
                        OpenCodeUiSetting.BROWSER_CURSOR_MIRROR,
                        OpenCodeUiSetting.CHUNK_LOAD_RECOVERY,
                        OpenCodeUiSetting.RENDERER_WATCHDOG,
                    )
                    .associateWith { setting ->
                        OpenCodeJsQuery.create(browser).also { query ->
                            assertTrue(query.isAvailable)
                            query.addHandler {
                                if (setting == OpenCodeUiSetting.RENDERER_WATCHDOG)
                                    beats.incrementAndGet()
                                null
                            }
                        }
                    }
            injections =
                OpenCodePanelInjections(
                    browser,
                    backend,
                    page,
                    OpenCodeBrowserScriptScheduler(
                        ProjectManager.getInstance().defaultProject,
                        browser,
                        alarm,
                    ),
                    { workspace },
                    queries::getValue,
                    {},
                    reloadPage = {
                        page.invalidatePendingLoad()
                        page.begin(browser.cefBrowser.url)
                        browser.cefBrowser.reload()
                    },
                )
            created = createOpenCodeBrowserBeforeReplacement(browser)
        }
        created.get(15, TimeUnit.SECONDS)
        browser.jbCefClient.addRequestHandler(
            OpenCodeJcefAuthHandler(
                origin,
                "Basic b3BlbmNvZGU6cHJvYmUtb25seQ==",
                password = "probe-only",
            ),
            browser.cefBrowser,
        )
        browser.jbCefClient.addLoadHandler(
            object : CefLoadHandlerAdapter() {
                override fun onLoadStart(
                    cef: CefBrowser?,
                    frame: CefFrame?,
                    transition: CefRequest.TransitionType?,
                ) {
                    if (frame?.isMain != true || !frame.url.startsWith(origin)) return
                    page.documentStarted()
                    alarm.cancelAllRequests()
                    injections.resetScheduled()
                    injections.earlyInjectedFeatures.forEach(injections::injectEarlyFeature)
                }

                override fun onLoadEnd(cef: CefBrowser?, frame: CefFrame?, status: Int) {
                    if (
                        frame?.isMain != true ||
                            !frame.url.startsWith(origin) ||
                            status !in 200..299
                    )
                        return
                    val revision = page.documentRevision
                    ApplicationManager.getApplication().invokeLater {
                        if (!page.visible(revision)) return@invokeLater
                        injections.injectedFeatures.forEach(injections::scheduleFeatureScript)
                    }
                }
            },
            browser.cefBrowser,
        )
        SwingUtilities.invokeAndWait {
            OpenCodeJcefTestHelper.show(browser, "Panel injection lifecycle", disposable.disposable)
        }
        val documentStart = OpenCodeDocumentStartInjector(browser)
        val darkQuery = "matchMedia('(prefers-color-scheme: dark)').matches"
        val source = injections.documentStartScript(origin) + "\nwindow.__initialDark = $darkQuery;"
        assertTrue(documentStart.installAndWait(source, 20_000))
        val systemDark = evaluate(browser, darkQuery).toBooleanStrict()
        assertTrue(documentStart.setColorScheme(!systemDark).get(5, TimeUnit.SECONDS))
        OpenCodeJcefTestHelper.invokeAndWaitForLoad(browser, "$origin/") {
            page.begin("$origin/")
            browser.loadURL("$origin/")
        }
        OpenCodeJcefTestHelper.awaitCondition("panel first-document heartbeats", 20) {
            beats.get() >= 2
        }
        assertTrue(page.loadSucceeded)
        val layoutCheck =
            if (protocol == OpenCodeWireProtocol.V2_CLI) {
                "getComputedStyle(document.documentElement).getPropertyValue('--container-session').trim() === '100%' && matchMedia('(min-width: 768px)') instanceof MediaQueryList"
            } else {
                "!window.matchMedia('(min-width: 768px)').matches"
            }
        assertEquals("true", evaluate(browser, layoutCheck))
        assertEquals("true", evaluate(browser, "!!window.__ocwpDraftActivity"))
        assertEquals((!systemDark).toString(), evaluate(browser, "window.__initialDark"))
        assertEquals(
            "true",
            evaluate(
                browser,
                "matchMedia('(prefers-color-scheme: dark)') instanceof MediaQueryList",
            ),
        )
        val themeRevision = page.documentRevision
        val systemScheme = if (systemDark) "dark" else "light"
        val overriddenScheme = if (systemDark) "light" else "dark"
        fun awaitScheme(scheme: String) {
            OpenCodeJcefTestHelper.awaitCondition("OpenCode's System color scheme: $scheme") {
                evaluate(browser, "document.documentElement.dataset.colorScheme") == scheme
            }
        }
        awaitScheme(overriddenScheme)
        assertTrue(documentStart.setColorScheme(systemDark).get(5, TimeUnit.SECONDS))
        awaitScheme(systemScheme)
        assertTrue(documentStart.setColorScheme(!systemDark).get(5, TimeUnit.SECONDS))
        awaitScheme(overriddenScheme)
        assertTrue(documentStart.setColorScheme(null).get(5, TimeUnit.SECONDS))
        awaitScheme(systemScheme)
        assertEquals(
            "Theme changes must not reload the document",
            themeRevision,
            page.documentRevision,
        )
        if (protocol == OpenCodeWireProtocol.V2_CLI) {
            assertEquals(
                "true",
                evaluate(browser, "window.__opencodeIntellijHidePromotionalTipsInstalled === true"),
            )
            settings.hidePromotionalTips = false
        }
        settings.enableChatFileDrop = false
        val disabled = injections.documentStartScript(origin)
        assertFalse(disabled.contains("__ocwpDraftActivity"))
        assertFalse(disabled.contains("__opencodeIntellijHidePromotionalTipsInstalled"))
        assertTrue(documentStart.installAndWait(disabled, 20_000))
        OpenCodeJcefTestHelper.invokeAndWaitForLoad(browser, "$origin/") {
            page.invalidatePendingLoad()
            page.begin("$origin/")
            browser.cefBrowser.reload()
        }
        assertEquals("false", evaluate(browser, "!!window.__ocwpDraftActivity"))
        if (protocol == OpenCodeWireProtocol.V2_CLI) {
            assertEquals(
                "false",
                evaluate(browser, "window.__opencodeIntellijHidePromotionalTipsInstalled === true"),
            )
        }
        OpenCodeJcefTestHelper.invokeAndWaitForLoad(browser, "$origin/") {
            settings.recoverStalledRenderer = false
            injections.applyFeature(injections.rendererHeartbeatFeature, false)
        }
        assertEquals(
            "false",
            evaluate(browser, "window.__opencodeIntellijRendererHeartbeatInstalled === true"),
        )
        val revision = page.documentRevision
        val count = beats.get()
        SwingUtilities.invokeAndWait {
            settings.recoverStalledRenderer = true
            injections.applyFeature(injections.rendererHeartbeatFeature, true)
        }
        OpenCodeJcefTestHelper.awaitCondition("re-enabled heartbeat") { beats.get() > count }
        assertEquals("Enable injects in place", revision, page.documentRevision)
    }

    @Test
    fun realSandboxShutdownKeepsChromiumAndNativeReplacementAlive() {
        assumeTrue(
            "Opt in to disposable sandbox creation with -PsbxJcef",
            System.getProperty("openCode.sbxJcefTests") == "true",
        )
        val sbx = OpenCodeServerProtocol.detectExecutablePath("sbx")
        assumeTrue("Install sbx to run the sandbox test", sbx != null)
        val name = "ocwp-jcef-probe-${java.util.UUID.randomUUID().toString().take(8)}"
        val cwd = Path.of(workspace)
        fun run(command: List<String>): String {
            val result = SbxProcessRunner.run(command, emptyMap(), 120_000, cwd)
            assertEquals("Sandbox probe command failed: ${result.output}", 0, result.exitCode)
            return result.output
        }
        run(SbxCli.buildCreateCommand(sbx!!, name, workspace))
        val sandboxId =
            SbxCli.parseLsJson(run(SbxCli.buildLsCommand(sbx))).single { it.name == name }.id
        try {
            val nativeParent = Disposer.newDisposable("native before sandbox")
            Disposer.register(disposable.disposable, nativeParent)
            val native = open(origins[0], origins[0] + "/", nativeParent)
            assertEquals("2", evaluate(native, "1 + 1"))
            OpenCodeProcessTerminator().destroy(servers[0])

            val serve =
                ProcessBuilder(SbxCli.buildExecServeCommand(sbx, name, workspace))
                    .directory(cwd.toFile())
                    .redirectErrorStream(true)
                    .redirectOutput(temp.newFile("sbx-serve.log"))
                    .apply { environment()["OPENCODE_SERVER_PASSWORD"] = "probe-only" }
                    .start()
            servers += serve
            var sandboxUrl: String? = null
            OpenCodeJcefTestHelper.awaitCondition("real sandbox health", 120) {
                assertTrue("Sandbox serve exited", serve.isAlive)
                sandboxUrl =
                    SbxCli.publishedHostPorts(
                            SbxCli.parsePortsJson(run(SbxCli.buildPortsCommand(sbx, name))),
                        )
                        .map(OpenCodeServerProtocol::publishedSandboxUrl)
                        .firstOrNull {
                            OpenCodeServerProtocol.checkServerResponding(
                                it,
                                OpenCodeServerProtocol.buildBasicAuthHeader("probe-only"),
                            )
                        }
                sandboxUrl != null
            }
            val sandboxParent = Disposer.newDisposable("real sandbox browser")
            Disposer.register(disposable.disposable, sandboxParent)
            val browser =
                open(sandboxUrl!!, sandboxUrl!! + "/", sandboxParent) {
                    SwingUtilities.invokeAndWait { Disposer.dispose(nativeParent) }
                }
            assertEquals("2", evaluate(browser, "1 + 1"))
            OpenCodeServerProtocol.disposeServer(
                sandboxUrl!!,
                OpenCodeServerProtocol.buildBasicAuthHeader("probe-only"),
            )
            assertEquals("JCEF after API disposal", "2", evaluate(browser, "1 + 1"))
            val killed =
                SbxProcessRunner.run(SbxCli.buildRemotePkillCommand(sbx, name), emptyMap(), 15_000)
            assertTrue("Remote pkill failed", killed.exitCode in 0..1)
            assertEquals("JCEF after remote serve stop", "2", evaluate(browser, "1 + 1"))
            run(SbxCli.buildStopCommand(sbx, name))
            assertEquals("JCEF after VM stop", "2", evaluate(browser, "1 + 1"))
            OpenCodeProcessTerminator().destroy(serve)
            assertEquals("JCEF after foreground client cleanup", "2", evaluate(browser, "1 + 1"))
            val returnedOrigin =
                startServer(OpenCodeServerProtocol.detectExecutablePath()!!, "returned-native")
            val returned =
                open(returnedOrigin, returnedOrigin + "/") {
                    SwingUtilities.invokeAndWait { Disposer.dispose(sandboxParent) }
                }
            OpenCodeJcefTestHelper.awaitCondition("native home after real SBX stop", 30) {
                evaluate(returned, "!!document.querySelector('main [role=region]')") == "true"
            }
        } finally {
            val owned =
                SbxCli.parseLsJson(run(SbxCli.buildLsCommand(sbx))).any {
                    it.name == name && it.id == sandboxId
                }
            if (owned) run(SbxCli.buildRmForceCommand(sbx, name))
        }
    }

    private fun open(
        origin: String,
        url: String,
        parent: Disposable = disposable.disposable,
        onBrowserCreated: (JBCefBrowser) -> Unit = {},
        spareQueryChannels: Int = 9,
        beforeLoad: (() -> Unit)? = null,
    ): JBCefBrowser {
        lateinit var browser: JBCefBrowser
        SwingUtilities.invokeAndWait {
            browser = OpenCodeJcefTestHelper.createBrowser(parent)
            onBrowserCreated(browser)
            repeat(spareQueryChannels) {
                assertTrue(
                    "JCEF query channel creation",
                    OpenCodeJsQuery.create(browser).isAvailable,
                )
            }
        }
        browser.jbCefClient.addRequestHandler(
            OpenCodeJcefAuthHandler(
                origin,
                "Basic b3BlbmNvZGU6cHJvYmUtb25seQ==",
                password = "probe-only",
            ),
            browser.cefBrowser,
        )
        val seed = OpenCodeSolidFrontend.storage.buildOpenProjectScript(workspace, origin)!!
        val loaded = CountDownLatch(1)
        browser.jbCefClient.addLoadHandler(
            object : CefLoadHandlerAdapter() {
                override fun onLoadStart(
                    cefBrowser: CefBrowser?,
                    frame: CefFrame?,
                    transitionType: CefRequest.TransitionType?,
                ) {
                    if (frame?.isMain == true && frame.url.startsWith(origin))
                        cefBrowser?.executeJavaScript(seed, origin, 0)
                }

                override fun onLoadEnd(
                    cefBrowser: CefBrowser?,
                    frame: CefFrame?,
                    httpStatusCode: Int,
                ) {
                    if (
                        frame?.isMain == true &&
                            frame.url.startsWith(origin) &&
                            isSuccessfulOpenCodeDocumentLoad(httpStatusCode)
                    ) {
                        loaded.countDown()
                    }
                }
            },
            browser.cefBrowser,
        )
        val title = "Real OpenCode runtime switch"
        if (beforeLoad == null) {
            // The first browser needs the normal attached-component path and the cold CEF budget.
            OpenCodeJcefTestHelper.showAndWaitForBrowser(browser, title, parent)
        } else {
            // Exercise the production readiness barrier while the predecessor is still alive.
            lateinit var created: CompletableFuture<Unit>
            SwingUtilities.invokeAndWait {
                created = createOpenCodeBrowserBeforeReplacement(browser)
            }
            created.get(15, TimeUnit.SECONDS)
            beforeLoad()
            SwingUtilities.invokeAndWait { OpenCodeJcefTestHelper.show(browser, title, parent) }
        }
        OpenCodeDocumentStartInjector(browser).installAndWait(seed, 2_000)
        OpenCodeJcefTestHelper.invokeAndWaitForLatch(loaded, "live OpenCode document at $url") {
            browser.loadURL(url)
        }
        return browser
    }

    private fun evaluate(browser: JBCefBrowser, expression: String) =
        OpenCodeJcefTestHelper.evaluateString(browser, expression)
}
