package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeGlobalEvent

/** Drops queued or slow notification events when their originating server is no longer current. */
internal class OpenCodeNotificationEventDispatcher(
    private val enabled: (OpenCodeNotificationServerIdentity) -> Boolean,
    private val serverIdentity: (backendId: String) -> OpenCodeNotificationServerIdentity?,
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
        if (event.type !in OpenCodeNotificationEventProcessor.RELEVANT_EVENT_TYPES) return
        val identity = serverIdentity(event.backendId) ?: return
        if (
            !enabled(identity) ||
                event.backendId != identity.backendId ||
                !identity.owns(event.directory)
        )
            return
        executeAsync {
            if (!stillCurrent(identity)) return@executeAsync
            val outcome =
                process(event.copy(directory = identity.directory), identity) ?: return@executeAsync
            if (!stillCurrent(identity)) return@executeAsync
            dispatch(outcome, identity)
        }
    }

    private fun stillCurrent(identity: OpenCodeNotificationServerIdentity) =
        enabled(identity) && serverIdentity(identity.backendId) == identity
}

/** Applies ordered event outcomes on the UI thread after one final identity check. */
internal class OpenCodeNotificationOutcomeDispatcher(
    private val enabled: (OpenCodeNotificationServerIdentity) -> Boolean,
    private val serverIdentity: (backendId: String) -> OpenCodeNotificationServerIdentity?,
    /** Resolve eligible projects on the worker; only the returned action may touch the UI. */
    private val prepareNotification:
        (
            notification: OpenCodeNotificationEventProcessor.Outcome.Notify,
            identity: OpenCodeNotificationServerIdentity,
        ) -> (() -> Unit)?,
    private val dismiss: (key: String) -> Unit,
    private val activeRequestKeys: (prefix: String) -> Set<String> = { emptySet() },
    private val executeOnUi: ((() -> Unit) -> Unit),
) {
    fun dispatch(
        outcome: OpenCodeNotificationEventProcessor.Outcome,
        identity: OpenCodeNotificationServerIdentity,
    ) {
        val apply =
            when (outcome) {
                is OpenCodeNotificationEventProcessor.Outcome.Notify -> {
                    if (!identity.owns(outcome.payload.directory)) return
                    prepareNotification(outcome, identity) ?: return
                }
                is OpenCodeNotificationEventProcessor.Outcome.Dismiss -> { ->
                    dismiss(identity.key(outcome.key))
                }
            }
        executeOnUi {
            if (!enabled(identity) || serverIdentity(identity.backendId) != identity)
                return@executeOnUi
            apply()
        }
    }

    fun reconcileRequestKeys(
        pendingKeys: Set<String>,
        identity: OpenCodeNotificationServerIdentity,
    ) {
        executeOnUi {
            if (!enabled(identity) || serverIdentity(identity.backendId) != identity)
                return@executeOnUi
            (activeRequestKeys(identity.key("request:")) - pendingKeys.map(identity::key).toSet())
                .forEach(dismiss)
        }
    }
}

internal data class OpenCodePendingNotificationRequest(
    val type: String,
    val id: String,
    val sessionID: String,
    val reviewable: Boolean = false,
)

internal data class OpenCodePendingNotificationLoad(
    val requests: List<OpenCodePendingNotificationRequest>,
    /** False when either endpoint failed, so absence cannot dismiss existing notifications. */
    val authoritative: Boolean,
)

/** Reconciles durable permission/question state after the global SSE stream reconnects. */
internal class OpenCodePendingNotificationReconciler(
    private val enabled: () -> Boolean,
    private val serverIdentity: (backendId: String) -> OpenCodeNotificationServerIdentity?,
    private val backendIds: () -> Set<String>,
    private val load: (OpenCodeNotificationServerIdentity) -> OpenCodePendingNotificationLoad,
    private val reconcileActiveRequestKeys:
        (
            pendingKeys: Set<String>,
            identity: OpenCodeNotificationServerIdentity,
        ) -> Unit,
    private val process:
        (
            request: OpenCodePendingNotificationRequest,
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
            for (id in backendId?.let { setOf(it) } ?: backendIds()) {
                if (!enabled()) return@executeAsync
                val identity = serverIdentity(id)?.takeIf { it.backendId == id } ?: continue
                val result = load(identity)
                if (!stillCurrent(identity)) continue
                // A disconnected or slow sibling is never authoritative for this Location.
                if (result.authoritative) {
                    val pendingKeys = result.requests.mapTo(mutableSetOf()) { "request:${it.id}" }
                    reconcileActiveRequestKeys(pendingKeys, identity)
                }
                for (request in result.requests.distinctBy { it.id }) {
                    if (!stillCurrent(identity)) break
                    val outcome = process(request, identity) ?: continue
                    if (!stillCurrent(identity)) break
                    dispatch(outcome, identity)
                }
            }
        }
    }

    private fun stillCurrent(identity: OpenCodeNotificationServerIdentity) =
        enabled() && serverIdentity(identity.backendId) == identity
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
