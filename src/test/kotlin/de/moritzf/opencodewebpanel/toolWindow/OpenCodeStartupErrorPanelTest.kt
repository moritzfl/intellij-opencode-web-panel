package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import de.moritzf.opencodewebpanel.configuration.OpenCodePortMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectDirectoryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeProjectSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeHostPortConflict
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.server.editPreservingStamp
import de.moritzf.opencodewebpanel.server.writeStampedSpec
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JButton
import javax.swing.SwingUtilities

class OpenCodeStartupErrorPanelTest : BasePlatformTestCase() {
    private val detail =
        "OpenCode was started as \u201Copencode\u201D but exited with code 1 before reporting its " +
            "server address."
    private val attemptOutput =
        listOf("\u203A Starting OpenCode\u2026", "CloseBraceExpected at line 1, column 20")

    fun testShowsTheDetailAndThisAttemptsOutputWhenServerLogsAreOff() {
        useServerLogs(false)
        val panel = OpenCodeStartupErrorPanel(project) {}

        panel.showFailure(
            existingExecutable(),
            { staleLogFile() },
            failureDetail = detail,
            recentOutput = attemptOutput,
        )

        assertEquals(attemptOutput.joinToString("\n"), awaitLog(panel))
        assertEquals(detail, message(panel))
    }

    fun testFallsBackToThisAttemptsOutputWhenTheLogFileIsMissing() {
        useServerLogs(true)
        val panel = OpenCodeStartupErrorPanel(project) {}

        panel.showFailure(existingExecutable(), recentOutput = attemptOutput)

        assertEquals(attemptOutput.joinToString("\n"), awaitLog(panel))
    }

    fun testAutomaticPortChangesTheXmlFallbackOnlyOnceAndCreatesNoProjectFiles() {
        val settings = fixedPort()
        val conflict = OpenCodeHostPortConflict(49123)
        var retries = 0
        val panel =
            OpenCodeStartupErrorPanel(
                project,
                {
                    check(!SwingUtilities.isEventDispatchThread())
                    conflict
                },
            ) {
                assertTrue(SwingUtilities.isEventDispatchThread())
                assertNull(settings.hostPortOrNull())
                retries++
            }
        val button = showPortFailure(panel, conflict)
        assertSame(button, panel.preferredFocus)
        assertTrue(message(panel).contains("49123"))
        button.doClick(0)
        button.doClick(0)
        assertFalse(button.isEnabled)
        PlatformTestUtil.waitWithEventsDispatching("One retry", { retries == 1 }, 5)
        assertTrue(settings.portImportedFromApplication)
        assertFalse(
            Files.exists(SbxLaunchSpec.projectControlDir(settings.openCodeProjectDirectory)),
        )
        assertFalse(button.isVisible)
    }

    fun testSandboxPublicationFailureWithLogsOffFixesTheYamlPortBeforeRetry() {
        val settings = fixedPort()
        val root = settings.openCodeProjectDirectory
        val path =
            writeStampedSpec(root, "useSandbox: true\nhostPort: 49124\n# preserve this\nmemory: 6g")
        val conflict = OpenCodeHostPortConflict(49124)
        var retries = 0
        val panel =
            OpenCodeStartupErrorPanel(project, { conflict }) {
                val saved = checkNotNull(SbxLaunchSpec.load(root))
                assertNull(saved.hostPort)
                assertTrue(saved.useSandbox)
                assertEquals("6g", saved.memory)
                assertNull(settings.hostPortOrNull())
                retries++
            }
        val reason =
            "Publish sandbox port failed.\nCould not publish sandbox port 127.0.0.1:49124:4096/tcp4\naddress already in use"
        val button = showPortFailure(panel, conflict, failure = reason)
        assertTrue(message(panel), message(panel).contains("port 49124"))
        assertTrue(logArea(panel).text.contains(reason))
        button.doClick(0)
        PlatformTestUtil.waitWithEventsDispatching("Saved YAML and retried", { retries == 1 }, 10)
        assertTrue(Files.readString(path).contains("# preserve this"))
    }

