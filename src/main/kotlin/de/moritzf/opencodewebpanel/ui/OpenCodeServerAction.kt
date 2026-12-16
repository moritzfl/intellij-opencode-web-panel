package de.moritzf.opencodewebpanel.ui

import com.intellij.icons.AllIcons
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.manualStartState
import javax.swing.Icon

/** The project settings button and both panel hosts operate on the same saved runtime. */
internal enum class OpenCodeServerAction(
    val title: String,
    val description: String,
    val icon: Icon,
) {
    START("Start OpenCode Server", "Start OpenCode for this project", AllIcons.Actions.Execute),
    RESTART(
        "Restart OpenCode Server",
        "Restart this project's OpenCode server and reopen the panel",
        AllIcons.Actions.StopAndRestart,
    ),
    CONNECT(
        "Connect",
        "Connect this project to the running OpenCode service",
        AllIcons.Actions.Execute,
    ),
    RECONNECT(
        "Reconnect",
        "Reconnect to the OpenCode service without interrupting other clients",
        AllIcons.Actions.Restart,
    );

    companion object {
        fun forState(state: OpenCodeServerLifecycleState, shared: Boolean): OpenCodeServerAction {
            val fresh = state.manualStartState(shared) == OpenCodeServerLifecycleState.STARTING
            return if (shared) {
                if (fresh) CONNECT else RECONNECT
            } else {
                if (fresh) START else RESTART
            }
        }
    }
}
