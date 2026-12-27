package de.moritzf.opencodewebpanel.features

import com.intellij.ide.trustedProjects.TrustedProjects
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.Disposable
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.observable.properties.AtomicBooleanProperty
import com.intellij.openapi.project.Project
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol

internal enum class OpenCodeDirectPromptKind(
    val actionName: String,
    val notificationTitle: String,
) {
    EXPLAIN_SELECTION("Explain Selection", "Explain selection"),
    EXPLAIN_STACK_TRACE("Explain Stack Trace", "Explain stack trace"),
}

internal sealed interface OpenCodeExplanation<out E> {
    data class Ready(val prompt: String, val file: OpenCodeProjectFile? = null) :
        OpenCodeExplanation<Nothing>

    data class Failed<E>(val error: E) : OpenCodeExplanation<E>
}

/** Only JCEF state needs the EDT. Action updates never wait for the session API. */
internal fun AnActionEvent.promptMenuTarget(): OpenCodePromptTargetSnapshot? {
    val project = project ?: return null
    if (project.isDisposed || !TrustedProjects.isProjectTrusted(project)) return null
    val service =
        project.getServiceIfCreated(OpenCodeDirectPromptService::class.java) ?: return null
    return updateSession.compute(service, "OpenCode conversation", ActionUpdateThread.EDT) {
        service.captureTarget()
    }
}

/** Snapshot the conversation on the EDT before resolving paths or preparing diagnostic data. */
internal fun <E> explainWithOpenCode(
    project: Project,
    kind: OpenCodeDirectPromptKind,
    message: (E) -> String,
    prepare: (OpenCodePromptTargetSnapshot) -> OpenCodeExplanation<E>,
) {
    fun notify(text: String) = notifyOpenCodeDirectPrompt(project, kind, text)
    if (project.isDisposed) return
    if (!TrustedProjects.isProjectTrusted(project)) {
        notify("${kind.actionName} requires a trusted IDE project. Nothing was sent.")
        return
    }
    val service = OpenCodeDirectPromptService.getInstance(project)
    val target = service.captureTarget()
    if (target == null) {
        activateOpenCodePanel(project)
        notify(
            "Open a conversation for this project and wait for it to connect, then try again. Nothing was sent.",
        )
        return
    }
    val app = ApplicationManager.getApplication()
    app.executeOnPooledThread {
        if (project.isDisposed) return@executeOnPooledThread
        val result = prepare(target)
        app.invokeLater {
            if (project.isDisposed) return@invokeLater
            when (result) {
                is OpenCodeExplanation.Failed -> notify(message(result.error))
                is OpenCodeExplanation.Ready -> {
                    if (
                        !TrustedProjects.isProjectTrusted(project) ||
                            target != service.captureTarget() ||
                            !service.send(
                                OpenCodeDirectPromptRequest(
                                    result.prompt,
                                    kind,
                                    target,
                                    result.file,
                                ),
                            )
                    ) {
                        notify(
                            "The conversation changed. Check the current conversation and try again. Nothing was sent.",
                        )
                        return@invokeLater
                    }
                    activateOpenCodePanel(project)
                }
            }
        }
    }
}

/** Immutable target captured on EDT before any worker hand-off. */
internal data class OpenCodePromptTargetSnapshot(
    val panelGeneration: Long,
    val backendId: String,
    val connection: OpenCodeServerConnection,
    val sessionID: String,
    val promptRevision: Long,
) {
    fun matches(
        backendId: String,
        connection: OpenCodeServerConnection?,
        sessionID: String?,
        promptRevision: Long,
    ): Boolean =
        this.backendId == backendId &&
            this.connection == connection &&
            this.sessionID == sessionID &&
            this.promptRevision == promptRevision
}

internal data class OpenCodeDirectPromptRequest(
    val prompt: String,
    val kind: OpenCodeDirectPromptKind,
    val target: OpenCodePromptTargetSnapshot,
    val file: OpenCodeProjectFile? = null,
) {
    override fun toString() = "OpenCodeDirectPromptRequest(kind=$kind)"
}

internal data class OpenCodeCustomCommandRequest(
    val command: ApprovedCustomCommand,
    val arguments: String,
    val target: OpenCodePromptTargetSnapshot,
    val file: OpenCodeProjectFile? = null,
    val shellConfirmed: Boolean = false,
) {
    val commandName
        get() = command.approval.name

    override fun toString() = "OpenCodeCustomCommandRequest(name=$commandName)"
}

/**
 * EDT hand-off to the panel that currently displays a conversation. Deliberately no queue: a cold
 * or replaced panel must never receive a prompt intended for an older, unverified session.
 */
@Service(Service.Level.PROJECT)
internal class OpenCodeDirectPromptService : Disposable {
    @Volatile private var handler: ((OpenCodeDirectPromptRequest) -> Boolean)? = null
    @Volatile private var customCommandHandler: ((OpenCodeCustomCommandRequest) -> Boolean)? = null
    @Volatile private var targetProvider: (() -> OpenCodePromptTargetSnapshot?)? = null
    private val available = AtomicBooleanProperty(false)

    internal fun setHandler(handler: ((OpenCodeDirectPromptRequest) -> Boolean)?) {
        this.handler = handler
    }

    internal fun setCustomCommandHandler(handler: ((OpenCodeCustomCommandRequest) -> Boolean)?) {
        customCommandHandler = handler
    }

    internal fun setTargetProvider(provider: (() -> OpenCodePromptTargetSnapshot?)?) {
        targetProvider = provider
        refreshAvailability()
    }

    internal fun captureTarget(): OpenCodePromptTargetSnapshot? =
        targetProvider?.invoke()?.takeIf {
            val server = it.connection
            OpenCodeServerProtocol.isSessionId(it.sessionID) &&
                server.wireProtocol != OpenCodeWireProtocol.UNKNOWN &&
                (server.wireProtocol != OpenCodeWireProtocol.V2_CLI ||
                    !server.locationDirectory.isNullOrBlank() && server.projectID != "global")
        }

    /** Console inlays only need a visibility flag. Always recapture the destination on click. */
    fun refreshAvailability() {
        available.set(captureTarget() != null)
    }

    fun observeAvailability(parent: Disposable, listener: (Boolean) -> Unit) {
        available.afterChange(parent, listener)
        listener(available.get())
    }

    internal fun send(request: OpenCodeDirectPromptRequest): Boolean =
        handler?.invoke(request) == true

    internal fun sendCustomCommand(request: OpenCodeCustomCommandRequest): Boolean =
        customCommandHandler?.invoke(request) == true

    override fun dispose() {
        handler = null
        customCommandHandler = null
        targetProvider = null
    }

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
    notifyOpenCode(project, kind.notificationTitle, message, type)
}

internal fun notifyOpenCodeCustomCommand(
    project: Project,
    message: String,
    type: NotificationType = NotificationType.WARNING,
) {
    notifyOpenCode(project, "OpenCode custom command", message, type)
}

internal fun notifyOpenCode(
    project: Project,
    title: String,
    message: String,
    type: NotificationType,
) {
    NotificationGroupManager.getInstance()
        .getNotificationGroup(OpenCodeServerProtocol.NOTIFICATION_GROUP_ID)
        ?.createNotification(title, message, type)
        ?.notify(project)
}
