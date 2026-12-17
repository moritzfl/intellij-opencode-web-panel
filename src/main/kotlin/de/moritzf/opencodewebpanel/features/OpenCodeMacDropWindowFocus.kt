package de.moritzf.opencodewebpanel.features

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.util.Disposer
import com.intellij.ui.mac.foundation.Foundation
import com.intellij.ui.mac.foundation.ID
import com.intellij.ui.mac.foundation.MacUtil
import com.intellij.util.Alarm
import java.awt.Component
import java.awt.Container
import java.awt.KeyboardFocusManager
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities

/** EDT only. A successful focus request is asynchronous; check its effect before escalating. */
internal class OpenCodeDropWindowFocusRecovery(
    private val isEligible: () -> Boolean,
    private val checkNativeFocus: ((Boolean) -> Unit) -> Unit,
    private val restoreFocus: () -> Unit,
    private val resyncKeyWindow: () -> Unit,
    private val schedule: (Runnable, Int) -> Unit,
) {
    private var restoring = false

    fun checkAfterHandoff() {
        schedule(::check, 100)
        schedule(::check, 500)
    }

    private fun check() {
        if (restoring || !isEligible()) return
        checkNativeFocus { key ->
            // Focus, placement and the safeguard may change during the native hop.
            if (!key || restoring || !isEligible()) return@checkNativeFocus
            restoring = true
            restoreFocus()
            schedule(::verify, 100)
        }
    }

    private fun verify() {
        restoring = false
        if (isEligible()) resyncKeyWindow()
    }
}

internal class OpenCodeMacDropWindowFocus(
    parent: Disposable,
    private val isEnabled: () -> Boolean,
) {
    private val alarm = Alarm(Alarm.ThreadToUse.SWING_THREAD, parent)
    private var stopWatching: (() -> Unit)? = null

    init {
        Disposer.register(parent) { stopWatching?.invoke() }
    }

    /** macOS only; called on the EDT after an accepted external drop. */
    fun afterDrop(component: Component) {
        stopWatching?.invoke()
        alarm.cancelAllRequests()
        val window = SwingUtilities.getWindowAncestor(component) ?: return
        val nativeWindow =
            runCatching { MacUtil.getWindowFromJavaWindow(window) }
                .onFailure { LOG.debug("Could not resolve the screenshot drop window", it) }
                .getOrNull() ?: return
        if (Foundation.isNil(nativeWindow)) return

        val watching = AtomicBoolean(true)
        val recovery =
            OpenCodeDropWindowFocusRecovery(
                isEligible = {
                    val focus = KeyboardFocusManager.getCurrentKeyboardFocusManager()
                    watching.get() &&
                        isEnabled() &&
                        component.isShowing &&
                        SwingUtilities.getWindowAncestor(component) === window &&
                        focus.focusOwner == null &&
                        (focus.activeWindow == null || focus.activeWindow === window) &&
                        (focus.focusedWindow == null || focus.focusedWindow === window)
                },
                checkNativeFocus = { callback ->
                    onAppKit {
                        val key = isKeyWindow(nativeWindow)
                        ApplicationManager.getApplication().invokeLater { callback(key) }
                    }
                },
                restoreFocus = {
                    val target =
                        window.mostRecentFocusOwner?.takeIf {
                            it.isShowing &&
                                it.isFocusable &&
                                SwingUtilities.getWindowAncestor(it) === window &&
                                !(it is Container && it.isAncestorOf(component))
                        } ?: component
                    if (!window.isFocused) window.toFront()
                    target.requestFocus()
                },
                resyncKeyWindow = {
                    if (!window.isFocused)
                        onAppKit {
                            if (watching.get() && isKeyWindow(nativeWindow))
                                redeliverKeyWindow(nativeWindow)
                        }
                },
                schedule = { request, delay -> alarm.addRequest(request, delay) },
            )
        // The floating screenshot UI can finish its handoff seconds after a successful drop.
        // Follow actual losses on this window only, including one already in progress.
        val listener =
            object : WindowAdapter() {
                override fun windowLostFocus(event: WindowEvent) {
                    if (event.oppositeWindow == null) recovery.checkAfterHandoff()
                }
            }
        window.addWindowFocusListener(listener)
        stopWatching = {
            watching.set(false)
            window.removeWindowFocusListener(listener)
            stopWatching = null
        }
        alarm.addRequest({ stopWatching?.invoke() }, SCREENSHOT_HANDOFF_MILLIS)
        recovery.checkAfterHandoff()
    }

    private fun onAppKit(action: () -> Unit) {
        runCatching {
            Foundation.executeOnMainThread(true, false) {
                runCatching(action).onFailure {
                    LOG.debug("Could not check screenshot drop focus", it)
                }
            }
        }
            .onFailure { LOG.debug("Could not schedule screenshot drop focus check", it) }
    }

    private fun isKeyWindow(window: ID): Boolean {
        val app = Foundation.invoke("NSApplication", "sharedApplication")
        return Foundation.invoke(app, "isActive").booleanValue() &&
            Foundation.invoke(app, "keyWindow") == window
    }

    private fun redeliverKeyWindow(window: ID) {
        // JBR's toFront only orders an already-key NSWindow. If the late resign reached AWT
        // without a matching gain, even clicking another editor cannot restore typing. Notify
        // just this window's delegate so JBR updates its peer and delivers WINDOW_GAINED_FOCUS.
        val delegate = Foundation.invoke(window, "delegate")
        val notification =
            Foundation.invoke(
                "NSNotification",
                "notificationWithName:object:",
                Foundation.nsString("NSWindowDidBecomeKeyNotification"),
                window,
            )
        Foundation.safeInvoke(delegate, "windowDidBecomeKey:", notification)
    }

    private companion object {
        const val SCREENSHOT_HANDOFF_MILLIS = 6_000
        val LOG = Logger.getInstance(OpenCodeMacDropWindowFocus::class.java)
    }
}
