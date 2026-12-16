package de.moritzf.opencodewebpanel.toolWindow

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.testFramework.replaceService
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.UIUtil
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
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