    fun testNoPortFixForStaleOutputInvalidSpecsAutomaticPortsOrOtherFailures() {
        val settings = fixedPort()
        val root = settings.openCodeProjectDirectory
        val conflict = OpenCodeHostPortConflict(49123)
        val panel = OpenCodeStartupErrorPanel(project, { conflict }) { fail("Unexpected retry") }
        val output = listOf("Failed to start server. Is port 49123 in use?")
        fun hidden(candidate: OpenCodeHostPortConflict?, cancelled: Boolean = false) {
            panel.showFailure(
                existingExecutable(),
                portConflict = candidate,
                recentOutput = output,
                cancelled = cancelled,
            )
            awaitLog(panel)
            assertFalse(automaticPort(panel).isVisible)
            assertEquals("Retry", (panel.preferredFocus as JButton).text)
        }
        hidden(null)
        hidden(conflict, cancelled = true)
        hidden(OpenCodeHostPortConflict(conflict.port))
        writeStampedSpec(root, "useSandbox: false\nhostPort: 49124")
        hidden(conflict)
        writeStampedSpec(root, "useSandbox: false")
        hidden(conflict)
        writeStampedSpec(root, "useSandbox: unknown")
        hidden(conflict)
        panel.showFailure("opencode", portConflict = conflict, shared = true)
        assertFalse(automaticPort(panel).isVisible)
        assertEquals(49123, settings.hostPortOrNull())
    }

    fun testStaleAutomaticPortActionLeavesTheCurrentFileAndXmlIntact() {
        val settings = fixedPort()
        val root = settings.openCodeProjectDirectory
        val conflict = OpenCodeHostPortConflict(49123)
        val current = AtomicReference(conflict)
        val panel =
            OpenCodeStartupErrorPanel(project, { current.get() }) { fail("Unexpected retry") }
        fun refused(edit: (Path) -> Unit) {
            val path = writeStampedSpec(root, "useSandbox: true\nhostPort: 49123\n# abc")
            val button = showPortFailure(panel, conflict)
            edit(path)
            val expected = Files.readString(path)
            button.doClick(0)
            PlatformTestUtil.waitWithEventsDispatching(
                "Refused stale save",
                { !button.isVisible },
                5,
            )
            assertTrue(message(panel), message(panel).contains("changed"))
            assertEquals(expected, Files.readString(path))
            assertEquals(OpenCodePortMode.FIXED, settings.portModeValue())
        }
        refused { it.editPreservingStamp("# abc", "# xyz") }
        refused { it.editPreservingStamp(": true", ":false") }
        refused { settings.fixedPort++ }
        settings.fixedPort = 49123
        refused {
            settings.openCodeProjectDirectory =
                Files.createDirectory(Path.of(root, "other")).toString()
        }
        settings.openCodeProjectDirectory = root
        refused { current.set(OpenCodeHostPortConflict(conflict.port)) }
    }

    fun testUnwritableProjectFileDoesNotChangeTheFallbackOrRetry() {
        val settings = fixedPort()
        val path =
            writeStampedSpec(
                settings.openCodeProjectDirectory,
                "useSandbox: false\nhostPort: 49123",
            )
        val before = Files.readString(path)
        val conflict = OpenCodeHostPortConflict(49123)
        val panel = OpenCodeStartupErrorPanel(project, { conflict }) { fail("Unexpected retry") }
        val button = showPortFailure(panel, conflict)
        // A non-empty directory at the launcher path makes the save fail even when running as root.
        Files.createDirectories(
            path.parent.resolve(SbxLaunchSpec.PROJECT_LAUNCHER_UNIX).resolve("child"),
        )
        button.doClick(0)
        PlatformTestUtil.waitWithEventsDispatching("Save error", { !button.isVisible }, 5)
        assertTrue(message(panel), message(panel).contains("Could not save"))
        assertTrue(panel.preferredFocus.isEnabled)
        assertEquals(before, Files.readString(path))
        assertEquals(49123, settings.hostPortOrNull())
    }

    fun testChangingCardsCancelsPendingPortRecoveryAndDropsStaleClicks() {
        val settings = fixedPort()
        val path =
            writeStampedSpec(
                settings.openCodeProjectDirectory,
                "useSandbox: false\nhostPort: 49123",
            )
        val before = Files.readString(path)
        val conflict = OpenCodeHostPortConflict(49123)
        val saving = AtomicBoolean()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val returned = CountDownLatch(1)
        val panel =
            OpenCodeStartupErrorPanel(
                project,
                {
                    if (saving.get()) {
                        entered.countDown()
                        check(resume.await(5, TimeUnit.SECONDS))
                        returned.countDown()
                    }
                    conflict
                },
            ) {
                fail("Unexpected retry")
            }
        val button = showPortFailure(panel, conflict)
        panel.cancelPendingDiagnostics()
        button.doClick(0)
        assertFalse(button.isVisible)
        showPortFailure(panel, conflict)
        saving.set(true)
        button.doClick(0)
        try {
            PlatformTestUtil.waitWithEventsDispatching(
                "Checking the failed attempt",
                { entered.count == 0L },
                5,
            )
            panel.showFailure("opencode", shared = true, failureMessage = "New failure")
        } finally {
            resume.countDown()
        }
        PlatformTestUtil.waitWithEventsDispatching("Cancelled save", { returned.count == 0L }, 5)
        assertEquals("New failure", message(panel))
        assertEquals("Reconnect", (panel.preferredFocus as JButton).text)
        assertEquals(before, Files.readString(path))
        assertEquals(49123, settings.hostPortOrNull())
    }

