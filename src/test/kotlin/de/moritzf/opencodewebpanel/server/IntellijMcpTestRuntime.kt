package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.application.ApplicationManager

/** Isolated-runtime MCP state and restoration used only by live tests. */
internal class IntellijMcpTestRuntime(
    val state: Any,
    val service: Any,
    val previousEnabled: Boolean,
    val wasRunning: Boolean,
) {
    fun restore() {
        ApplicationManager.getApplication().invokeAndWait {
            restoreIntellijMcpRuntime(state, service, previousEnabled, wasRunning)
        }
    }
}

/** Restore running state first, then the persistent flag; IDE stop/start also changes that flag. */
internal fun restoreIntellijMcpRuntime(
    state: Any,
    service: Any,
    previousEnabled: Boolean,
    wasRunning: Boolean,
) {
    val running = service.javaClass.getMethod("isRunning").invoke(service) == true
    if (!wasRunning && running) {
        // Stop first: the IDE's stop method also clears the persistent enabled flag.
        service.javaClass.getMethod("stop").invoke(service)
    } else if (wasRunning && !running) {
        state.javaClass.getMethod("setEnableMcpServer", Boolean::class.java).invoke(state, true)
        service.javaClass.getMethod("start").invoke(service)
    }
    // Reapply last because both stop and start may change the persistent flag.
    state.javaClass
        .getMethod("setEnableMcpServer", Boolean::class.java)
        .invoke(state, previousEnabled)
}
