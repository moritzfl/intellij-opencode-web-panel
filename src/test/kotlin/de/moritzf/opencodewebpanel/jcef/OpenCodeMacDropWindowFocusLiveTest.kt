package de.moritzf.opencodewebpanel.jcef

import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.ui.mac.foundation.Foundation
import com.intellij.ui.mac.foundation.MacUtil
import de.moritzf.opencodewebpanel.features.OpenCodeMacDropWindowFocus
import java.awt.Desktop
import java.awt.KeyboardFocusManager
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.JFrame
import javax.swing.JTextField
import javax.swing.SwingUtilities
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test

/** Headful macOS/JBR test. Only the test window's delegate receives the late resign. */
class OpenCodeMacDropWindowFocusLiveTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()

    @Test
    fun lateResignWhileStillKeyRestoresTheNewlySelectedEditor() {
        assumeTrue(SystemInfo.isMac && System.getProperty("openCode.jcefTests") == "true")
        val focus = KeyboardFocusManager.getCurrentKeyboardFocusManager()
        val lost = CountDownLatch(1)
        lateinit var frame: JFrame
        lateinit var panel: JTextField
        lateinit var editor: JTextField
        SwingUtilities.invokeAndWait {
            frame = JFrame("OpenCode drop focus")
            panel = JTextField()
            editor = JTextField()
            frame.add(panel, java.awt.BorderLayout.NORTH)
            frame.add(editor)
            frame.setSize(400, 180)
            frame.isVisible = true
            Desktop.getDesktop().requestForeground(false)
            panel.requestFocus()
        }
        try {
            OpenCodeJcefTestHelper.awaitCondition("test window focused", 10) {
                focus.focusOwner === panel
            }
            SwingUtilities.invokeAndWait {
                OpenCodeMacDropWindowFocus(disposable.disposable) { true }.afterDrop(panel)
                editor.requestFocusInWindow()
            }
            OpenCodeJcefTestHelper.awaitCondition("editor selected", 5) {
                focus.focusOwner === editor
            }
            // Both initial checks should see a healthy editor. Only a late window event can
            // trigger recovery now. A Swing-only event would leave JBR's native peer in sync.
            Thread.sleep(800)
            SwingUtilities.invokeAndWait {
                frame.addWindowFocusListener(
                    object : WindowAdapter() {
                        override fun windowLostFocus(event: WindowEvent) = lost.countDown()
                    },
                )
                val window = MacUtil.getWindowFromJavaWindow(frame)
                Foundation.executeOnMainThread(true, false) {
                    val app = Foundation.invoke("NSApplication", "sharedApplication")
                    if (Foundation.invoke(app, "keyWindow") != window) return@executeOnMainThread
                    val notification =
                        Foundation.invoke(
                            "NSNotification",
                            "notificationWithName:object:",
                            Foundation.nsString("NSWindowDidResignKeyNotification"),
                            window,
                        )
                    Foundation.safeInvoke(
                        Foundation.invoke(window, "delegate"),
                        "windowDidResignKey:",
                        notification,
                    )
                }
            }
            assertTrue("JBR delivered the late loss", lost.await(5, TimeUnit.SECONDS))
            OpenCodeJcefTestHelper.awaitCondition("editor regained keyboard focus", 3) {
                focus.focusedWindow === frame && focus.focusOwner === editor
            }
        } finally {
            SwingUtilities.invokeAndWait { frame.dispose() }
        }
    }
}
