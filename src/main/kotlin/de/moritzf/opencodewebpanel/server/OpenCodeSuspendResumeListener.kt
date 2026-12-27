package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.util.messages.Topic
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Each owned server has its own check schedule. Never let another project's tick resume a turn. */
internal data class OpenCodeSuspendResume(
    val backendId: String,
    val generation: Long,
    val lastAliveMillis: Long,
    val resumedAtMillis: Long,
) {
    val gap = resumedAtMillis - lastAliveMillis

    fun matches(id: String, connection: OpenCodeServerConnection?): Boolean =
        id == backendId &&
            connection?.generation == generation &&
            connection.startedAtMillis <= lastAliveMillis
}

internal fun interface OpenCodeSuspendResumeListener {
    fun resumedFromSuspend(wake: OpenCodeSuspendResume)

    companion object {
        val TOPIC: Topic<OpenCodeSuspendResumeListener> =
            Topic.create(
                "OpenCode Web Panel suspend resume",
                OpenCodeSuspendResumeListener::class.java,
            )
    }
}

/** One clock per scheduled task. A cancelled task cannot reconnect or probe the next generation. */
internal class OpenCodeHealthCheck(
    private val backendId: String,
    private val generation: Long,
    private val connection: () -> OpenCodeServerConnection?,
    private val reconnect: (OpenCodeServerConnection) -> Unit,
    private val health: (OpenCodeServerConnection) -> Unit,
    private val publish: (OpenCodeSuspendResume) -> Unit = {
        ApplicationManager.getApplication()
            .messageBus
            .syncPublisher(OpenCodeSuspendResumeListener.TOPIC)
            .resumedFromSuspend(it)
    },
    private var lastCheckMillis: Long = System.currentTimeMillis(),
) {
    fun schedule(scheduler: ScheduledExecutorService): ScheduledFuture<*> =
        // A fixed-rate task can replay hundreds of overdue checks after an overnight sleep.
        scheduler.scheduleWithFixedDelay(
            {
                try {
                    check(System.currentTimeMillis())
                } catch (e: Exception) {
                    thisLogger().error("Error during periodic OpenCode health check: ${e.message}")
                }
            },
            OpenCodeServerProtocol.CHECK_INTERVAL_SECONDS,
            OpenCodeServerProtocol.CHECK_INTERVAL_SECONDS,
            TimeUnit.SECONDS,
        )

    fun check(now: Long) {
        val previous = lastCheckMillis
        lastCheckMillis = now
        val target = connection()?.takeIf { it.generation == generation } ?: return
        val gap =
            OpenCodeServerProtocol.detectSuspendGapMillis(
                previous,
                now,
                TimeUnit.SECONDS.toMillis(OpenCodeServerProtocol.CHECK_INTERVAL_SECONDS),
            )
        if (gap != null && target.startedAtMillis <= previous) {
            // Notify before the probe: a restart needs the full sleep gap for its lookback window.
            try {
                reconnect(target)
                if (!target.sameProcess(connection())) return
                publish(OpenCodeSuspendResume(backendId, generation, previous, now))
            } catch (e: Exception) {
                thisLogger().warn("Could not publish OpenCode suspend-resume event: ${e.message}")
            }
        }
        health(target)
    }
}
