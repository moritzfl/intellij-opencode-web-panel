package de.moritzf.opencodewebpanel.features

import com.google.gson.JsonObject
import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol

internal data class OpenCodeNotificationServerIdentity(
    val generation: Long,
    val serverUrl: String,
    val notificationEpoch: Long,
    val directory: String = "",
    val backendId: String = OpenCodeServerBackend.NATIVE_ID,
) {
    fun key(value: String) = "$backendId/$value"
}

/** Drops queued or slow notification events when their originating server is no longer current. */
internal class OpenCodeNotificationEventDispatcher(
    private val enabled: () -> Boolean,
    private val serverIdentity: (directory: String) -> OpenCodeNotificationServerIdentity?,
    private val process:
        (
            event: OpenCodeGlobalEvent,
            identity: OpenCodeNotificationServerIdentity,
        ) -> OpenCodeNotificationEventProcessor.Outcome?,
    private val dispatch:
        (
            outcome: OpenCodeNotificationEventProcessor.Outcome,
            identity: OpenCodeNotificationServerIdentity,
        ) -> Unit,
    private val executeAsync: ((() -> Unit) -> Unit),
) {
    fun eventReceived(event: OpenCodeGlobalEvent) {
        if (event.type !in OpenCodeNotificationEventProcessor.RELEVANT_EVENT_TYPES || !enabled())
            return
        val identity = serverIdentity(event.directory) ?: return
        if (event.backendId != identity.backendId) return
        executeAsync {
            if (!stillCurrent(identity, event.directory)) return@executeAsync
            val outcome = process(event, identity) ?: return@executeAsync
            if (!stillCurrent(identity, event.directory)) return@executeAsync
            dispatch(outcome, identity)
        }
    }

    private fun stillCurrent(
        identity: OpenCodeNotificationServerIdentity,
        directory: String,
    ): Boolean {
        return enabled() && serverIdentity(directory) == identity
    }
}

/** Applies ordered event outcomes on the UI thread after one final identity check. */
internal class OpenCodeNotificationOutcomeDispatcher(
    private val enabled: () -> Boolean,
    private val serverIdentity: (directory: String) -> OpenCodeNotificationServerIdentity?,
    private val notify:
        (
            payload: OpenCodeServerProtocol.SystemNotificationPayload,
            identity: OpenCodeNotificationServerIdentity,
        ) -> Unit,
    private val dismiss: (key: String) -> Unit,
    private val activeRequestKeys: (prefix: String) -> Set<String> = { emptySet() },
    private val executeOnUi: ((() -> Unit) -> Unit),
) {
    fun dispatch(
        outcome: OpenCodeNotificationEventProcessor.Outcome,
        identity: OpenCodeNotificationServerIdentity,
    ) {
        executeOnUi {
            if (!enabled() || serverIdentity(directoryFor(outcome, identity)) != identity)
                return@executeOnUi
            when (outcome) {
                is OpenCodeNotificationEventProcessor.Outcome.Notify ->
                    notify(outcome.payload, identity)
                is OpenCodeNotificationEventProcessor.Outcome.Dismiss ->
                    dismiss(identity.key(outcome.key))
            }
        }
    }

    fun reconcileRequestKeys(
        pendingKeys: Set<String>,
        identity: OpenCodeNotificationServerIdentity,
    ) {
        executeOnUi {
            if (!enabled() || serverIdentity(identity.directory) != identity) return@executeOnUi
            (activeRequestKeys(identity.key("request:")) - pendingKeys.map(identity::key).toSet())
                .forEach(dismiss)
        }
    }

    private fun directoryFor(
        outcome: OpenCodeNotificationEventProcessor.Outcome,
        identity: OpenCodeNotificationServerIdentity,
    ): String {
        return when (outcome) {
            is OpenCodeNotificationEventProcessor.Outcome.Notify -> outcome.payload.directory
            is OpenCodeNotificationEventProcessor.Outcome.Dismiss -> identity.directory
        }
    }
}

internal data class OpenCodePendingNotificationRequest(
    val directory: String,
    val type: String,
    val id: String,
    val sessionID: String,
)

internal data class OpenCodePendingNotificationLoad(
    val requests: List<OpenCodePendingNotificationRequest>,
    /** False when either endpoint failed, so absence cannot dismiss existing notifications. */
    val authoritative: Boolean,
)