    private fun fixedPort(): OpenCodeProjectSettingsState {
        useServerLogs(false)
        val root = Files.createTempDirectory("ocwp-port").toRealPath()
        Disposer.register(testRootDisposable) { root.toFile().deleteRecursively() }
        val settings =
            OpenCodeProjectSettingsState().apply {
                projectDirectoryMode = OpenCodeProjectDirectoryMode.CUSTOM.name
                openCodeProjectDirectory = root.toString()
                portMode = OpenCodePortMode.FIXED.name
                fixedPort = 49123
                portImportedFromApplication = true
            }
        project.replaceService(
            OpenCodeProjectSettingsState::class.java,
            settings,
            testRootDisposable,
        )
        return settings
    }

    private fun automaticPort(panel: OpenCodeStartupErrorPanel) =
        buttons(panel).single { it.text == "Use Automatic Port" }

    private fun showPortFailure(
        panel: OpenCodeStartupErrorPanel,
        conflict: OpenCodeHostPortConflict,
        failure: String? = null,
    ): JButton {
        panel.showFailure(
            existingExecutable(),
            portConflict = conflict,
            failureMessage = failure,
            recentOutput = attemptOutput,
        )
        awaitLog(panel)
        return automaticPort(panel).also { assertTrue(message(panel), it.isVisible) }
    }

    fun testMissingExecutableOutranksTheDetail() {
        useServerLogs(false)
        val panel = OpenCodeStartupErrorPanel(project) {}
        val missing = Files.createTempDirectory("ocwp-card").resolve("opencode").toString()

        panel.showFailure(missing, failureDetail = detail, recentOutput = attemptOutput)
        awaitLog(panel)

        assertEquals(
            "The OpenCode executable \u201C$missing\u201D was not found. " +
                "Choose its path in OpenCode Settings or install OpenCode.",
            message(panel),
        )
    }

    fun testTheSettingsPageThatCanFixTheFailureComesFirst() {
        useServerLogs(false)
        val panel = OpenCodeStartupErrorPanel(project) {}
        panel.showFailure(existingExecutable(), failureDetail = detail)
        assertEquals(listOf("Project Settings", "OpenCode Settings"), settingsButtons(panel))

        panel.showFailure(
            existingExecutable(),
            failureMessage = "The sbx CLI was not found.",
            applicationSettingsTab =
                de.moritzf.opencodewebpanel.settings.OpenCodeSettingsTab.DOCKER_SANDBOXES,
        )
        assertEquals(listOf("OpenCode Settings", "Project Settings"), settingsButtons(panel))

        val missing = Files.createTempDirectory("ocwp-card").resolve("opencode").toString()
        panel.showFailure(missing)
        PlatformTestUtil.waitWithEventsDispatching(
            "Missing executable reorders the actions",
            { settingsButtons(panel).first() == "OpenCode Settings" },
            5,
        )
    }

    fun testChangingRuntimeClearsPreviousDiagnosticsAndRestoresTheRightAction() {
        useServerLogs(true)
        val panel = OpenCodeStartupErrorPanel(project) {}
        val log = staleLogFile()
        panel.showFailure(
            existingExecutable(),
            {
                check(!SwingUtilities.isEventDispatchThread())
                log
            },
        )
        assertEquals("output from an older run", awaitLog(panel))
        val viewLog = buttons(panel).single { it.text == "View Log" }
        assertTrue(viewLog.isVisible)
        val reason = "<html>Check the local service.\nReconnect after starting it."
        panel.showFailure(
            "opencode",
            failureMessage = reason,
            shared = true,
            recoveryAction = OpenCodeStartupRecoveryAction("Start OpenCode Service", "Start") {},
        )
        assertEquals(reason, message(panel))
        assertEquals("Start OpenCode Service", (panel.preferredFocus as JButton).text)
        assertFalse(viewLog.isVisible)
        assertTrue(logArea(panel).text.isEmpty())
        assertTrue(buttons(panel).any { it.isVisible && it.text == "Reconnect" })
        panel.showFailure(existingExecutable(), recentOutput = attemptOutput)
        assertEquals("Retry", (panel.preferredFocus as JButton).text)
        assertEquals(attemptOutput.joinToString("\n"), awaitLog(panel))
        assertFalse(viewLog.isVisible)
    }

