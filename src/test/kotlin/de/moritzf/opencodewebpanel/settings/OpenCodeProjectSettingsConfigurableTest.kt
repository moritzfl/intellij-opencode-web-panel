package de.moritzf.opencodewebpanel.settings

import com.intellij.ide.trustedProjects.TrustedProjectsLocator
import com.intellij.mock.MockProject
import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUiKind
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.fileChooser.FileChooserFactory
import com.intellij.openapi.fileChooser.PathChooserDialog
import com.intellij.openapi.fileChooser.impl.FileChooserFactoryImpl
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.replaceService
import com.intellij.ui.UiInterceptors
import com.intellij.ui.components.JBLabel
import com.intellij.ui.table.TableView
import com.intellij.util.ui.UIUtil
import de.moritzf.opencodewebpanel.configuration.OpenCodeCommandOrigin
import de.moritzf.opencodewebpanel.configuration.OpenCodeCommandShell
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.OpenCodePortMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.configuration.approval
import de.moritzf.opencodewebpanel.features.ApprovedCustomCommand
import de.moritzf.opencodewebpanel.features.OpenCodeRunCustomCommandDialog
import de.moritzf.opencodewebpanel.features.openCodeDraftWorkspace
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupStatus
import de.moritzf.opencodewebpanel.server.OpenCodeCommandTestServer
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEventListener
import de.moritzf.opencodewebpanel.server.OpenCodeProjectRuntime
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleListener
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommand
import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxExtraMount
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.server.SbxOpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.SbxOpenCodeVersion
import de.moritzf.opencodewebpanel.server.SbxSandboxRecord
import de.moritzf.opencodewebpanel.server.SbxSandboxRecordStore
import de.moritzf.opencodewebpanel.server.SharedOpenCodeServerManager
import de.moritzf.opencodewebpanel.server.editPreservingStamp
import de.moritzf.opencodewebpanel.server.writeStampedSpec
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeResetSandboxAction
import de.moritzf.opencodewebpanel.toolWindow.OpenCodeUpgradeSandboxBinaryAction
import java.awt.Component
import java.awt.KeyboardFocusManager
import java.awt.event.ActionEvent
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.AbstractButton
import javax.swing.JComponent
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.KeyStroke
import javax.swing.SwingUtilities
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeProjectSettingsConfigurableTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()

    private val appSettings = OpenCodeSettingsState().apply { useSharedService = false }
    private val projectSettings =
        OpenCodeProjectSettingsState().apply { portImportedFromApplication = true }
    private val registry = OpenCodeServerBackendRegistry()
    @Volatile private var commandServer: OpenCodeCommandTestServer? = null
    private lateinit var project: MockProject
    private lateinit var configurable: OpenCodeProjectSettingsConfigurable
    private var restarts = 0

    @Before
    fun setUp() {
        val app = ApplicationManager.getApplication()
        // MockProject has no Gradle or Maven services for the IDE's project root locators.
        ExtensionTestUtil.maskExtensions(
            TrustedProjectsLocator.EP_NAME,
            emptyList(),
            disposable.disposable,
        )
        app.replaceService(OpenCodeSettingsState::class.java, appSettings, disposable.disposable)
        app.replaceService(
            OpenCodeCustomCommandApprovalStore::class.java,
            OpenCodeCustomCommandApprovalStore(),
            disposable.disposable,
        )
        app.replaceService(
            OpenCodeServerBackendRegistry::class.java,
            registry,
            disposable.disposable,
        )
        app.replaceService(
            SbxSandboxRecordStore::class.java,
            SbxSandboxRecordStore(),
            disposable.disposable,
        )
        project =
            object : MockProject(null, disposable.disposable) {
                override fun getBasePath(): String = temp.root.toPath().toRealPath().toString()
            }
        project.registerService(OpenCodeProjectSettingsState::class.java, projectSettings)
        val runtime =
            OpenCodeProjectRuntime(project, { checkNotNull(commandServer).global }) {
                commandServer?.backend ?: registry.backendFor(project)
            }
        project.registerService(OpenCodeProjectRuntime::class.java, runtime)
        runtime.bindPanelRestart(disposable.disposable) {
            restarts++
            true
        }
        SwingUtilities.invokeAndWait {
            configurable = OpenCodeProjectSettingsConfigurable(project)
            configurable.reset()
        }
    }

    @After
    fun tearDown() {
        if (::configurable.isInitialized)
            SwingUtilities.invokeAndWait { configurable.disposeUIResources() }
        registry.dispose()
    }

    // Apply returns before the old backend has stopped and the saved target has been rechecked.
    // Finish that transition before the next edit or teardown of the project and its files.
    private fun awaitRestart(count: Int) {
        PlatformTestUtil.waitWithEventsDispatching(
            "Missing OpenCode restart #$count",
            { restarts == count },
            5,
        )
    }

    @Test
    fun commandReviewAndRevocationStaySeparateAtNarrowWidths() {
        val directory = temp.root.toPath().toRealPath().toString()
        val name = "a".repeat(OpenCodeCustomCommandSource.MAX_NAME_CHARS)
        val commands = Files.createDirectories(Path.of(directory).resolve(".opencode/commands"))
        Files.writeString(commands.resolve("$name.md"), "Review the changes")
        val command = OpenCodeCustomCommandSource.read(directory, name)!!
        OpenCodeCustomCommandApprovalStore.getInstance().approve(command.approval(directory)!!)
        ApplicationManager.getApplication().invokeAndWait {
            val panel = configurable.createComponent()
            val ui = awaitCommands()
            assertTrue(ui.review.isVisible && ui.revoke.isVisible)
            assertTrue(ui.status.detail.text.contains("/$name"))
            for (width in listOf(820, 550)) {
                panel.setSize(width, panel.preferredSize.height)
                // Button labels change with approval state; measure after a settled pass.
                layoutTree(panel)
                layoutTree(panel)
                val review =
                    SwingUtilities.convertRectangle(ui.review.parent, ui.review.bounds, panel)
                val revoke =
                    SwingUtilities.convertRectangle(ui.revoke.parent, ui.revoke.bounds, panel)
                assertTrue(ui.names.width > 0 && review.width > 0 && revoke.width > 0)
                assertFalse(review.intersects(revoke))
                assertTrue(revoke.maxX <= width)
            }
        }
    }

    private fun layoutTree(component: java.awt.Container) {
        component.doLayout()
        component.components
            .filterIsInstance<java.awt.Container>()
            .filter { it.isVisible }
            .forEach(::layoutTree)
    }

    @Test
    fun expandedSandboxFormDoesNotGrowOnRepeatedLayout() {
        SwingUtilities.invokeAndWait {
            val panel = configurable.createComponent()
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            field<com.intellij.ui.dsl.builder.CollapsibleRow>("resourcesGroup").expanded = true
            configurable.isModified()
            val viewport = javax.swing.JViewport().apply { view = panel }
            for (width in listOf(940, 760, 600)) {
                viewport.setSize(width, 600)
                val widths =
                    List(12) {
                        layoutTree(viewport)
                        panel.width
                    }
                assertEquals("Viewport $width: $widths", 1, widths.distinct().size)
                if (width >= 760) assertEquals(width, panel.width)
                assertTrue(field<JComponent>("setupChecklistLabel").width > 0)
            }
        }
    }

    @Test
    fun customCommandConfirmationDialogIsModal() {
        SwingUtilities.invokeAndWait {
            val command =
                ApprovedCustomCommand(
                    OpenCodeCustomCommandApproval("b".repeat(64), "review", "a".repeat(64)),
                    "editor",
                    OpenCodeCommandOrigin(Path.of("review.md"), false),
                )
            val text = "val a = 1\n\tval b = 2\n\n// third line\n"
            val dialog = OpenCodeRunCustomCommandDialog(project, listOf(command), text)
            try {
                assertTrue(dialog.isModal)
                assertEquals(text, dialog.arguments())
                assertEquals(command, dialog.selected())
                val field = dialog.preferredFocusedComponent as javax.swing.JTextArea
                assertEquals("Arguments", field.accessibleContext.accessibleName)
                // Tab should reach shell consent or Run without modifying the reviewed arguments.
                assertTrue(
                    KeyStroke.getKeyStroke("TAB") in
                        field.getFocusTraversalKeys(KeyboardFocusManager.FORWARD_TRAVERSAL_KEYS),
                )
                assertTrue(
                    KeyStroke.getKeyStroke("shift TAB") in
                        field.getFocusTraversalKeys(KeyboardFocusManager.BACKWARD_TRAVERSAL_KEYS),
                )
                field.append("next line\nfinal line")
                assertEquals(text + "next line\nfinal line", dialog.arguments())
            } finally {
                dialog.disposeIfNeeded()
            }
        }
    }

    @Test
    fun runRequiresFreshShellConsentAfterChangingTheCommandOrArguments() {
        SwingUtilities.invokeAndWait {
            fun command(name: String, template: String) =
                ApprovedCustomCommand(
                    OpenCodeCustomCommandApproval("b".repeat(64), name, "a".repeat(64)),
                    "tools",
                    OpenCodeCommandOrigin(Path.of("$name.md"), false),
                    OpenCodeCommandShell.inspect(template),
                )
            val dialog =
                OpenCodeRunCustomCommandDialog(
                    project,
                    listOf(
                        command("review", "Review \$ARGUMENTS"),
                        command("log", "Summarize !`git log`"),
                        command("history", "Summarize !`git show $1`"),
                        command("conditional", "Review !\$ARGUMENTS"),
                    ),
                    "HEAD",
                )
            try {
                val chooser = dialog.preferredFocusedComponent as javax.swing.JComboBox<*>
                val panel =
                    SwingUtilities.getAncestorOfClass(
                        com.intellij.openapi.ui.DialogPanel::class.java,
                        chooser,
                    ) as JComponent
                val allow =
                    UIUtil.findComponentsOfType(panel, javax.swing.JCheckBox::class.java).single()
                val field =
                    UIUtil.findComponentsOfType(panel, JTextArea::class.java).single {
                        it.isEditable
                    }
                assertFalse(allow.isVisible)
                assertTrue(dialog.isOKActionEnabled)
                chooser.selectedIndex = 1
                assertTrue(allow.isVisible)
                assertFalse(dialog.isOKActionEnabled)
                for (key in listOf("pressed SPACE", "released SPACE")) {
                    val action = allow.inputMap.get(javax.swing.KeyStroke.getKeyStroke(key))
                    allow.actionMap.get(action).actionPerformed(ActionEvent(allow, 0, key))
                }
                assertTrue(dialog.isOKActionEnabled)
                assertTrue(dialog.shellConfirmed())
                chooser.selectedIndex = 2
                assertFalse(dialog.shellConfirmed())
                assertFalse(dialog.isOKActionEnabled)
                allow.doClick()
                field.append("~1")
                assertFalse(dialog.isOKActionEnabled)
                assertFalse(dialog.shellConfirmed())
                allow.doClick()
                assertTrue(dialog.isOKActionEnabled)
                field.text = "before !`echo example` after"
                assertFalse(dialog.isOKActionEnabled)
                assertFalse(dialog.shellConfirmed())
                assertFalse(allow.isVisible)
                chooser.selectedIndex = 0
                assertFalse(dialog.isOKActionEnabled)
                field.text = "safe"
                assertTrue(dialog.isOKActionEnabled)
                chooser.selectedIndex = 3
                assertFalse(allow.isVisible)
                field.text = "`git status`"
                assertTrue(allow.isVisible)
                assertFalse(dialog.isOKActionEnabled)
                field.text = "safe"
                assertTrue(dialog.isOKActionEnabled)
                assertFalse(allow.isVisible)
                field.text = "before\u0000after"
                assertFalse(dialog.isOKActionEnabled)
                field.text = "x".repeat(OpenCodeSessionCommand.MAX_ARGUMENT_CHARS + 1)
                assertFalse(dialog.isOKActionEnabled)
                field.text = ""
                assertTrue(dialog.isOKActionEnabled)
            } finally {
                dialog.disposeIfNeeded()
            }
        }
    }

    @Test
    fun longCommandNamesDoNotWidenTheRunDialog() {
        SwingUtilities.invokeAndWait {
            fun command(name: String) =
                ApprovedCustomCommand(
                    OpenCodeCustomCommandApproval("b".repeat(64), name, "a".repeat(64)),
                    "tools",
                    OpenCodeCommandOrigin(Path.of("$name.md"), false),
                )
            val short = command("review")
            val long = command("W".repeat(OpenCodeCustomCommandSource.MAX_NAME_CHARS))
            fun width(vararg commands: ApprovedCustomCommand): Int {
                val dialog = OpenCodeRunCustomCommandDialog(project, commands.toList())
                try {
                    val panel =
                        SwingUtilities.getAncestorOfClass(
                            com.intellij.openapi.ui.DialogPanel::class.java,
                            dialog.preferredFocusedComponent,
                        )
                    check(panel is JComponent)
                    val initial = panel.preferredSize
                    val width = initial.width
                    panel.size = initial
                    layoutTree(panel)
                    val chooser = dialog.preferredFocusedComponent as? javax.swing.JComboBox<*>
                    if (chooser != null) {
                        assertEquals("OpenCode command", chooser.accessibleContext.accessibleName)
                        chooser.selectedIndex = commands.lastIndex
                    }
                    val command = commands.last()
                    assertEquals(command, dialog.selected())
                    val inputs = UIUtil.findComponentsOfType(panel, JTextArea::class.java)
                    val revision = inputs.single {
                        it.accessibleContext.accessibleName == "Approved command"
                    }
                    val arguments = inputs.single {
                        it.accessibleContext.accessibleName == "Arguments"
                    }
                    val shell =
                        UIUtil.findComponentsOfType(panel, javax.swing.JCheckBox::class.java)
                            .single()
                    assertFalse(revision.isEditable)
                    assertTrue(revision.lineWrap)
                    assertTrue(
                        revision.text.contains(
                            "/${command.approval.name} · ${command.origin} · ${command.approval.fingerprint.take(12)}",
                        ),
                    )
                    for (size in listOf(width, com.intellij.util.ui.JBUI.scale(470))) {
                        repeat(3) {
                            panel.setSize(size, initial.height)
                            layoutTree(panel)
                        }
                        val last = checkNotNull(revision.modelToView2D(revision.document.length))
                        assertTrue(
                            "Clipped command at $size: $last in ${revision.bounds}",
                            last.maxY <= revision.height,
                        )
                        assertTrue(revision.width > 0 && revision.x + revision.width <= size)
                        val viewport = arguments.parent as javax.swing.JViewport
                        if (command.shell.requiresConfirmation("")) {
                            assertTrue(shell.isVisible)
                            val check =
                                SwingUtilities.convertRectangle(shell.parent, shell.bounds, panel)
                            assertTrue(
                                "Clipped checkbox: $check",
                                check.maxX <= size && check.maxY <= panel.height,
                            )
                            assertTrue(check.width >= shell.preferredSize.width)
                        }
                        assertTrue(
                            "No space for arguments: ${viewport.bounds}",
                            viewport.height >= 2 * arguments.getFontMetrics(arguments.font).height,
                        )
                    }
                    return width
                } finally {
                    dialog.disposeIfNeeded()
                }
            }
            for (policy in
                listOf(OpenCodeCommandShell.NONE, OpenCodeCommandShell.inspect("!`git log`"))) {
                val standard = width(short.copy(shell = policy))
                assertTrue("Unexpected dialog width: $standard", standard > 0)
                val command = long.copy(shell = policy)
                for (size in listOf(width(command), width(short, command))) {
                    assertTrue(
                        "Long command widened the dialog from $standard to $size",
                        size <= standard,
                    )
                }
            }
        }
    }

    @Test
    fun customCommandsReviewOnlyTheDisplayedRevisionAndDeferChangesUntilApply() {
        val root = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(root.resolve(".opencode/commands"))
        val source = "PRIVATE SOURCE $1\n\n<example>\n"
        Files.writeString(commands.resolve("review.md"), source)
        Files.writeString(commands.resolve("another.md"), "Unrelated")
        Files.writeString(commands.resolve("hidden.md"), "Hidden")
        Files.writeString(commands.resolve("hidden.ocwp.json"), """{"hidden":true}""")
        Files.writeString(commands.resolve("unused.md"), "Unused")
        Files.writeString(commands.resolve("unused.ocwp.json"), """{"contexts":[]}""")
        val store = OpenCodeCustomCommandApprovalStore.getInstance()
        val approval =
            OpenCodeCustomCommandSource.read(root.toString(), "review")!!.approval(
                root.toString(),
            )!!
        ApplicationManager.getApplication().invokeAndWait {
            val panel = configurable.createComponent()
            val ui = awaitCommands()
            assertEquals(2, ui.names.model.size)
            assertTrue(SwingUtilities.isDescendingFrom(ui.review, panel))
            assertEquals("0 of 2 approved for IDE menus", ui.status.summary.text)
            ui.names.setSelectedValue("/review", true)
            val detail = ui.status.detail.text
            assertTrue(detail.contains("/review") && detail.contains(approval.fingerprint.take(12)))
            assertTrue(detail.contains("Tools, Editor, VCS Log"))
            assertFalse(detail.contains("PRIVATE SOURCE"))
            assertFalse(ui.revoke.isVisible)
            assertFalse(configurable.isModified())
            assertEquals(source, reviewCommand(DialogWrapper.CANCEL_EXIT_CODE))
            assertFalse(configurable.isModified())
            assertEquals(source, reviewCommand())
            assertTrue(configurable.isModified())
            assertFalse(field<AbstractButton>("restartServerButton").isEnabled)
            assertTrue(field<JComponent>("actionsHintLabel").isVisible)
            assertTrue(ui.revoke.isVisible)
            assertEquals("Undo Approval", ui.revoke.text)
            ui.revoke.doClick()
            assertFalse(configurable.isModified())
            assertTrue(field<AbstractButton>("restartServerButton").isEnabled)
            assertFalse(ui.revoke.isVisible)
            assertEquals(source, reviewCommand())
            assertFalse(store.isApproved(approval))
            configurable.reset()
            awaitCommands()
            assertFalse(configurable.isModified())
            assertFalse(ui.revoke.isVisible)
            assertEquals(source, reviewCommand())
            Files.writeString(commands.resolve("new.md"), "New command")
            configurable.apply()
            awaitCommands()
            assertTrue(field<AbstractButton>("restartServerButton").isEnabled)
            assertEquals(listOf(approval), store.approvedAt(approval.locationKey))
            assertFalse(configurable.isModified())
            assertEquals("1 of 3 approved for IDE menus", ui.status.summary.text)
            assertFalse(Files.exists(root.resolve("opencode-sbx")))
            assertEquals(0, restarts)
            assertEquals("Revoke Approval", ui.revoke.text)
            ui.revoke.doClick()
            assertTrue(store.isApproved(approval))
            assertTrue(configurable.isModified())
            assertEquals("Undo Revocation", ui.revoke.text)
            ui.revoke.doClick()
            assertFalse(configurable.isModified())
            ui.revoke.doClick()
            configurable.reset()
            awaitCommands()
            assertTrue(ui.revoke.isVisible)
            Files.delete(commands.resolve("review.md"))
            ui.refresh.doClick()
            awaitCommands()
            assertFalse(ui.review.isVisible)
            assertTrue(ui.revoke.isVisible)
            ui.revoke.doClick()
            configurable.apply()
            awaitCommands()
            assertFalse(store.isApproved(approval))
            assertEquals(2, ui.names.model.size)
        }
    }

    @Test
    fun commandLinksStayInPlaceDuringReadsAndHideStaleReviewsOnRefresh() {
        val directory = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(directory.resolve(".opencode/commands"))
        val file = Files.writeString(commands.resolve("review.md"), "Review this project")
        val command = OpenCodeCustomCommandSource.read(directory.toString(), "review")!!
        val approval = command.approval(directory.toString())!!
        val store = OpenCodeCustomCommandApprovalStore.getInstance()
        store.approve(approval)
        ApplicationManager.getApplication().invokeAndWait {
            val panel = configurable.createComponent()
            val ui = awaitCommands()
            panel.setSize(550, panel.preferredSize.height)
            // Wrapping status text measures its height after the first pass assigns its width.
            layoutTree(panel)
            layoutTree(panel)
            val review = ui.review.bounds
            val revoke = ui.revoke.bounds
            assertFalse(review.isEmpty || revoke.isEmpty)
            ui.review.doClick(0)
            try {
                layoutTree(panel)
                assertTrue(ui.review.isVisible && !ui.review.isEnabled)
                assertTrue(ui.revoke.isVisible)
                assertEquals(review, ui.review.bounds)
                assertEquals(revoke, ui.revoke.bounds)
            } finally {
                // Supersede the in-flight review before its result can reach the EDT.
                Files.delete(file)
                ui.refresh.doClick(0)
            }
            assertTrue(ui.refresh.isVisible && !ui.refresh.isEnabled)
            assertFalse(ui.names.isVisible || ui.review.isVisible || ui.revoke.isVisible)
            awaitCommands()
            assertFalse(ui.review.isVisible)
            assertTrue(ui.revoke.isVisible && ui.refresh.isVisible)
            assertTrue(store.isApproved(approval))
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun offlineReviewRejectsANewHigherPriorityDefinitionBeforeApply() {
        val root = temp.root.toPath().toRealPath()
        val legacy = Files.createDirectories(root.resolve(".opencode/command/team"))
        Files.writeString(legacy.resolve("review.md"), "Review this project")
        val store = OpenCodeCustomCommandApprovalStore.getInstance()
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            val ui = awaitCommands()
            assertEquals("/team/review", ui.names.selectedValue)
            assertTrue(ui.status.detail.text.contains("Offline"))
            assertEquals("Review this project", reviewCommand())
            val commands = Files.createDirectories(root.resolve(".opencode/commands/team"))
            Files.writeString(commands.resolve("review.md"), "Review this project")
            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            awaitCommands()
            assertFalse(store.hasApprovals())
            assertEquals("Review this project", reviewCommand())
            configurable.apply()
            awaitCommands()
            val current = OpenCodeCustomCommandSource.read(root.toString(), "team/review")!!
            assertTrue(store.isApproved(current.approval(root.toString())!!))
            assertEquals(0, restarts)
            assertFalse(Files.exists(root.resolve("opencode-sbx")))
        }
    }

    @Test
    fun connectedCommandsUseTheRegistryThroughStartupAndRecheckGlobalOverridesWhenApplying() {
        val directory = temp.root.toPath().toRealPath()
        val local = directory.resolve(".opencode")
        val commands = Files.createDirectories(local.resolve("commands"))
        Files.writeString(commands.resolve("unregistered.md"), "Unregistered")
        OpenCodeCommandTestServer(directory).use { server ->
            val global = Files.createDirectories(server.global.resolve("commands/team"))
            Files.writeString(global.resolve("audit.md"), "Global revision")
            server.config =
                com.google.gson.JsonArray().apply {
                    add(server.folder(server.global))
                    add(server.document(local.resolve("opencode.jsonc"), "json", "JSON revision"))
                    add(server.folder(local))
                }
            val calls = java.util.concurrent.atomic.AtomicInteger()
            server.beforeGet = { path ->
                if (path == "/api/command") {
                    server.registry =
                        when (calls.incrementAndGet()) {
                            1 -> emptyMap()
                            2 -> mapOf("init" to "built-in")
                            else ->
                                mapOf("init" to "built-in", "team/audit" to null, "json" to null)
                        }
                }
            }
            commandServer = server
            ApplicationManager.getApplication().invokeAndWait {
                configurable.createComponent()
                val ui = awaitCommands()
                assertEquals(2, ui.names.model.size)
                assertTrue(calls.get() >= 3)
                ui.names.setSelectedValue("/team/audit", true)
                assertTrue(ui.status.detail.text.contains("Global"))
                assertFalse(ui.status.detail.text.contains("Global revision"))
                assertEquals("Global revision", reviewCommand())
                // Identical text at a different origin must still invalidate pending approval.
                Files.writeString(
                    Files.createDirectories(commands.resolve("team")).resolve("audit.md"),
                    "Global revision",
                )
                assertThrows(ConfigurationException::class.java) { configurable.apply() }
                awaitCommands()
                assertTrue(ui.status.detail.text.contains("Project"))
                assertFalse(OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals())
                ui.names.setSelectedValue("/json", true)
                val source = reviewCommand()
                assertTrue(source.contains("JSON revision"))
                assertFalse(source.contains("private configuration"))
                server.connection = server.connection.copy(generation = 2)
                assertThrows(ConfigurationException::class.java) { configurable.apply() }
                awaitCommands()
                assertFalse(OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals())
                assertEquals(source, reviewCommand())
                configurable.apply()
                awaitCommands()
                assertTrue(ui.revoke.isVisible)
                assertEquals(0, restarts)
                assertFalse(Files.exists(directory.resolve("opencode-sbx")))
            }
        }
    }

    @Test
    fun connectedCommandsRecoverMissingApprovalsAndRefreshAfterReviewAndReconnect() {
        val directory = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(directory.resolve(".opencode/commands"))
        for (name in listOf("review", "more", "third")) Files.writeString(
            commands.resolve("$name.md"),
            "Use $name",
        )
        val command = OpenCodeCustomCommandSource.read(directory.toString(), "review")!!
        OpenCodeCustomCommandApprovalStore.getInstance()
            .approve(command.approval(directory.toString())!!)
        OpenCodeCommandTestServer(directory).use { server ->
            commandServer = server
            val reads = java.util.concurrent.atomic.AtomicInteger()
            server.beforeGet = { path ->
                if (path == "/api/command") {
                    when (reads.incrementAndGet()) {
                        1 -> server.registry = mapOf("more" to null)
                        2 -> server.registry = mapOf("more" to null, "review" to null)
                    }
                }
            }
            val app = ApplicationManager.getApplication()
            app.invokeAndWait {
                configurable.createComponent()
                val ui = awaitCommands()
                PlatformTestUtil.waitWithEventsDispatching(
                    "partially loaded registry with an existing approval",
                    { ui.status.summary.text == "1 of 2 approved for IDE menus" },
                    5,
                )
                ui.names.setSelectedValue("/more", true)
                val events = app.messageBus.syncPublisher(OpenCodeGlobalEventListener.TOPIC)
                assertEquals(
                    "Use more",
                    reviewCommand(DialogWrapper.CANCEL_EXIT_CODE) {
                        server.registry = server.registry + ("third" to null)
                        events.eventReceived(
                            OpenCodeGlobalEvent(
                                directory.toString(),
                                "command.updated",
                                "id",
                                com.google.gson.JsonObject(),
                            ),
                        )
                        com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
                    },
                )
                PlatformTestUtil.waitWithEventsDispatching(
                    "command added during review",
                    { ui.names.model.size == 3 },
                    5,
                )
                assertEquals("/more", ui.names.selectedValue)
                assertFalse(ui.isModified)
                server.registry = server.registry - "third"
                events.connected(server.backendId)
                PlatformTestUtil.waitWithEventsDispatching(
                    "reconnected registry",
                    { ui.names.model.size == 2 },
                    5,
                )
                assertEquals("/more", ui.names.selectedValue)
            }
        }
    }

    @Test
    fun backgroundRefreshKeepsTheChooserAndHonorsSelectionMadeDuringTheRead() {
        val directory = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(directory.resolve(".opencode/commands"))
        for (name in listOf("first", "second", "third")) {
            Files.writeString(commands.resolve("$name.md"), "Use $name")
        }
        OpenCodeCommandTestServer(directory).use { server ->
            commandServer = server
            server.registry = mapOf("first" to null, "second" to null)
            val app = ApplicationManager.getApplication()
            app.invokeAndWait {
                configurable.createComponent()
                val ui = awaitCommands()
                val started = java.util.concurrent.CountDownLatch(1)
                val resume = java.util.concurrent.CountDownLatch(1)
                server.beforeGet = { path ->
                    if (path == "/api/config") {
                        started.countDown()
                        resume.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                }
                server.registry = server.registry + ("third" to null)
                try {
                    app.messageBus
                        .syncPublisher(OpenCodeGlobalEventListener.TOPIC)
                        .connected(server.backendId)
                    PlatformTestUtil.waitWithEventsDispatching(
                        "connected refresh",
                        { started.count == 0L },
                        5,
                    )
                    assertTrue(ui.names.isVisible && ui.review.isVisible)
                    ui.names.setSelectedValue("/second", true)
                } finally {
                    resume.countDown()
                }
                PlatformTestUtil.waitWithEventsDispatching(
                    "new command",
                    { ui.names.model.size == 3 },
                    5,
                )
                assertEquals("/second", ui.names.selectedValue)
                assertEquals("Use second", reviewCommand())
                assertTrue(ui.isModified)
                server.registry = server.registry - "third"
                app.messageBus
                    .syncPublisher(OpenCodeGlobalEventListener.TOPIC)
                    .connected(server.backendId)
                com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
                ui.revoke.doClick()
                assertFalse(ui.isModified)
                PlatformTestUtil.waitWithEventsDispatching(
                    "removed command",
                    { ui.names.model.size == 2 },
                    5,
                )
                assertEquals("/second", ui.names.selectedValue)
            }
        }
    }

    @Test
    fun unverifiableConnectionNeverFallsBackToLocalCommandsOrSavesOfflineApprovals() {
        val directory = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(directory.resolve(".opencode/commands"))
        Files.writeString(commands.resolve("review.md"), "Offline")
        OpenCodeCommandTestServer(directory).use { server ->
            server.connection =
                server.connection.copy(locationDirectory = directory.parent.toString())
            ApplicationManager.getApplication().invokeAndWait {
                configurable.createComponent()
                val ui = awaitCommands()
                assertEquals("Offline", reviewCommand())
                commandServer = server
                assertThrows(ConfigurationException::class.java) { configurable.apply() }
                awaitCommands()
                assertTrue(ui.status.summary.text.contains("Could not load"))
                assertFalse(ui.names.isVisible || ui.review.isVisible)
                assertFalse(OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals())
                assertTrue(server.requests.isEmpty())
            }
        }
    }

    @Test
    fun commandEventsRespectLocationAndFailedDiscoveryStillAllowsRevokingApprovals() {
        val directory = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(directory.resolve(".opencode/commands"))
        Files.writeString(commands.resolve("review.md"), "Review")
        Files.writeString(commands.resolve("other.md"), "Second")
        val store = OpenCodeCustomCommandApprovalStore.getInstance()
        val command = OpenCodeCustomCommandSource.read(directory.toString(), "review")!!
        store.approve(command.approval(directory.toString())!!)
        OpenCodeCommandTestServer(directory).use { server ->
            commandServer = server
            val app = ApplicationManager.getApplication()
            fun fire(location: String, type: String) {
                app.messageBus
                    .syncPublisher(OpenCodeGlobalEventListener.TOPIC)
                    .eventReceived(
                        OpenCodeGlobalEvent(location, type, "id", com.google.gson.JsonObject()),
                    )
            }
            app.invokeAndWait {
                configurable.createComponent()
                val ui = awaitCommands()
                assertEquals(1, ui.names.model.size)
                assertTrue(ui.revoke.isVisible)
                server.registry = mapOf("review" to null, "other" to null)
                fire(directory.parent.toString(), "command.updated")
                assertEquals(1, ui.names.model.size)
                fire(directory.toString(), "command.updated")
                PlatformTestUtil.waitWithEventsDispatching(
                    "registered command update",
                    { ui.names.model.size == 2 },
                    5,
                )
                assertEquals("/review", ui.names.selectedValue)
                server.unavailable = true
                fire(directory.toString(), "config.updated")
                PlatformTestUtil.waitWithEventsDispatching(
                    "config unavailable",
                    { ui.status.summary.text.contains("Could not load") },
                    5,
                )
                assertFalse(ui.review.isVisible)
                assertTrue(ui.revoke.isVisible)
                assertEquals(1, ui.names.model.size)
                ui.revoke.doClick()
                configurable.apply()
                awaitCommands()
                assertFalse(store.hasApprovals())
                assertFalse(ui.names.isVisible)
            }
        }
    }

    @Test
    fun temporaryReviewFailureDoesNotClaimThatTheDefinitionChanged() {
        val directory = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(directory.resolve(".opencode/commands"))
        Files.writeString(commands.resolve("review.md"), "Review")
        val store = OpenCodeCustomCommandApprovalStore.getInstance()
        OpenCodeCommandTestServer(directory).use { server ->
            commandServer = server
            ApplicationManager.getApplication().invokeAndWait {
                configurable.createComponent()
                val ui = awaitCommands()
                val configs = java.util.concurrent.atomic.AtomicInteger()
                server.beforeGet = { path ->
                    server.unavailable = path == "/api/config" && configs.incrementAndGet() == 1
                }
                ui.review.doClick()
                PlatformTestUtil.waitWithEventsDispatching(
                    "failed review followed by a fresh listing",
                    { ui.status.summary.text.contains("Could not verify the command") },
                    5,
                )
                assertFalse(ui.status.summary.text.contains("changed"))
                assertFalse(configurable.isModified())
                assertFalse(store.hasApprovals())
                assertEquals("Review", reviewCommand())
                assertTrue(ui.isModified)
                assertFalse(store.hasApprovals())
            }
        }
    }

    @Test
    fun changedSourceOrPlacementRequiresFreshReview() {
        val commands = Files.createDirectories(temp.root.toPath().resolve(".opencode/commands"))
        val file = Files.writeString(commands.resolve("audit.md"), "First revision")
        val store = OpenCodeCustomCommandApprovalStore.getInstance()
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            val ui = awaitCommands()
            Files.writeString(file, "Second revision")
            ui.review.doClick()
            PlatformTestUtil.waitWithEventsDispatching(
                "Stale preview must refresh without opening a dialog",
                { ui.status.summary.text.contains("changed") },
                5,
            )
            assertFalse(configurable.isModified())
            assertEquals("Second revision", reviewCommand())
            Files.writeString(file, "Third revision")
            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            awaitCommands()
            assertFalse(store.hasApprovals())
            assertEquals("Third revision", reviewCommand())
            Files.writeString(commands.resolve("audit.ocwp.json"), """{"contexts":["tools"]}""")
            ui.refresh.doClick()
            awaitCommands()
            assertFalse(configurable.isModified())
            assertTrue(ui.status.summary.text.contains("changed"))
            assertEquals("Third revision", reviewCommand())
            Files.writeString(commands.resolve("audit.ocwp.json"), """{"hidden":true}""")
            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            awaitCommands()
            assertFalse(store.hasApprovals())
            assertFalse(ui.names.isVisible || ui.review.isVisible || ui.revoke.isVisible)
            assertTrue(ui.status.summary.text.contains("No commands"))
        }
    }

    @Test
    fun staleApprovalLeavesUnchangedReviewsAndRevocationsPending() {
        val directory = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(directory.resolve(".opencode/commands"))
        val edited = Files.writeString(commands.resolve("audit.md"), "Audit before edit")
        Files.writeString(commands.resolve("review.md"), "Review")
        Files.writeString(commands.resolve("retire.md"), "Retire")
        val store = OpenCodeCustomCommandApprovalStore.getInstance()
        fun approval(name: String) =
            OpenCodeCustomCommandSource.read(directory.toString(), name)!!.approval(
                directory.toString(),
            )!!
        val retire = approval("retire")
        val review = approval("review")
        store.approve(retire)
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            val ui = awaitCommands()
            ui.names.setSelectedValue("/review", true)
            assertEquals("Review", reviewCommand())
            ui.names.setSelectedValue("/retire", true)
            ui.revoke.doClick()
            ui.names.setSelectedValue("/audit", true)
            assertEquals("Audit before edit", reviewCommand())
            Files.writeString(edited, "Audit after edit")

            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            awaitCommands()
            assertTrue(store.isApproved(retire))
            assertFalse(store.isApproved(review))
            assertTrue(configurable.isModified())
            assertEquals("/audit", ui.names.selectedValue)
            assertTrue(ui.status.detail.text.contains("Not approved"))
            ui.names.setSelectedValue("/review", true)
            assertEquals("Undo Approval", ui.revoke.text)
            ui.names.setSelectedValue("/retire", true)
            assertEquals("Undo Revocation", ui.revoke.text)

            configurable.apply()
            awaitCommands()
            assertFalse(store.isApproved(retire))
            assertTrue(store.isApproved(review))
            assertFalse(store.isApproved(approval("audit")))
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun commandReviewAndSandboxLaunchMustAgreeOnTheWorkingDirectory() {
        val root = temp.root.toPath().toRealPath()
        val app = Files.createDirectories(root.resolve("nested/app"))
        Files.createDirectory(root.resolve("~"))
        Files.createFile(root.resolve("file"))
        val workspace = OpenCodeSettingsWorkspace(root.toString(), root)
        fun resolved(path: String?) = OpenCodeCommandFolder(workspace, path, true).resolve()
        assertEquals(root.toString(), resolved(null))
        assertEquals(app.toString(), resolved("nested\\app"))
        assertEquals(root.toString(), resolved("nested/.."))
        assertEquals(app.toString(), resolved("nested/app/../../nested/app"))
        for (path in
            listOf("missing/..", "file/..", "~", "C:relative/..", "../", "\\nested\\app")) {
            assertNull("Unexpected command directory for $path", resolved(path))
        }
        if (runCatching { Files.createSymbolicLink(root.resolve("alias"), app) }.isSuccess) {
            assertEquals(app.toString(), resolved("alias"))
            assertNull(resolved("alias/.."))
        }
    }

    @Test
    fun customCommandsFollowTheSandboxWorkingDirectoryAndDiscardStaleResults() {
        val root = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(root.resolve(".opencode/commands"))
        val nested = Files.createDirectories(root.resolve("app/.opencode/commands"))
        Files.writeString(commands.resolve("host.md"), "Host")
        Files.writeString(nested.resolve("guest.md"), "Guest")
        val outside = temp.newFolder("outside").toPath()
        val workspace = root.resolve("app")
        Files.createSymbolicLink(workspace.resolve("escape"), outside)
        val selected = OpenCodeSettingsWorkspace(workspace.toString(), workspace)
        assertNull(OpenCodeCommandFolder(selected, "escape", true).resolve())
        assertNull(OpenCodeCommandFolder(selected, "../", true).resolve())
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            val ui = awaitCommands()
            assertEquals("/host", ui.names.selectedValue)
            assertEquals("Host", reviewCommand())
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            field<AbstractButton>("sbxOpenCodeV1RadioButton").isSelected = true
            awaitCommands()
            assertTrue(ui.status.summary.text.contains("OpenCode 2.x"))
            assertFalse(ui.review.isVisible)
            assertFalse(ui.isModified)
            field<AbstractButton>("sbxOpenCodeV2RadioButton").isSelected = true
            val field = field<TextFieldWithBrowseButton>("sbxWorkingDirectoryField")
            field.text = "missing"
            field.text = "app"
            awaitCommands()
            assertEquals("/guest", ui.names.selectedValue)
            assertEquals("Guest", reviewCommand())
            assertTrue(ui.isModified)
            configurable.chooseFiles = { _, _ -> listOf(workspace) }
            call("browseWorkingDirectory")
            assertTrue("Picking the same folder must keep the pending approval", ui.isModified)
            assertEquals("app", field.text)
            field.text = "../"
            awaitCommands()
            assertFalse(ui.review.isVisible)
            assertFalse(ui.isModified)
            assertTrue(ui.status.summary.text.contains("working directory"))
            field.text = "app"
            field<AbstractButton>("hostRuntimeRadioButton").isSelected = true
            awaitCommands()
            assertEquals("/host", ui.names.selectedValue)
            assertFalse(OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals())
        }
    }

    private fun awaitCommands(): OpenCodeCustomCommandSettings =
        configurable.customCommands.also { ui ->
            PlatformTestUtil.waitWithEventsDispatching(
                "Waiting for command preview",
                { ui.refresh.isEnabled },
                5,
            )
        }

    private fun reviewCommand(
        exit: Int = DialogWrapper.OK_EXIT_CODE,
        duringReview: () -> Unit = {},
    ): String {
        var source: String? = null
        UiInterceptors.register(
            object :
                UiInterceptors.UiInterceptor<OpenCodeCommandReviewDialog>(
                    OpenCodeCommandReviewDialog::class.java,
                ) {
                override fun doIntercept(dialog: OpenCodeCommandReviewDialog) {
                    val text = dialog.preferredFocusedComponent as JTextArea
                    assertFalse(text.isEditable)
                    source = text.text
                    duringReview()
                    dialog.close(exit)
                }
            },
        )
        configurable.customCommands.review.doClick()
        PlatformTestUtil.waitWithEventsDispatching(
            "Waiting for command source",
            { source != null },
            5,
        )
        return checkNotNull(source)
    }

    @Test
    fun projectServerLogControlsAreAvailableBeforeTheFirstStart() {
        SwingUtilities.invokeAndWait {
            val panel = configurable.createComponent()
            val buttons = field<OpenCodeLogPathButtons>("serverLogPathButtons")
            for (button in listOf(buttons.copyButton, buttons.revealButton)) {
                assertTrue(SwingUtilities.isDescendingFrom(button, panel))
                assertTrue(button.isEnabled)
            }
        }
    }

    @Test
    fun sandboxOverridesSharedHostAndRestoresPortControls() {
        appSettings.useSharedService = true
        ApplicationManager.getApplication().invokeAndWait {
            configurable.reset()
            configurable.createComponent()
            val shared = registry.backendFor(project)
            assertFalse(shared.ownsProcess)
            assertFalse(shared.offersHostPortControls)
            assertFalse(field<JComponent>("portControlsPanel").isVisible)
            val start = field<AbstractButton>("restartServerButton")
            assertEquals("Connect", start.text)
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            assertTrue(field<JComponent>("portControlsPanel").isVisible)
            assertFalse("Connect would target the old service", start.isEnabled)
            assertFalse(start.isVisible)
            assertTrue(field<JComponent>("actionsHintLabel").isVisible)
            configurable.apply()
            awaitRestart(1)
            val sandbox = registry.backendFor(project)
            assertEquals("Start OpenCode Server", start.text)
            assertTrue(start.isVisible)
            assertTrue(start.isEnabled)
            assertFalse(field<JComponent>("actionsHintLabel").isVisible)
            assertTrue(sandbox.ownsProcess)
            assertTrue(sandbox.offersHostPortControls)
            assertFalse(
                de.moritzf.opencodewebpanel.server.OpenCodeServerBackend.isNative(
                    sandbox.backendId,
                ),
            )
            field<AbstractButton>("hostRuntimeRadioButton").isSelected = true
            assertFalse(start.isEnabled)
            configurable.apply()
            awaitRestart(2)
            assertSame(shared, registry.backendFor(project))
            assertEquals("Connect", start.text)
            assertTrue(start.isEnabled)
        }
    }

    @Test
    fun runtimeSwitchStopsPreviousBackendAndPublishesRestartInBothDirections() {
        ApplicationManager.getApplication().invokeAndWait {
            val native = registry.backendFor(project) as SharedOpenCodeServerManager
            native.setServerRunning(true) // No actual process or server is launched by this test.
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            field<JTextField>("sbxMemoryField").text = "8g"
            field<javax.swing.JSpinner>("sbxCpusField").value = 4
            field<AbstractButton>("sbxShareHostConfigCheckBox").isSelected = true
            field<AbstractButton>("sbxOpenCodeV2RadioButton").isSelected = true
            field<AbstractButton>("sbxEnableIntellijMcpCheckBox").isSelected = false
            field<AbstractButton>("fixedPortRadioButton").isSelected = true
            field<JTextField>("fixedPortField").text = "49123"
            configurable.apply()
            assertEquals(OpenCodeServerLifecycleState.STOPPED, native.getLifecycleState())
            awaitRestart(1)
            val sandbox = registry.backendFor(project)
            val expected = SbxLaunchSpec.load(project.basePath)!!
            assertEquals("8g", expected.memory)
            assertEquals("4", expected.cpus)
            assertEquals(49123, expected.hostPort)
            assertTrue(expected.shareHostOpencodeConfig)
            assertEquals(SbxOpenCodeVersion.V2, expected.openCodeVersion)
            assertFalse(expected.enableIntellijMcp)
            assertTrue(expected.useSandbox)
            assertFalse(configurable.isModified())
            assertNotNull(SbxLaunchSpec.refreshLaunchers(expected))
            assertEquals(expected, SbxLaunchSpec.load(project.basePath))

            field<AbstractButton>("hostRuntimeRadioButton").isSelected = true
            configurable.apply()
            awaitRestart(2)
            assertSame(native, registry.backendFor(project))
            assertSame(
                "Switching back must retain sandbox ownership/backend",
                sandbox,
                registry.backend(sandbox.backendId),
            )
            assertEquals(expected.copy(useSandbox = false), SbxLaunchSpec.load(project.basePath))
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun delayedRestartRejectsAnExternalEditWhileTheOldServerStops() {
        assertStaleEffectSkipped(recreate = false) { directory ->
            val path = SbxLaunchSpec.projectSpecPath(directory)
            path.editPreservingStamp("49123", "49124")
        }
        assertEquals(49124, SbxLaunchSpec.load(project.basePath)?.hostPort)
    }

    @Test
    fun delayedRecreationNeverTargetsAReplacementOwnershipRecord() {
        assertStaleEffectSkipped(recreate = true) { directory ->
            val store = SbxSandboxRecordStore.getInstance()
            val original = checkNotNull(store.recordFor(directory))
            store.save(directory, original.copy(sandboxId = "replacement-id"))
        }
    }

    private fun assertStaleEffectSkipped(recreate: Boolean, change: (String) -> Unit) {
        val directory = project.basePath!!
        val store = SbxSandboxRecordStore.getInstance()
        if (recreate)
            store.save(
                directory,
                SbxSandboxRecord("first", SbxCli.sandboxName(directory), SbxCli.AGENT, directory),
            )
        val app = ApplicationManager.getApplication()
        try {
            app.invokeAndWait {
                val old = registry.backendFor(project) as SharedOpenCodeServerManager
                old.setServerRunning(true)
                var warning: Notification? = null
                project.messageBus
                    .connect(disposable.disposable)
                    .subscribe(
                        Notifications.TOPIC,
                        object : Notifications {
                            override fun notify(notification: Notification) {
                                if (notification.title == "OpenCode settings saved")
                                    warning = notification
                            }
                        },
                    )
                app.messageBus
                    .connect(disposable.disposable)
                    .subscribe(
                        OpenCodeServerLifecycleListener.TOPIC,
                        object : OpenCodeServerLifecycleListener {
                            override fun stateChanged(
                                state: OpenCodeServerLifecycleState,
                                backendId: String,
                            ) {
                                if (
                                    backendId == old.backendId &&
                                        state == OpenCodeServerLifecycleState.STOPPED
                                )
                                    change(directory)
                            }
                        },
                    )
                if (recreate) {
                    field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
                    field<AbstractButton>("sbxOpenCodeV2RadioButton").isSelected = true
                }
                field<AbstractButton>("fixedPortRadioButton").isSelected = true
                field<JTextField>("fixedPortField").text = "49123"
                configurable.apply()
                PlatformTestUtil.waitWithEventsDispatching(
                    "No warning for a changed target",
                    { warning != null || restarts > 0 },
                    5,
                )
                assertEquals("Open project settings", warning?.actions?.single()?.templateText)
                assertEquals(0, restarts)
                assertEquals(
                    OpenCodeServerLifecycleState.STOPPED,
                    registry.backendFor(project).getLifecycleState(),
                )
                if (recreate) assertEquals("replacement-id", store.recordFor(directory)?.sandboxId)
            }
        } finally {
            store.remove(directory)
        }
    }

    @Test
    fun gearActionsNeedAValidSelectedSandboxWithAnOwnershipRecord() {
        val directory = project.basePath!!
        val store = SbxSandboxRecordStore.getInstance()
        val data = SimpleDataContext.getSimpleContext(CommonDataKeys.PROJECT, project)
        val actions = listOf(OpenCodeResetSandboxAction(), OpenCodeUpgradeSandboxBinaryAction())
        fun assertAvailable(managed: Boolean, upgrade: Boolean = managed) {
            for (action in actions) {
                val expected =
                    if (action is OpenCodeUpgradeSandboxBinaryAction) upgrade else managed
                val event =
                    AnActionEvent.createEvent(
                        action,
                        data,
                        null,
                        ActionPlaces.UNKNOWN,
                        ActionUiKind.NONE,
                        null,
                    )
                action.update(event)
                assertEquals(expected, event.presentation.isVisible)
                assertEquals(expected, event.presentation.isEnabled)
            }
        }
        assertAvailable(false)
        val path = writeStampedSpec(directory, "useSandbox: true")
        assertAvailable(false)
        try {
            store.save(
                directory,
                SbxSandboxRecord("owned", SbxCli.sandboxName(directory), SbxCli.AGENT, directory),
            )
            assertAvailable(true)
            path.editPreservingStamp("true", "oops")
            assertAvailable(false)
            path.editPreservingStamp("oops", "true")
            assertAvailable(true)
            val owned = checkNotNull(store.recordFor(directory))
            store.save(directory, owned.copy(openCodeImage = SbxCli.AGENT))
            assertAvailable(true, upgrade = false)
            writeStampedSpec(directory, "useSandbox: true\nopenCodeVersion: 2.x")
            assertAvailable(true)
            writeStampedSpec(directory, "useSandbox: false")
            assertAvailable(false)
        } finally {
            store.remove(directory)
        }
    }

    @Test
    fun sandboxPortChangeDoesNotStopOrRestart() {
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            configurable.apply()
            awaitRestart(1)
            val hint = field<javax.swing.JEditorPane>("portHint")
            fun hintText() = hint.document.getText(0, hint.document.length)
            assertTrue(hintText(), hintText().contains("keeps the current port"))
            field<AbstractButton>("fixedPortRadioButton").isSelected = true
            field<JTextField>("fixedPortField").text = "49123"
            assertTrue(hintText(), hintText().contains("unsent text"))
            configurable.apply()
            assertEquals("LIVE port remap must not stop the VM or restart serve", 1, restarts)
            assertEquals(49123, SbxLaunchSpec.load(project.basePath)!!.hostPort)
            assertTrue(
                registry.backendFor(project)
                    is de.moritzf.opencodewebpanel.server.SbxOpenCodeServerBackend,
            )
        }
    }

    @Test
    fun unreadableKitBlocksApplyBeforeSavingOrAcknowledging() {
        val spec =
            SbxLaunchSpec.defaults(project.basePath!!, hostPort = appSettings.hostPortOrNull())
                .copy(
                    useSandbox = true,
                    kits = listOf("./missing-kit"),
                )
        assertNotNull(SbxLaunchSpec.persist(spec))
        ApplicationManager.getApplication().invokeAndWait {
            configurable.reset()
            field<JTextField>("sbxMemoryField").text = "8g"
            val error = assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertTrue(
                error.messageHtml.toString().contains("Could not verify sandbox kit contents"),
            )
            assertEquals(spec.memory, SbxLaunchSpec.load(project.basePath)!!.memory)
            assertTrue(SbxSandboxRecordStore.getInstance().state.acknowledgedExposure.isEmpty())
            assertEquals(0, restarts)
        }
    }

    @Test
    fun sandboxWorkingDirectoryHydratesAndRestartsWithoutChangingTheMountRoot() {
        val workdir = Files.createDirectory(temp.root.toPath().resolve("app")).toRealPath()
        val nested = Files.createDirectory(workdir.resolve("nested"))
        val linked = runCatching {
            Files.createSymbolicLink(workdir.resolveSibling("alias"), nested)
        }
            .isSuccess
        ApplicationManager.getApplication().invokeAndWait {
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            configurable.apply()
            awaitRestart(1)
            field<TextFieldWithBrowseButton>("sbxWorkingDirectoryField").text = "./app"
            assertTrue(configurable.isModified())
            configurable.apply()
            awaitRestart(2)
            val spec = SbxLaunchSpec.load(project.basePath)!!
            assertEquals(project.basePath, spec.canonicalDirectory)
            assertEquals(workdir, spec.workingDirectoryPath().normalize())
            assertFalse(configurable.isModified())

            for (invalid in listOfNotNull("../elsewhere", "alias/..".takeIf { linked })) {
                field<TextFieldWithBrowseButton>("sbxWorkingDirectoryField").text = invalid
                assertThrows(ConfigurationException::class.java) { configurable.apply() }
                assertEquals("./app", SbxLaunchSpec.load(project.basePath)!!.workingDirectory)
                assertEquals(2, restarts)
            }
            configurable.reset()
            assertEquals("./app", field<TextFieldWithBrowseButton>("sbxWorkingDirectoryField").text)
        }
    }

    @Test
    fun sharingFlagSurvivesApplyStartupAndReopeningSettings() {
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            for (shared in listOf(true, false, true)) {
                field<AbstractButton>("sbxShareHostConfigCheckBox").isSelected = shared
                assertTrue(configurable.isModified())
                configurable.apply()
                assertEquals(shared, SbxLaunchSpec.load(project.basePath)!!.shareHostOpencodeConfig)
                assertNotNull(
                    SbxLaunchSpec.refreshLaunchers(
                        checkNotNull(SbxLaunchSpec.load(project.basePath)),
                    ),
                )
                configurable.disposeUIResources()
                configurable = OpenCodeProjectSettingsConfigurable(project)
                configurable.createComponent()
                assertEquals(shared, field<AbstractButton>("sbxShareHostConfigCheckBox").isSelected)
                assertFalse(configurable.isModified())
            }
        }
    }

    @Test
    fun resourcesSectionOpensWhenItHoldsSomethingWorthSeeing() {
        val specPath = SbxLaunchSpec.projectSpecPath(temp.root.toPath().toString())
        val defaults =
            SbxLaunchSpec.defaults(project.basePath!!, hostPort = appSettings.hostPortOrNull())
                .copy(useSandbox = true)
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            val group = { field<com.intellij.ui.dsl.builder.CollapsibleRow>("resourcesGroup") }

            assertNotNull(SbxLaunchSpec.persist(defaults))
            configurable.reset()
            assertFalse("Only defaults: folded away", group().expanded)

            assertNotNull(SbxLaunchSpec.persist(defaults.copy(kits = listOf("./kit"))))
            configurable.reset()
            assertTrue("A kit is configured", group().expanded)

            assertNotNull(SbxLaunchSpec.persist(defaults))
            configurable.reset()
            assertFalse(group().expanded)
            Files.writeString(specPath, "not a spec")
            configurable.reset()
            assertTrue("Apply can replace an invalid file with this form", group().expanded)
        }
    }

    @Test
    fun applyPreservesExternallyChangedSettingsAndResetLoadsTheNewValues() {
        val directory = project.basePath!!
        val path = writeStampedSpec(directory, "useSandbox: false\nhostPort: 49123")
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            val native = registry.backendFor(project) as SharedOpenCodeServerManager
            native.setServerRunning(true)
            field<JTextField>("fixedPortField").text = "49125"
            path.editPreservingStamp("49123", "49124")
            val changed = Files.readString(path)
            val error = assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertTrue(error.messageHtml.toString().contains("changed"))
            assertEquals(changed, Files.readString(path))
            assertEquals("49125", field<JTextField>("fixedPortField").text)
            assertEquals(OpenCodePortMode.AUTO, projectSettings.portModeValue())
            assertEquals(OpenCodeServerLifecycleState.RUNNING, native.getLifecycleState())
            assertEquals(0, restarts)
            configurable.reset()
            assertEquals("49124", field<JTextField>("fixedPortField").text)
            assertFalse(configurable.isModified())
            field<JTextField>("fixedPortField").text = "49125"
            configurable.apply()
            awaitRestart(1)
            assertEquals(49125, SbxLaunchSpec.load(directory)?.hostPort)
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun applyReportsTheMergedSpecLimitBeforeSavingOrDiscardingEdits() {
        val directory = project.basePath!!
        val path = writeStampedSpec(directory, "useSandbox: true\nmemory: 4g")
        val original = (Files.readString(path) + "#").padEnd(1024 * 1024, 'x')
        Files.writeString(path, original)
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            val memory = field<JTextField>("sbxMemoryField")
            memory.text = "8g"
            val error = assertThrows(ConfigurationException::class.java) { configurable.apply() }
            val message = error.messageHtml.toString()
            assertTrue(message, message.contains("opencode-sbx.yaml"))
            assertTrue(message, message.contains("1 MiB"))
            assertFalse(message, message.contains("permissions"))
            assertEquals("8g", memory.text)
            assertTrue(configurable.isModified())
            assertEquals(0, restarts)
            assertTrue(SbxSandboxRecordStore.getInstance().state.acknowledgedExposure.isEmpty())
            assertFalse(Files.exists(path.resolveSibling(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX)))
            assertEquals(original, Files.readString(path))
            configurable.reset()
            assertEquals("4g", memory.text)
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun anUnreadableSpecDoesNotTrapTheUserInSettingsOrOfferDestructiveActions() {
        val path = SbxLaunchSpec.projectSpecPath(project.basePath!!)
        Files.createDirectories(path)
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            assertTrue(field<JComponent>("specStatusLabel").isVisible)
            assertFalse(configurable.isModified())
            assertFalse(field<AbstractButton>("resetSandboxButton").isVisible)
            assertFalse(field<AbstractButton>("upgradeOpenCodeButton").isVisible)
            assertFalse(field<AbstractButton>("restartServerButton").isEnabled)
            assertFalse(field<AbstractButton>("checkSetupButton").isEnabled)
            field<JTextField>("sbxMemoryField").text = "8g"
            assertTrue(configurable.isModified())
            val error = assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertTrue(error.messageHtml.toString().contains("reset this page"))
            assertTrue(Files.isDirectory(path))
            assertEquals(0, restarts)
            Files.delete(path)
            configurable.reset()
            assertFalse(field<JComponent>("specStatusLabel").isVisible)
            assertTrue(field<AbstractButton>("restartServerButton").isEnabled)
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun anEditDuringCommandApprovalCancelsTheCombinedApply() {
        val directory = temp.root.toPath().toRealPath()
        val path = writeStampedSpec(directory.toString(), "useSandbox: false\nhostPort: 49123")
        val commands = Files.createDirectories(directory.resolve(".opencode/commands"))
        Files.writeString(commands.resolve("review.md"), "Check this change")
        OpenCodeCommandTestServer(directory).use { server ->
            commandServer = server
            ApplicationManager.getApplication().invokeAndWait {
                configurable.createComponent()
                val ui = awaitCommands()
                assertEquals("Check this change", reviewCommand())
                field<JTextField>("fixedPortField").text = "49125"
                server.beforeGet = {
                    if (it == "/api/config") path.editPreservingStamp("49123", "49124")
                }
                val error =
                    assertThrows(ConfigurationException::class.java) { configurable.apply() }
                assertTrue(error.messageHtml.toString().contains("changed"))
                assertTrue(ui.isModified)
                assertFalse(OpenCodeCustomCommandApprovalStore.getInstance().hasApprovals())
                assertTrue(Files.readString(path).endsWith("hostPort: 49124\n"))
                assertEquals("49125", field<JTextField>("fixedPortField").text)
                assertEquals(0, restarts)
            }
        }
    }

    @Test
    fun applyProtectsTheInstalledStoreEvenWhenTheNextVmWillNotUseIt() {
        val directory = project.basePath!!
        writeStampedSpec(directory, "useSandbox: true")
        val settings = OpenCodeProjectSettingsApplier(project)
        val saved = OpenCodeProjectSettingsValues.saved(project)
        val before = checkNotNull(settings.read(directory))
        val spec = checkNotNull(before.spec).copy(persistSandboxSessions = false)
        val name = "legacy-${spec.name}"
        val path = SbxCli.sandboxPersistDataHome(name)
        Files.createDirectories(Path.of(path))
        val installed =
            SbxSandboxRecord(
                "fixture-id",
                name,
                SbxCli.AGENT,
                directory,
                createSnapshot = SbxCli.createSnapshot("4g", "2", true, listOf(path)),
                sessionStoreLinked = true,
            )
        val records = SbxSandboxRecordStore.getInstance()
        records.save(directory, installed)
        try {
            val overlap = spec.copy(extraMounts = listOf(SbxExtraMount("./docs", path)))
            val error =
                assertThrows(ConfigurationException::class.java) {
                    settings.prepare(saved, overlap, before, saved)
                }
            assertTrue(error.messageHtml.toString().contains("conversation storage"))
            val reset =
                settings.prepare(
                    saved,
                    spec.copy(openCodeVersion = SbxOpenCodeVersion.V2),
                    before,
                    saved,
                )
            assertTrue(reset.plan.preview.message().contains(path))
            val pending = settings.prepare(saved, spec, before, saved)
            assertFalse(pending.plan.requiresStop)
            Files.createDirectory(Path.of(path, ".ocwp-copy-pending"))
            assertThrows(ConfigurationException::class.java) { settings.apply(pending) }
            assertEquals(before, settings.read(directory))
            assertEquals(0, restarts)
        } finally {
            records.remove(directory)
        }
    }

    @Test
    fun applyRechecksTheReviewedIdePortAndRemovesConsentWhenDisabled() {
        val directory = project.basePath!!
        writeStampedSpec(directory, "useSandbox: true\nopenCodeVersion: 2.x")
        val saved = OpenCodeProjectSettingsValues.saved(project)
        val store = SbxSandboxRecordStore.getInstance()
        var port = 61234
        val settings =
            OpenCodeProjectSettingsApplier(project) {
                assertFalse(SwingUtilities.isEventDispatchThread())
                IntellijMcpServerStartupStatus.running(streamUrl = "http://localhost:$port/stream")
            }
        val before = checkNotNull(settings.read(directory))
        val disabled = checkNotNull(before.spec)
        val enabled = disabled.copy(enableIntellijMcp = true)
        val prepared = settings.prepare(saved, enabled, before, saved)
        assertTrue(prepared.exposureUnacknowledged)
        assertTrue(prepared.exposure.items.single().contains("localhost:61234"))
        assertTrue(prepared.plan.preview.message().contains("Enable IntelliJ MCP access"))
        assertTrue(prepared.plan.requiresStop)
        assertFalse(prepared.plan.recreate)
        port++
        assertThrows(ConfigurationException::class.java) { settings.apply(prepared) }
        assertEquals(before, settings.read(directory))
        assertTrue(store.state.acknowledgedExposure.isEmpty())
        port--
        ApplicationManager.getApplication().invokeAndWait {
            val after = settings.apply(prepared)
            awaitRestart(1)
            assertTrue(after.spec!!.enableIntellijMcp)
            assertTrue(store.isExposureAcknowledged(directory, prepared.exposure.fingerprint))
            assertFalse(settings.prepare(saved, enabled, after, saved).exposureUnacknowledged)
            val revoke = settings.prepare(saved, disabled, after, saved)
            assertTrue(revoke.plan.preview.message().contains("Disable IntelliJ MCP access"))
            assertFalse(revoke.exposureUnacknowledged)
            assertFalse(settings.apply(revoke).spec!!.enableIntellijMcp)
            awaitRestart(2)
            assertTrue(store.state.acknowledgedExposure.isEmpty())
        }
    }

    @Test
    fun anApprovedPlanCannotGrantAccessToAnEditedKitOrReplaceADifferentVm() {
        val root = temp.root.toPath().toRealPath()
        val kit = Files.createDirectories(root.resolve("kit")).resolve("spec.yaml")
        Files.writeString(kit, "kind: mixin\n")
        val settings = OpenCodeProjectSettingsApplier(project)
        val directory = root.toString()
        val saved = OpenCodeProjectSettingsValues.saved(project)
        val destination = checkNotNull(settings.read(directory))
        val spec =
            SbxLaunchSpec.defaults(directory)
                .copy(
                    useSandbox = true,
                    kits = listOf("./kit"),
                    shareHostOpencodeConfig = true,
                )
        val store = SbxSandboxRecordStore.getInstance()
        val record = SbxSandboxRecord("first", spec.name, SbxCli.AGENT, directory)
        store.save(directory, record)
        val prepared = settings.prepare(saved, spec, destination, saved)
        assertTrue(prepared.plan.recreate)
        assertTrue(prepared.exposureUnacknowledged)
        Files.writeString(kit, "kind: changed\n")
        assertThrows(ConfigurationException::class.java) { settings.apply(prepared) }
        Files.writeString(kit, "kind: mixin\n")
        store.save(directory, record.copy(sandboxId = "second"))
        assertThrows(ConfigurationException::class.java) { settings.apply(prepared) }
        assertFalse(Files.exists(SbxLaunchSpec.projectControlDir(directory)))
        assertTrue(store.state.acknowledgedExposure.isEmpty())
        assertEquals(0, restarts)
    }

    @Test
    fun anExternalSpecIsNotAFormEditAndCannotBeOverwrittenByTheOldForm() {
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            val path = writeStampedSpec(project.basePath!!, "useSandbox: true\nmemory: 8g")
            assertFalse(configurable.isModified())
            field<AbstractButton>("fixedPortRadioButton").isSelected = true
            field<JTextField>("fixedPortField").text = "49123"
            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertTrue(Files.readString(path).contains("memory: 8g"))
            configurable.reset()
            assertTrue(field<AbstractButton>("sbxRuntimeRadioButton").isSelected)
            field<JTextField>("sbxMemoryField").text = "4g"
            Files.delete(path)
            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertFalse(Files.exists(path))
            assertEquals(0, restarts)
        }
    }

    @Test
    fun applyCannotWriteThroughARetargetedProjectDirectory() {
        val first = temp.newFolder("first").toPath().toRealPath()
        val second = temp.newFolder("second").toPath().toRealPath()
        val alias = temp.root.toPath().resolve("alias")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(alias, first) }.isSuccess,
        )
        try {
            projectSettings.projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
            projectSettings.openCodeProjectDirectory = alias.toString()
            ApplicationManager.getApplication().invokeAndWait {
                configurable.createComponent()
                field<AbstractButton>("fixedPortRadioButton").isSelected = true
                field<JTextField>("fixedPortField").text = "49123"
                Files.delete(alias)
                Files.createSymbolicLink(alias, second)
                assertThrows(ConfigurationException::class.java) { configurable.apply() }
                assertFalse(Files.exists(SbxLaunchSpec.projectControlDir(first.toString())))
                assertFalse(Files.exists(SbxLaunchSpec.projectControlDir(second.toString())))
                assertEquals(0, restarts)
                val commands = Files.createDirectories(second.resolve(".opencode/commands"))
                Files.writeString(commands.resolve("unrelated.md"), "Different project")
                val ui = awaitCommands()
                ui.refresh.doClick()
                awaitCommands()
                assertFalse("The form still belongs to the first project", ui.review.isVisible)
            }
        } finally {
            Files.deleteIfExists(alias)
        }
    }

    @Test
    fun oneProjectsDirectoryLinkCannotRedirectAnotherProjectOrItsDrafts() {
        val first = temp.newFolder("first").toPath().toRealPath()
        val link = first.resolveSibling("previous-link")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(link, first) }.isSuccess,
        )
        projectSettings.projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
        projectSettings.openCodeProjectDirectory = link.toString()
        val original = registry.backendFor(project)
        assertEquals(first, project.openCodeDraftWorkspace(link.toString(), emptyList())?.root)
        Files.delete(link)
        Files.createDirectory(link)
        val second =
            object : MockProject(null, disposable.disposable) {
                override fun getBasePath() = link.toString()
            }
        second.registerService(
            OpenCodeProjectSettingsState::class.java,
            OpenCodeProjectSettingsState(),
        )
        val current = registry.backendFor(second)
        assertTrue(current !== original)
        assertSame(original, registry.backendFor(project))
        assertNull(project.openCodeDraftWorkspace(link.toString(), emptyList()))
        assertEquals(link, second.openCodeDraftWorkspace(link.toString(), emptyList())?.root)
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            assertTrue(field<JTextArea>("actionsHintLabel").text.contains("Reopen the project"))
            assertFalse(field<AbstractButton>("restartServerButton").isEnabled)
        }
    }

    @Test
    fun aReloadedProjectUsesTheSameWorkingDirectoryForCommandsAndKitSelection() {
        val first = temp.newFolder("first").toPath().toRealPath()
        val second = temp.newFolder("second").toPath().toRealPath()
        val alias = first.resolveSibling("alias")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(alias, first) }.isSuccess,
        )
        projectSettings.projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
        projectSettings.openCodeProjectDirectory = alias.toString()
        registry.backendFor(project)
        Files.delete(alias)
        Files.createSymbolicLink(alias, second)
        Files.writeString(
            Files.createDirectories(second.resolve(".opencode/commands")).resolve("new.md"),
            "Review",
        )
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            assertEquals("/new", awaitCommands().names.selectedValue)
            configurable.chooseFiles = { _, start ->
                assertEquals(second, start.toNioPath())
                emptyList()
            }
            call("addKitFromChooser")
            call("addMountsFromChooser")
            call("browseWorkingDirectory")
            assertFalse(configurable.isModified())
            assertFalse(field<AbstractButton>("restartServerButton").isEnabled)
            assertTrue(field<JTextArea>("actionsHintLabel").text.contains(second.toString()))
            assertEquals("Review", reviewCommand())
            val approvalOnly =
                assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertTrue(approvalOnly.messageHtml.toString().contains(second.toString()))
            assertTrue(
                "Keep the review while correcting the path",
                configurable.customCommands.isModified,
            )
            field<AbstractButton>("fixedPortRadioButton").isSelected = true
            field<JTextField>("fixedPortField").text = "49123"
            val stale = assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertTrue(stale.messageHtml.toString().contains(second.toString()))
            assertFalse(Files.exists(SbxLaunchSpec.projectControlDir(second.toString())))
            field<TextFieldWithBrowseButton>("projectDirectoryField").text = second.toString()
            call("onDirectoryTargetChanged")
            assertTrue("Only the spelling changed", awaitCommands().isModified)
            configurable.apply()
            awaitRestart(1)
            assertEquals(49123, SbxLaunchSpec.load(second.toString())?.hostPort)
            assertFalse(Files.exists(SbxLaunchSpec.projectControlDir(first.toString())))
            val command = OpenCodeCustomCommandSource.read(second.toString(), "new")!!
            assertTrue(
                OpenCodeCustomCommandApprovalStore.getInstance()
                    .isApproved(command.approval(second.toString())!!),
            )
        }
    }

    @Test
    fun failedSaveDoesNotChangeSettingsOrStopPreviousServer() {
        val specPath = SbxLaunchSpec.projectSpecPath(temp.root.toPath().toString())
        SwingUtilities.invokeAndWait {
            val native = registry.backendFor(project) as SharedOpenCodeServerManager
            native.setServerRunning(true)
            Files.createDirectories(specPath.parent)
            Files.writeString(specPath, "not a spec")
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            field<AbstractButton>("fixedPortRadioButton").isSelected = true
            field<JTextField>("fixedPortField").text = "49123"
            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertEquals("not a spec", Files.readString(specPath))
            assertEquals(OpenCodePortMode.AUTO, projectSettings.portModeValue())
            assertEquals(OpenCodeServerLifecycleState.RUNNING, native.getLifecycleState())
            assertEquals(0, restarts)
        }
    }

    @Test
    fun dockerImagePinRoundTripsThroughTheForm() {
        // Sandbox Apply runs modal progress, which needs the IDE's write-intent EDT.
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent() // installs the control listeners
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            field<AbstractButton>("sbxOpenCodeV2RadioButton").isSelected = true
            val image = field<javax.swing.JComboBox<*>>("sbxOpenCodeImageComboBox")
            assertTrue("Shown for 2.x", image.isVisible)
            assertEquals(SbxCli.LATEST_IMAGE, image.editor.item)
            image.editor.item = "1.18.31"
            val error = assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertTrue(error.messageHtml.toString().contains("Docker image"))
            image.editor.item = "2.2.7"
            configurable.apply()
            awaitRestart(1)
            assertEquals("2.2.7", SbxLaunchSpec.load(project.basePath)!!.openCodeImage)
            assertFalse(configurable.isModified())
            configurable.reset()
            assertEquals("2.2.7", image.editor.item)
            image.editor.item = SbxCli.LATEST_IMAGE
            assertTrue(configurable.isModified())
            configurable.apply()
            assertEquals(null, SbxLaunchSpec.load(project.basePath)!!.openCodeImage)
            assertFalse(
                Files.readString(SbxLaunchSpec.projectSpecPath(project.basePath!!))
                    .contains("openCodeImage"),
            )
            field<AbstractButton>("sbxOpenCodeV1RadioButton").isSelected = true
            assertFalse("1.x has no image to pin", image.isVisible)
        }
    }

    @Test
    fun invalidFixedPortIsRejectedOnApply() {
        SwingUtilities.invokeAndWait {
            field<AbstractButton>("fixedPortRadioButton").isSelected = true
            for (bad in listOf("abc", "0", "65536", "-1")) {
                field<javax.swing.JTextField>("fixedPortField").text = bad
                assertThrows("port '$bad' must be rejected", ConfigurationException::class.java) {
                    configurable.apply()
                }
            }
            // Blank stays lenient and falls back to the default port.
            field<javax.swing.JTextField>("fixedPortField").text = ""
            configurable.apply()
            awaitRestart(1)
            assertEquals(OpenCodePortMode.FIXED, projectSettings.portModeValue())
            assertEquals(OpenCodeSettingsState.DEFAULT_FIXED_PORT, projectSettings.fixedPort)
        }
    }

    @Test
    fun yamlHostPortHydratesHostCliAndIsNotModified() {
        SwingUtilities.invokeAndWait {
            val directory = temp.root.toPath().toRealPath().toString()
            val spec =
                SbxLaunchSpec.defaults(directory, hostPort = appSettings.hostPortOrNull())
                    .copy(
                        useSandbox = false,
                        hostPort = 49123,
                    )
            assertNotNull(SbxLaunchSpec.persist(spec))
            projectSettings.portMode = OpenCodePortMode.AUTO.name
            configurable.disposeUIResources()
            configurable = OpenCodeProjectSettingsConfigurable(project)
            configurable.reset()
            assertTrue(field<AbstractButton>("hostRuntimeRadioButton").isSelected)
            assertTrue(field<AbstractButton>("fixedPortRadioButton").isSelected)
            assertEquals("49123", field<JTextField>("fixedPortField").text)
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun isModifiedDoesNotStopMountTableEditing() {
        SwingUtilities.invokeAndWait {
            val directory = temp.root.toPath().toRealPath().toString()
            val spec =
                SbxLaunchSpec.defaults(directory, hostPort = appSettings.hostPortOrNull())
                    .copy(extraMounts = listOf(SbxExtraMount("/tmp/host", "/tmp/guest")))
            assertNotNull(SbxLaunchSpec.persist(spec))
            configurable.createComponent()
            val table = field<TableView<*>>("extraMountTable")
            assertTrue(table.editCellAt(0, 0))
            assertTrue(table.isEditing)
            configurable.isModified
            assertTrue(
                "Settings polls isModified to enable Apply; that must not end cell editing",
                table.isEditing,
            )
            table.cellEditor.cancelCellEditing()
        }
    }

    @Test
    fun browseButtonStaysUsableAcrossAutoCustomToggles() {
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            val customRadio = field<AbstractButton>("customProjectDirectoryRadioButton")
            val autoRadio = field<AbstractButton>("autoProjectDirectoryRadioButton")
            val directoryField = field<TextFieldWithBrowseButton>("projectDirectoryField")
            // Picking a folder while auto is selected must switch the mode to custom.
            assertTrue(autoRadio.isSelected)
            // The browse control is either a detached FixedSizeButton (non-extendable LaF) or an
            // inline text-field extension (mac/Darcula). Read the real fields instead of walking
            // children.
            val myBrowseButton =
                directoryField.javaClass.superclass
                    .getDeclaredField("myBrowseButton")
                    .apply { isAccessible = true }
                    .get(directoryField) as AbstractButton
            assertEquals(
                "Opening the dialog must not change the mode",
                1,
                myBrowseButton.actionListeners.size,
            )
            val selectedDir = temp.newFolder("other-project").toPath().toRealPath()
            val selected = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(selectedDir)!!
            var selection: VirtualFile? = null
            var initialFile: VirtualFile? = null
            val chooserFactory =
                object : FileChooserFactoryImpl() {
                    override fun createPathChooser(
                        descriptor: FileChooserDescriptor,
                        project: Project?,
                        parent: Component?,
                    ): PathChooserDialog = PathChooserDialog { initial, callback ->
                        initialFile = initial
                        selection?.let { callback.consume(listOf(it)) }
                    }
                }
            ApplicationManager.getApplication()
                .replaceService(
                    FileChooserFactory::class.java,
                    chooserFactory,
                    disposable.disposable,
                )
            val chooser = myBrowseButton.actionListeners.single()
            val originalText = directoryField.text
            chooser.actionPerformed(
                ActionEvent(myBrowseButton, ActionEvent.ACTION_PERFORMED, "browse"),
            )
            assertTrue("cancelling must leave Auto selected", autoRadio.isSelected)
            assertEquals(originalText, directoryField.text)
            directoryField.text = temp.root.toPath().toRealPath().toString()
            selection = selected
            chooser.actionPerformed(
                ActionEvent(myBrowseButton, ActionEvent.ACTION_PERFORMED, "browse"),
            )
            assertEquals(temp.root.toPath().toRealPath().toString(), initialFile?.path)
            assertTrue("picking a folder must select the custom radio", customRadio.isSelected)
            assertEquals(selectedDir, Path.of(directoryField.text))
            // Mode toggles must never disable the browse affordance; only the text field follows
            // the mode.
            for (custom in listOf(false, true, false, true)) {
                (if (custom) customRadio else autoRadio).isSelected = true
                assertTrue(
                    "wrapper must never be disabled (hides the browse affordance)",
                    directoryField.isEnabled,
                )
                assertTrue("browse button must never be disabled", myBrowseButton.isEnabled)
                assertEquals(custom, directoryField.textField.isEnabled)
            }
        }
    }

    @Test
    fun handWrittenSandboxNameDoesNotKeepApplyEnabledAndSurvivesApply() {
        SwingUtilities.invokeAndWait {
            val directory = temp.root.toPath().toRealPath().toString()
            val customName = "my-own-sandbox-name"
            // Only absolute specs can opt into a custom name. Relative copies must be portable.
            Files.writeString(
                temp.root.toPath().resolve(SbxLaunchSpec.PROJECT_SPEC_NAME),
                "schemaVersion: 1\ncanonicalDirectory: $directory\nname: $customName\n",
            )
            assertEquals(customName, SbxLaunchSpec.load(directory)!!.name)
            configurable.disposeUIResources()
            configurable = OpenCodeProjectSettingsConfigurable(project)
            configurable.createComponent()
            assertFalse(
                "a hand-written name must not mark the form modified",
                configurable.isModified(),
            )
            field<JTextField>("sbxMemoryField").text = "8g"
            assertTrue(configurable.isModified())
            configurable.apply()
            val saved = checkNotNull(SbxLaunchSpec.load(directory))
            assertEquals("8g", saved.memory)
            assertEquals(customName, saved.name)
            assertTrue(Files.isRegularFile(SbxLaunchSpec.projectSpecPath(directory)))
            configurable.reset()
            assertFalse(configurable.isModified())
            assertEquals(0, restarts)
        }
    }

    @Test
    fun applyOnDirectorySwitchPreviewsTheDestinationInsteadOfRecreatingTheOldProject() {
        SwingUtilities.invokeAndWait {
            val oldDirectory = temp.newFolder("old workspace").toPath().toRealPath().toString()
            val newDirectory = temp.newFolder("new workspace").toPath().toRealPath().toString()
            // The old directory owns a spec with a kit; the destination has none.
            assertNotNull(
                SbxLaunchSpec.persist(
                    SbxLaunchSpec.defaults(oldDirectory, hostPort = appSettings.hostPortOrNull())
                        .copy(kits = listOf("./old-kit")),
                ),
            )
            projectSettings.projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
            projectSettings.openCodeProjectDirectory = oldDirectory
            configurable.disposeUIResources()
            configurable = OpenCodeProjectSettingsConfigurable(project)
            configurable.createComponent()
            field<AbstractButton>("customProjectDirectoryRadioButton").isSelected = true
            val directoryField = field<TextFieldWithBrowseButton>("projectDirectoryField")
            directoryField.text = newDirectory
            // Clicking Apply blurs the directory field in the real UI; the reload that
            // loads the destination's settings hangs off that focus listener.
            java.awt.event
                .FocusEvent(
                    directoryField.textField,
                    java.awt.event.FocusEvent.FOCUS_LOST,
                )
                .let { event ->
                    directoryField.textField.focusListeners.forEach { it.focusLost(event) }
                }
            configurable.apply()
            awaitRestart(1)
            // Switching directories must move the panel without recreating anything: the
            // destination gets a fresh spec and the old project's VM is left alone.
            val written = SbxLaunchSpec.load(newDirectory)!!
            assertEquals(SbxCli.sandboxName(newDirectory), written.name)
            assertEquals(emptyList<String>(), written.kits)
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun directorySwitchAlwaysLoadsDestinationSpecWhenPresent() {
        SwingUtilities.invokeAndWait {
            val oldDirectory = temp.newFolder("old with kits").toPath().toRealPath().toString()
            val newDirectory = temp.newFolder("new with kits").toPath().toRealPath().toString()
            assertNotNull(
                SbxLaunchSpec.persist(
                    SbxLaunchSpec.defaults(oldDirectory, hostPort = appSettings.hostPortOrNull())
                        .copy(kits = listOf("./old-kit")),
                ),
            )
            assertNotNull(
                SbxLaunchSpec.persist(
                    SbxLaunchSpec.defaults(newDirectory, hostPort = appSettings.hostPortOrNull())
                        .copy(kits = listOf("./dest-kit")),
                ),
            )
            projectSettings.projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
            projectSettings.openCodeProjectDirectory = oldDirectory
            configurable.disposeUIResources()
            configurable = OpenCodeProjectSettingsConfigurable(project)
            configurable.createComponent()
            field<AbstractButton>("customProjectDirectoryRadioButton").isSelected = true
            val directoryField = field<TextFieldWithBrowseButton>("projectDirectoryField")
            directoryField.text = newDirectory
            java.awt.event
                .FocusEvent(
                    directoryField.textField,
                    java.awt.event.FocusEvent.FOCUS_LOST,
                )
                .let { event ->
                    directoryField.textField.focusListeners.forEach { it.focusLost(event) }
                }
            configurable.apply()
            awaitRestart(1)
            assertEquals(listOf("./dest-kit"), SbxLaunchSpec.load(newDirectory)!!.kits)
            assertEquals(listOf("./old-kit"), SbxLaunchSpec.load(oldDirectory)!!.kits)
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun applyBeforeTheDirectoryFieldLostFocusLoadsTheDestinationInsteadOfFailing() {
        SwingUtilities.invokeAndWait {
            val oldDirectory = temp.newFolder("typed old").toPath().toRealPath().toString()
            val newDirectory = temp.newFolder("typed new").toPath().toRealPath().toString()
            assertNotNull(
                SbxLaunchSpec.persist(
                    SbxLaunchSpec.defaults(newDirectory, hostPort = appSettings.hostPortOrNull())
                        .copy(kits = listOf("./dest-kit")),
                ),
            )
            projectSettings.projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
            projectSettings.openCodeProjectDirectory = oldDirectory
            configurable.disposeUIResources()
            configurable = OpenCodeProjectSettingsConfigurable(project)
            configurable.createComponent()
            field<JTextField>("sbxMemoryField").text = "16g"
            // Enter in the field applies before focus-lost or the queued reload ran.
            field<TextFieldWithBrowseButton>("projectDirectoryField").text = newDirectory
            configurable.apply()
            awaitRestart(1)
            val written = SbxLaunchSpec.load(newDirectory)!!
            assertEquals(listOf("./dest-kit"), written.kits)
            assertEquals("The old form must not leak into the destination", "4g", written.memory)
            assertEquals(newDirectory, projectSettings.openCodeProjectDirectory)
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun customDirectoryStartsFromTheProjectRootAndAutoDropsTheUntouchedPrefill() {
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            val directoryField = field<TextFieldWithBrowseButton>("projectDirectoryField")
            field<AbstractButton>("customProjectDirectoryRadioButton").isSelected = true
            assertEquals(project.basePath, directoryField.text)
            field<AbstractButton>("autoProjectDirectoryRadioButton").isSelected = true
            assertEquals("", directoryField.text)
            assertFalse("Toggling back changes nothing", configurable.isModified())
        }
    }

    @Test
    fun anInvalidFixedPortIsMarkedWhileTyping() {
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            field<AbstractButton>("fixedPortRadioButton").isSelected = true
            val portField = field<JTextField>("fixedPortField")
            portField.text = "70000"
            assertEquals("error", portField.getClientProperty("JComponent.outline"))
            portField.text = ""
            assertEquals(
                "Blank means the default port",
                null,
                portField.getClientProperty("JComponent.outline"),
            )
        }
    }

    @Test
    fun badMemoryIsMarkedBeforeApply() {
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            val memory = field<JTextField>("sbxMemoryField")
            memory.text = "8GB"
            assertEquals("error", memory.getClientProperty("JComponent.outline"))
            memory.text = "8g"
            assertEquals(null, memory.getClientProperty("JComponent.outline"))
        }
    }

    @Test
    fun reopenedSettingsWaitsForALiveChangeEvenWithoutALifecycleEvent() {
        val directory = project.basePath!!
        assertNotNull(
            SbxLaunchSpec.persist(SbxLaunchSpec.defaults(directory).copy(useSandbox = true)),
        )
        val backend = registry.backendFor(project) as SbxOpenCodeServerBackend
        val ready = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Hold the worker before recording a VM. The stale target fails before any CLI call.
        backend.stopServer {
            ready.countDown()
            release.await(15, TimeUnit.SECONDS)
        }
        try {
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            val record =
                SbxSandboxRecord("owned", SbxCli.sandboxName(directory), SbxCli.AGENT, directory)
            SbxSandboxRecordStore.getInstance().save(directory, record)
            val target = checkNotNull(backend.managementTarget(project))
            backend.applyLiveSettings(project, target.copy(record = record.copy(sandboxId = "old")))
            SwingUtilities.invokeAndWait {
                configurable.createComponent()
                configurable.reset()
                val hint = field<JTextArea>("actionsHintLabel")
                val checklist = field<JTextArea>("setupChecklistLabel")
                val controls =
                    listOf(
                            "restartServerButton",
                            "resetSandboxButton",
                            "upgradeOpenCodeButton",
                            "checkSetupButton",
                        )
                        .map { field<AbstractButton>(it) }
                assertTrue(hint.isVisible)
                assertEquals("Applying sandbox settings…", hint.text)
                assertEquals("Wait for the sandbox settings to finish applying.", checklist.text)
                assertTrue(controls.all { it.isVisible && !it.isEnabled })
                assertFalse(configurable.isModified)
                release.countDown()
                PlatformTestUtil.waitWithEventsDispatching(
                    "Sandbox controls stayed disabled after Apply finished",
                    { !hint.isVisible && controls.all { it.isEnabled } },
                    5,
                )
                assertFalse(checklist.text.contains("applying"))
                assertFalse(configurable.isModified)
            }
        } finally {
            release.countDown()
            SbxSandboxRecordStore.getInstance().remove(directory)
        }
    }

    @Test
    fun resetSandboxWaitsForApplyAndSaysWhy() {
        assertNotNull(
            SbxLaunchSpec.persist(
                SbxLaunchSpec.defaults(project.basePath!!, hostPort = appSettings.hostPortOrNull())
                    .copy(useSandbox = true),
            ),
        )
        SwingUtilities.invokeAndWait {
            configurable.disposeUIResources()
            configurable = OpenCodeProjectSettingsConfigurable(project)
            configurable.createComponent()
            val reset = field<AbstractButton>("resetSandboxButton")
            val upgrade = field<AbstractButton>("upgradeOpenCodeButton")
            val hint = field<JComponent>("actionsHintLabel")
            assertFalse(configurable.isModified())
            assertFalse("There is no VM to reset", reset.isVisible || reset.isEnabled)
            assertFalse("There is no VM to upgrade", upgrade.isVisible || upgrade.isEnabled)
            val root = project.basePath!!
            SbxSandboxRecordStore.getInstance()
                .save(
                    root,
                    SbxSandboxRecord("owned", SbxCli.sandboxName(root), SbxCli.AGENT, root),
                )
            configurable.reset()
            assertTrue(reset.isVisible && reset.isEnabled)
            assertTrue(upgrade.isVisible && upgrade.isEnabled)
            assertFalse(hint.isVisible)
            field<JTextField>("sbxMemoryField").text = "8g"
            assertTrue(configurable.isModified())
            assertFalse("Reset must not run on unsaved settings", reset.isEnabled)
            assertFalse(upgrade.isEnabled)
            assertFalse(field<AbstractButton>("restartServerButton").isEnabled)
            assertFalse(field<AbstractButton>("checkSetupButton").isEnabled)
            assertTrue(reset.toolTipText, reset.toolTipText.startsWith("Apply first"))
            assertTrue(hint.isVisible)
            configurable.reset()
            assertTrue(reset.isEnabled)
            assertTrue(field<AbstractButton>("restartServerButton").isEnabled)
            assertTrue(field<AbstractButton>("checkSetupButton").isEnabled)
            assertFalse(hint.isVisible)
        }
    }

    @Test
    fun aFolderPickedWithoutFocusLoadsItsSettingsOnce() {
        val picked = temp.newFolder("picked").toPath().toRealPath().toString()
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            assertFalse("reset() queues no reload", field<Boolean>("directoryReloadQueued"))
            field<AbstractButton>("customProjectDirectoryRadioButton").isSelected = true
            // The folder chooser sets the text while focus is elsewhere.
            field<TextFieldWithBrowseButton>("projectDirectoryField").text = picked
            assertTrue(field<Boolean>("directoryReloadQueued"))
            PlatformTestUtil.waitWithEventsDispatching(
                "The folder chooser did not load the destination",
                { field<String>("loadedSpecDirectory") == picked },
                5,
            )
            assertFalse(field<Boolean>("directoryReloadQueued"))
            assertFalse(field<Boolean>("hydrating"))
        }
    }

    @Test
    fun applyRightAfterTypingADirectoryWithAnInvalidSpecStopsForReview() {
        val broken = temp.newFolder("broken").toPath().toRealPath().toString()
        val specPath = SbxLaunchSpec.projectSpecPath(broken)
        Files.createDirectories(specPath.parent)
        Files.writeString(specPath, "not a spec")
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            field<AbstractButton>("customProjectDirectoryRadioButton").isSelected = true
            field<TextFieldWithBrowseButton>("projectDirectoryField").text = broken
            val error = assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertTrue(
                error.messageHtml.toString(),
                error.messageHtml.toString().contains("Review"),
            )
            assertEquals("not a spec", Files.readString(specPath))
            assertEquals(
                OpenCodeProjectDirectoryMode.AUTO,
                projectSettings.projectDirectoryModeValue(),
            )
        }
    }

    @Test
    fun applyShowsTheWrittenSandboxFilesToTheIdeWithoutAManualRefresh() {
        val root = temp.root.toPath().toRealPath()
        ApplicationManager.getApplication().invokeAndWait {
            val folder = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)!!
            // Like a Project view that has listed the folder: new entries need a refresh.
            folder.children
            assertNull(folder.findChild("opencode-sbx"))
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            configurable.apply()
            awaitRestart(1)
            PlatformTestUtil.waitWithEventsDispatching(
                "The IDE never saw opencode-sbx/opencode-sbx.yaml",
                { folder.findChild("opencode-sbx")?.findChild("opencode-sbx.yaml") != null },
                10,
            )
        }
    }

    @Test
    fun aChosenKitFolderDescriptorOrZipIsAddedRelativeToTheProject() {
        val root = temp.root.toPath().toRealPath()
        val kit = Files.createDirectories(root.resolve("kits/tools"))
        val descriptor = Files.writeString(kit.resolve("spec.yaml"), "schemaVersion: \"3\"\n")
        val archive = Files.writeString(root.resolve("kits/team.zip"), "zip")
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            val starts = ArrayList<Path?>()
            var chooser: FileChooserDescriptor? = null
            var next = listOf(kit)
            configurable.chooseFiles = { descriptor, start ->
                chooser = descriptor
                starts.add(start.toNioPath())
                next
            }
            call("addKitFromChooser")
            assertEquals("Without opencode-sbx/ the chooser opens the project", root, starts.last())
            // What the chooser lets through: kit folders, their descriptor, and kit ZIP files.
            val files = LocalFileSystem.getInstance()
            fun virtual(path: Path) = files.refreshAndFindFileByNioFile(path)!!
            val notes = virtual(Files.writeString(root.resolve("kits/notes.txt"), "x"))
            val descriptorFile = chooser!!
            for (path in listOf(kit, descriptor, archive)) {
                assertTrue("$path", descriptorFile.isSelectable(virtual(path)))
                descriptorFile.validateSelectedFiles(arrayOf(virtual(path)))
                assertEquals(
                    "A ZIP is chosen as the file it is, not opened as a folder",
                    path,
                    descriptorFile.getFileToSelect(virtual(path))!!.toNioPath(),
                )
            }
            for (wrong in listOf(notes, virtual(root.resolve("kits")))) {
                val refused =
                    assertThrows(Exception::class.java) {
                        descriptorFile.validateSelectedFiles(arrayOf(wrong))
                    }
                assertTrue(refused.message, refused.message!!.contains("is not a kit"))
            }
            next = listOf(descriptor)
            call("addKitFromChooser")
            assertEquals("The descriptor stands for its folder", listOf("./kits/tools"), kitRefs())
            next = listOf(archive)
            call("addKitFromChooser")
            assertEquals(listOf("./kits/tools", "./kits/team.zip"), kitRefs())
            assertEquals(1, field<TableView<*>>("kitTable").selectedRow)
            next = emptyList()
            call("addKitFromChooser")
            assertEquals("Cancel adds nothing", 2, kitRefs().size)
            assertTrue(configurable.isModified())
        }
    }

    @Test
    fun editingAKitUsesThePathStillBeingTypedInTheSelectedRow() {
        val root = temp.root.toPath().toRealPath()
        val first = Files.createDirectory(root.resolve("first"))
        Files.writeString(first.resolve("spec.yaml"), "# first")
        val second = Files.createDirectory(root.resolve("second"))
        val descriptor = Files.writeString(second.resolve("spec.yml"), "# second")
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            configurable.chooseFiles = { _, _ -> listOf(first) }
            call("addKitFromChooser")
            val table = field<TableView<*>>("kitTable")
            assertTrue(table.editCellAt(0, 0))
            (table.editorComponent as TextFieldWithBrowseButton).text = "./second"
            var edited: Path? = null
            configurable.editKitSpec = {
                edited = it.path
                false
            }
            call("editSelectedKitSpec")
            assertEquals(descriptor, edited)
            assertEquals(listOf("./second"), kitRefs())
        }
    }

    @Test
    fun theExtraNetworkKitIsWrittenAndAddedOnlyAfterSave() {
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            val edited = ArrayList<Triple<Path, String?, Boolean>>()
            var accept = false
            configurable.editKitSpec = { spec ->
                edited += Triple(spec.path, spec.template, spec.adding)
                if (accept) spec.save(spec.text)
                accept
            }
            val spec = SbxLaunchSpec.networkKitSpecPath(project.basePath!!)
            val folder =
                LocalFileSystem.getInstance()
                    .refreshAndFindFileByNioFile(Path.of(project.basePath!!))!!
            folder.children
            call("addNetworkKit")
            assertFalse("Cancel must not create the directory", Files.exists(spec.parent))
            assertTrue("Cancel must not add the kit to the form", kitRefs().isEmpty())

            edited.clear()
            accept = true
            call("addNetworkKit")
            assertEquals(SbxCli.networkKitTemplateYaml(), Files.readString(spec))
            assertEquals(listOf(SbxCli.networkKitRef()), kitRefs())
            assertEquals(listOf(Triple(spec, SbxCli.networkKitTemplateYaml(), true)), edited)
            PlatformTestUtil.waitWithEventsDispatching(
                "The IDE never saw the new kit descriptor",
                {
                    folder.findFileByRelativePath("opencode-sbx/opencode-network-kit/spec.yaml") !=
                        null
                },
                10,
            )

            Files.writeString(spec, "edited")
            call("addNetworkKit")
            assertEquals("An existing kit is never overwritten", "edited", Files.readString(spec))
            assertEquals("And not listed twice", 1, kitRefs().size)
            assertEquals(2, edited.size)

            field<TableView<*>>("kitTable").selectionModel.setSelectionInterval(0, 0)
            call("editSelectedKitSpec")
            assertEquals("Edit Kit Descriptor opens the selected local kit", 3, edited.size)
            assertEquals(spec, edited.last().first)
            assertFalse(edited.last().third)

            // sbx also reads spec.yml; a template written beside it would take its place.
            val other = Files.move(spec, spec.resolveSibling("spec.yml"))
            call("addNetworkKit")
            assertFalse(Files.exists(spec))
            assertEquals(other, edited.last().first)
        }
    }

    @Test
    fun chosenMountsArePortableAndTheirSandboxPathFollows() {
        val root = temp.root.toPath().toRealPath()
        val inside = Files.createDirectories(root.resolve("shared"))
        val outside = Files.createTempDirectory("ocwp-mount").toRealPath()
        try {
            ApplicationManager.getApplication().invokeAndWait {
                configurable.createComponent()
                configurable.chooseFiles = { _, _ -> listOf(inside, outside) }
                call("addMountsFromChooser")
                call("addMountsFromChooser")
                val table = field<TableView<*>>("extraMountTable")
                val outsideText = SbxCli.portableHostPath(outside.toString(), root.toString())
                assertEquals("Choosing a mount again does not list it twice", 2, table.rowCount)
                assertEquals("./shared", table.getValueAt(0, 0))
                assertEquals(outsideText, table.getValueAt(1, 0))
                assertEquals("Empty means the host path", "", table.getValueAt(0, 1))
                field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
                configurable.apply()
                awaitRestart(1)
                assertEquals(
                    listOf(
                        SbxExtraMount("./shared", "./shared", false),
                        SbxExtraMount(outsideText, outsideText, false),
                    ),
                    SbxLaunchSpec.load(project.basePath)!!.extraMounts,
                )
                assertFalse(configurable.isModified())
                // A loaded row whose sandbox path is the host path keeps following an edit.
                table.setValueAt("./other", 0, 0)
                configurable.apply()
                assertEquals(
                    SbxExtraMount("./other", "./other", false),
                    SbxLaunchSpec.load(project.basePath)!!.extraMounts.first(),
                )
            }
        } finally {
            outside.toFile().deleteRecursively()
        }
    }

    @Test
    fun browsingAReadOnlyMountKeepsItsAccessMode() {
        val root = temp.root.toPath().toRealPath()
        val before = Files.createDirectory(root.resolve("before"))
        val after = Files.createDirectory(root.resolve("after"))
        val workspace = OpenCodeSettingsWorkspace(root.toString(), root)
        val chooser =
            SbxPathChooser(project, workspace) { _, start ->
                assertEquals(before, start.toNioPath())
                listOf(after)
            }
        assertEquals(listOf("./after:ro"), chooser.hosts("./before:RO", multiple = false))
    }

    @Test
    fun selectedFilesCannotTurnIntoOtherKitsOrReadOnlySuffixes() {
        val root = temp.root.toPath().toRealPath()
        org.junit.Assume.assumeTrue(root.fileSystem.separator == "/")
        val workspace = OpenCodeSettingsWorkspace(root.toString(), root)
        fun chooser(path: Path) = SbxPathChooser(project, workspace) { _, _ -> listOf(path) }
        val mount = Files.createFile(root.resolve("data:ro"))
        assertThrows(ConfigurationException::class.java) { chooser(mount).hosts("", true) }
        for (name in listOf("extra \nkit", "tools ")) {
            val kit = Files.createDirectory(root.resolve(name))
            Files.createFile(kit.resolve("spec.yaml"))
            assertThrows(ConfigurationException::class.java) { chooser(kit).kit("") }
        }
        val namedLikeDescriptor = Files.createDirectory(root.resolve("spec.yaml"))
        Files.createFile(namedLikeDescriptor.resolve("spec.yml"))
        assertEquals("./spec.yaml", chooser(namedLikeDescriptor).kit(""))
    }

    @Test
    fun theWorkingDirectoryChooserStartsInTheProjectAndWritesARelativePath() {
        val root = temp.root.toPath().toRealPath()
        val service = Files.createDirectories(root.resolve("services/api"))
        SwingUtilities.invokeAndWait {
            configurable.createComponent()
            val starts = ArrayList<Path?>()
            var next = service
            var chooser: FileChooserDescriptor? = null
            configurable.chooseFiles = { descriptor, start ->
                chooser = descriptor
                starts.add(start.toNioPath())
                listOf(next)
            }
            val workdir = field<TextFieldWithBrowseButton>("sbxWorkingDirectoryField")
            call("browseWorkingDirectory")
            assertEquals("./services/api", workdir.text)
            assertEquals(
                "Only the project is offered",
                listOf(root),
                chooser!!.roots.map { it.toNioPath() },
            )
            assertEquals(root, starts.last())
            next = root
            call("browseWorkingDirectory")
            assertEquals("./", workdir.text)
            assertEquals("The chooser reopens at the current choice", service, starts.last())
        }
    }

    @Test
    fun theWorkingDirectoryChooserRejectsAnEscapingLinkBeforeApply() {
        val root = temp.root.toPath().toRealPath()
        val projectRoot = Files.createDirectory(root.resolve("project"))
        val other = Files.createDirectory(root.resolve("other"))
        val outside = projectRoot.resolve("outside")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(outside, other) }.isSuccess,
        )
        projectSettings.projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
        projectSettings.openCodeProjectDirectory = projectRoot.toString()
        ApplicationManager.getApplication().invokeAndWait {
            configurable.createComponent()
            val field = field<TextFieldWithBrowseButton>("sbxWorkingDirectoryField")
            field.text = "./outside"
            configurable.chooseFiles = { descriptor, start ->
                assertEquals(
                    "Never reopen the chooser outside the project",
                    projectRoot,
                    start.toNioPath(),
                )
                val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(outside)!!
                assertThrows(ConfigurationException::class.java) {
                    descriptor.validateSelectedFiles(arrayOf(file))
                }
                emptyList()
            }
            call("browseWorkingDirectory")
            assertEquals("Cancelling keeps the pending text", "./outside", field.text)
        }
    }

    @Test
    fun browsingMissingPathsFallsBackToTheProjectWithoutApplyingAnything() {
        val root = temp.root.toPath().toRealPath()
        val workspace = OpenCodeSettingsWorkspace(root.toString(), root)
        ApplicationManager.getApplication().invokeAndWait {
            val starts = mutableListOf<Path>()
            val chooser =
                SbxPathChooser(project, workspace) { _, start ->
                    assertTrue(SwingUtilities.isEventDispatchThread())
                    starts.add(start.toNioPath())
                    emptyList()
                }
            assertTrue(chooser.hosts("./gone", false).isEmpty())
            assertTrue(chooser.hosts("\${OCWP_SURELY_UNSET_VARIABLE}", false).isEmpty())
            assertNull(chooser.kit("./missing"))
            assertNull(chooser.workingDirectory("./gone"))
            assertEquals(List(4) { root }, starts)
        }
    }

    @Test
    fun lateChooserResultsCannotOverwriteAResetOrNewerValueAndCancellationPropagates() {
        val folder = temp.newFolder("next").toPath().toRealPath()
        val app = ApplicationManager.getApplication()
        app.invokeAndWait {
            configurable.createComponent()
            val workdir = field<TextFieldWithBrowseButton>("sbxWorkingDirectoryField")
            configurable.chooseFiles = { _, _ ->
                workdir.text = "./newer"
                listOf(folder)
            }
            call("browseWorkingDirectory")
            assertEquals("./newer", workdir.text)
            configurable.chooseFiles = { _, _ ->
                configurable.reset()
                listOf(folder)
            }
            call("addMountsFromChooser")
            assertEquals(0, field<TableView<*>>("extraMountTable").rowCount)
            val cancellation = com.intellij.openapi.progress.ProcessCanceledException()
            configurable.chooseFiles = { _, _ -> throw cancellation }
            val error =
                assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
                    call("addKitFromChooser")
                }
            assertSame(cancellation, error.cause)
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun sandboxMcpDefaultsOffAndAnOlderIdeCanClearAnExplicitGrant() {
        SwingUtilities.invokeAndWait {
            configurable.disposeUIResources()
            configurable = OpenCodeProjectSettingsConfigurable(project, 253)
            configurable.reset()
            configurable.createComponent()
            val checkBox = field<AbstractButton>("sbxEnableIntellijMcpCheckBox")
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            assertFalse(checkBox.isSelected)
            writeStampedSpec(
                project.basePath!!,
                "useSandbox: true\nopenCodeVersion: 2.x\nenableIntellijMcp: true",
            )
            configurable.reset()
            assertFalse(configurable.isModified())
            assertTrue(checkBox.isSelected)
            assertTrue("An unsupported setting must still be removable", checkBox.isEnabled)
            checkBox.doClick(0)
            assertTrue(configurable.isModified())
            assertFalse(checkBox.isSelected)
            assertFalse(checkBox.isEnabled)
            configurable.reset()
            assertTrue(checkBox.isSelected)
            assertFalse(configurable.isModified())
        }
    }

    @Test
    fun openCode2OnOldIdeDisablesMcpAndExplainsTheFallback() {
        SwingUtilities.invokeAndWait {
            configurable.disposeUIResources()
            configurable = OpenCodeProjectSettingsConfigurable(project, 253)
            configurable.reset()
            configurable.createComponent()
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            field<AbstractButton>("sbxOpenCodeV2RadioButton").isSelected = true
            configurable.isModified()

            val hint = field<JBLabel>("sbxIntellijMcpCompatibilityHint")
            val checkBox = field<AbstractButton>("sbxEnableIntellijMcpCheckBox")
            assertTrue(hint.isVisible)
            assertTrue(hint.text.contains("IDE 2026.1+"))
            assertTrue(hint.text.contains("without IntelliJ MCP tools"))
            assertFalse(checkBox.isEnabled)

            field<AbstractButton>("sbxOpenCodeV1RadioButton").isSelected = true
            configurable.isModified()
            assertFalse(hint.isVisible)
            assertTrue(checkBox.isEnabled)
        }
    }

    @Test
    fun openCode2OnSupportedIdeKeepsMcpAvailable() {
        SwingUtilities.invokeAndWait {
            configurable.disposeUIResources()
            configurable = OpenCodeProjectSettingsConfigurable(project, 261)
            configurable.reset()
            configurable.createComponent()
            field<AbstractButton>("sbxRuntimeRadioButton").isSelected = true
            field<AbstractButton>("sbxOpenCodeV2RadioButton").isSelected = true
            configurable.isModified()

            assertFalse(field<JBLabel>("sbxIntellijMcpCompatibilityHint").isVisible)
            assertTrue(field<AbstractButton>("sbxEnableIntellijMcpCheckBox").isEnabled)
        }
    }

    private fun kitRefs(): List<String> {
        val table = field<TableView<*>>("kitTable")
        return (0 until table.rowCount).map { table.getValueAt(it, 0) as String }
    }

    private fun call(name: String) {
        OpenCodeProjectSettingsConfigurable::class
            .java
            .getDeclaredMethod(name)
            .apply { isAccessible = true }
            .invoke(configurable)
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(name: String): T =
        OpenCodeProjectSettingsConfigurable::class
            .java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(configurable) as T
}