/** Reconciles durable permission/question state after the global SSE stream reconnects. */
internal class OpenCodePendingNotificationReconciler(
    private val enabled: () -> Boolean,
    private val serverIdentity: (directory: String) -> OpenCodeNotificationServerIdentity?,
    private val directories: () -> List<String>,
    private val load:
        (
            identity: OpenCodeNotificationServerIdentity,
            directory: String,
        ) -> OpenCodePendingNotificationLoad,
    private val reconcileActiveRequestKeys:
        (
            pendingKeys: Set<String>,
            identity: OpenCodeNotificationServerIdentity,
        ) -> Unit,
    private val process:
        (
            event: OpenCodeGlobalEvent,
            identity: OpenCodeNotificationServerIdentity,
        ) -> OpenCodeNotificationEventProcessor.Outcome?,
    private val dispatch:
        (
            outcome: OpenCodeNotificationEventProcessor.Outcome,
            identity: OpenCodeNotificationServerIdentity,
        ) -> Unit,
    private val executeAsync: ((() -> Unit) -> Unit),
) {
    fun reconcile(backendId: String? = null) {
        if (!enabled()) return
        executeAsync {
            for (directory in directories()) {
                val identity = serverIdentity(directory) ?: continue
                if (backendId != null && identity.backendId != backendId) continue
                if (!enabled()) return@executeAsync
                val result = load(identity, directory)
                if (!stillCurrent(identity, directory)) continue
                // A disconnected or slow sibling is never authoritative for this Location.
                if (result.authoritative) {
                    val pendingKeys = result.requests.mapTo(mutableSetOf()) { "request:${it.id}" }
                    reconcileActiveRequestKeys(pendingKeys, identity)
                }
                for (request in result.requests.distinctBy { it.id }) {
                    if (!stillCurrent(identity, directory)) break
                    val properties =
                        JsonObject().apply {
                            addProperty("id", request.id)
                            addProperty("sessionID", request.sessionID)
                        }
                    val outcome =
                        process(
                            OpenCodeGlobalEvent(
                                directory = request.directory,
                                type = request.type,
                                recordId = request.id,
                                properties = properties,
                                backendId = identity.backendId,
                            ),
                            identity,
                        ) ?: continue
                    if (!stillCurrent(identity, directory)) break
                    dispatch(outcome, identity)
                }
            }
        }
    }

    private fun stillCurrent(
        identity: OpenCodeNotificationServerIdentity,
        directory: String,
    ): Boolean {
        return enabled() && serverIdentity(directory) == identity
    }
}

/** Tracks notifications under every request/session dismissal key they belong to. */
internal class OpenCodeActiveNotificationRegistry<T> {
    private val itemsByKey = mutableMapOf<String, MutableList<T>>()
    private val trackedItems = linkedSetOf<T>()

    @Synchronized
    fun track(item: T) {
        trackedItems.add(item)
    }

    @Synchronized
    fun register(key: String, item: T) {
        trackedItems.add(item)
        itemsByKey.getOrPut(key) { mutableListOf() }.add(item)
    }

    @Synchronized fun removeByKey(key: String): List<T> = itemsByKey.remove(key)?.toList().orEmpty()

    @Synchronized fun containsKey(key: String): Boolean = itemsByKey.containsKey(key)

    @Synchronized
    fun keys(prefix: String): Set<String> =
        itemsByKey.keys.filterTo(mutableSetOf()) { it.startsWith(prefix) }

    @Synchronized
    fun removeItem(item: T) {
        trackedItems.remove(item)
        val iterator = itemsByKey.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            entry.value.remove(item)
            if (entry.value.isEmpty()) iterator.remove()
        }
    }

    @Synchronized
    fun clear(): List<T> {
        val items = trackedItems.toList()
        trackedItems.clear()
        itemsByKey.clear()
        return items
    }
}

internal class OpenCodeNotificationInvalidator<T>(
    private val registry: OpenCodeActiveNotificationRegistry<T>,
    private val resetReducedState: () -> Unit,
    private val expire: (List<T>) -> Unit,
) {
    fun invalidate() {
        resetReducedState()
        expire(registry.clear())
    }
}