    fun testReplacementIsNeverTheDefaultAndIsRemovedWhenTheConflictChanges() {
        val panel = OpenCodeStartupErrorPanel(project) {}
        var replacements = 0
        panel.showFailure(
            "sbx",
            failureMessage = "Sandbox conflict",
            recoveryAction = OpenCodeStartupRecoveryAction("Adopt Sandbox", "Adopt") {},
            onReplaceSandbox = { replacements++ },
        )
        val replace = buttons(panel).single { it.text == "Delete and Replace…" }
        assertTrue(replace.isVisible)
        assertEquals("Adopt Sandbox", (panel.preferredFocus as JButton).text)
        panel.showFailure(
            "sbx",
            failureMessage = "Different workspace",
            onReplaceSandbox = { replacements++ },
        )
        assertEquals("Retry", (panel.preferredFocus as JButton).text)
        replace.doClick(0)
        assertEquals(1, replacements)
        panel.showFailure("sbx", failureMessage = "Owned by another project")
        assertFalse(replace.isVisible)
        replace.doClick(0)
        assertEquals(1, replacements)
        panel.cancelPendingDiagnostics()
    }

    fun testNarrowFailureCardWrapsLongPathsAndScrollsToAllActions() {
        val panel = OpenCodeStartupErrorPanel(project) {}
        val reason = "Check /" + "long-directory/".repeat(12) + "opencode"
        panel.showFailure(
            "opencode",
            failureMessage = reason,
            shared = true,
            recoveryAction = OpenCodeStartupRecoveryAction("Start OpenCode Service", "Start") {},
        )
        val view = panel.component
        fun layout(container: java.awt.Container) {
            container.doLayout()
            container.components
                .filterIsInstance<java.awt.Container>()
                .filter { it.isVisible }
                .forEach(::layout)
        }
        view.setSize(300, 180)
        repeat(3) { layout(view) }
        val text =
            UIUtil.findComponentsOfType(view, JBTextArea::class.java).single { it.text == reason }
        assertTrue(text.height >= text.preferredSize.height)
        assertTrue(text.height > text.getFontMetrics(text.font).height)
        assertTrue(view.verticalScrollBar.isVisible)
        val column = view.viewport.view
        for (button in buttons(panel).filter { it.isVisible && !it.text.isNullOrEmpty() }) {
            val bounds = SwingUtilities.convertRectangle(button.parent, button.bounds, column)
            assertTrue(
                "${button.text}: $bounds",
                bounds.x >= 0 && bounds.maxX <= column.width && bounds.maxY <= column.height,
            )
        }
        view.setSize(740, 460)
        repeat(3) { layout(view) }
        assertFalse(view.verticalScrollBar.isVisible)
    }

    private fun buttons(panel: OpenCodeStartupErrorPanel) =
        UIUtil.findComponentsOfType(panel.component, JButton::class.java)

    private fun settingsButtons(panel: OpenCodeStartupErrorPanel): List<String> {
        return buttons(panel).map { it.text }.filter { it?.endsWith("Settings") == true }
    }

    private fun useServerLogs(enabled: Boolean) {
        ApplicationManager.getApplication()
            .replaceService(
                OpenCodeSettingsState::class.java,
                OpenCodeSettingsState().apply { enableServerLogs = enabled },
                testRootDisposable,
            )
    }

    private fun existingExecutable(): String =
        Path.of(
                System.getProperty("java.home"),
                "bin",
                if (File.separatorChar == '\\') "java.exe" else "java",
            )
            .toString()

    private fun staleLogFile(): Path {
        val file = Files.createTempFile("opencode-server-old", ".log")
        Files.writeString(file, "output from an older run\n")
        return file
    }

    private fun awaitLog(panel: OpenCodeStartupErrorPanel): String {
        val area = logArea(panel)
        PlatformTestUtil.waitWithEventsDispatching("Log tail", { area.text.isNotEmpty() }, 10)
        return area.text
    }

    private fun logArea(panel: OpenCodeStartupErrorPanel) =
        UIUtil.findComponentsOfType(panel.component, JBTextArea::class.java).single { it.rows > 0 }

    private fun message(panel: OpenCodeStartupErrorPanel): String =
        UIUtil.findComponentsOfType(panel.component, JBTextArea::class.java)
            .single { it.rows == 0 && it.isFocusable }
            .text
}
