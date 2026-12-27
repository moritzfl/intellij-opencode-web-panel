package de.moritzf.opencodewebpanel.features

import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.project.Project
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol

internal enum class OpenCodeDirectPromptKind(
    val actionName: String,
    val notificationTitle: String,
) {
    EXPLAIN_SELECTION("Explain Selection", "Explain selection"),
    EXPLAIN_STACK_TRACE("Explain Stack Trace", "Explain stack trace"),
}

/** Immutable target captured on EDT before any worker hand-off. */
internal data class OpenCodePromptTargetSnapshot(
    val panelGeneration: Long,
    val backendId: String,
    val connection: OpenCodeServerConnection,
    val sessionID: String,
    val browserRevision: Long,
) {
    fun matches(
        backendId: String,
        connection: OpenCodeServerConnection?,
        sessionID: String?,
        browserRevision: Long,
    ): Boolean =
        this.backendId == backendId &&
            this.connection == connection &&
            this.sessionID == sessionID &&
            this.browserRevision == browserRevision
}

internal data class OpenCodeDirectPromptRequest(
    val prompt: String,
    val kind: OpenCodeDirectPromptKind,
    val target: OpenCodePromptTargetSnapshot,
)

/**
 * EDT hand-off to the panel that currently displays a conversation. Deliberately no queue: a cold
 * or replaced panel must never receive a prompt intended for an older, unverified session.
 */
@Service(Service.Level.PROJECT)
internal class OpenCodeDirectPromptService {
    @Volatile private var handler: ((OpenCodeDirectPromptRequest) -> Boolean)? = null
    @Volatile private var targetProvider: (() -> OpenCodePromptTargetSnapshot?)? = null

    internal fun setHandler(handler: ((OpenCodeDirectPromptRequest) -> Boolean)?) {
        this.handler = handler
    }

    internal fun setTargetProvider(provider: (() -> OpenCodePromptTargetSnapshot?)?) {
        targetProvider = provider
    }

    internal fun captureTarget(): OpenCodePromptTargetSnapshot? = targetProvider?.invoke()

    internal fun send(request: OpenCodeDirectPromptRequest): Boolean =
        handler?.invoke(request) == true

    companion object {
        fun getInstance(project: Project): OpenCodeDirectPromptService =
            project.getService(OpenCodeDirectPromptService::class.java)
    }
}

internal fun notifyOpenCodeDirectPrompt(
    project: Project,
    kind: OpenCodeDirectPromptKind,
    message: String,
    type: NotificationType = NotificationType.WARNING,
) {
    NotificationGroupManager.getInstance()
        .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID)
        ?.createNotification(kind.notificationTitle, message, type)
        ?.notify(project)
}
