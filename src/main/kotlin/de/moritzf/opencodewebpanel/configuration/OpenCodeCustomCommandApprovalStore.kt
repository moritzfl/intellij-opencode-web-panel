package de.moritzf.opencodewebpanel.configuration

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

@State(
    name = "OpenCodeWebPanelCustomCommandApprovals",
    storages =
        [Storage("opencode-web-panel-command-approvals.xml", roamingType = RoamingType.DISABLED)],
)
@Service(Service.Level.APP)
internal class OpenCodeCustomCommandApprovalStore :
    PersistentStateComponent<OpenCodeCustomCommandApprovalStore> {
    private val lock = Any()
    var approvals: MutableMap<String, String> = HashMap()
    var audit: MutableList<OpenCodeCustomCommandAuditEventBean> = ArrayList()

    override fun getState(): OpenCodeCustomCommandApprovalStore =
        OpenCodeCustomCommandApprovalStore().also { snapshot ->
            synchronized(lock) {
                snapshot.approvals = HashMap(approvals)
                snapshot.audit = audit.map { it.copy() }.toCollection(ArrayList())
            }
        }

    override fun loadState(state: OpenCodeCustomCommandApprovalStore) {
        synchronized(lock) {
            approvals =
                HashMap(
                    state.approvals.filter { (key, value) ->
                        key.length in 1..320 &&
                            value.length == 64 &&
                            value.all { it in '0'..'9' || it in 'a'..'f' }
                    },
                )
            audit =
                state.audit
                    .filter(OpenCodeCustomCommandAuditEventBean::isValid)
                    .takeLast(MAX_AUDIT_EVENTS)
                    .map { it.copy() }
                    .toCollection(ArrayList())
        }
    }

    fun isApproved(approval: OpenCodeCustomCommandApproval): Boolean =
        synchronized(lock) { approvals[approval.key] == approval.fingerprint }

    fun hasApprovals(): Boolean = synchronized(lock) { approvals.isNotEmpty() }

    /** Menu updates only need to read files for commands already approved in this directory. */
    fun approvedAt(locationKey: String): List<OpenCodeCustomCommandApproval> =
        synchronized(lock) {
            val prefix = "$locationKey:"
            approvals
                .mapNotNull { (key, fingerprint) ->
                    if (!key.startsWith(prefix)) return@mapNotNull null
                    val name = key.removePrefix(prefix)
                    if (!OpenCodeCustomCommandSource.validName(name)) return@mapNotNull null
                    OpenCodeCustomCommandApproval(locationKey, name, fingerprint)
                }
                .sortedBy { it.name }
        }

    fun approve(approval: OpenCodeCustomCommandApproval) {
        synchronized(lock) { approvals[approval.key] = approval.fingerprint }
    }

    fun revoke(locationKey: String, name: String) {
        synchronized(lock) { approvals.remove("$locationKey:$name") }
    }

    fun recordAudit(
        approval: OpenCodeCustomCommandApproval?,
        locationKey: String,
        name: String,
        outcome: OpenCodeCustomCommandSendResult,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            val event =
                OpenCodeCustomCommandAuditEventBean.from(
                    approval,
                    locationKey,
                    name,
                    outcome,
                    nowMillis,
                )
            if (event.isValid()) {
                audit += event
                if (audit.size > MAX_AUDIT_EVENTS) {
                    audit.subList(0, audit.size - MAX_AUDIT_EVENTS).clear()
                }
            }
        }
    }

    companion object {
        private const val MAX_AUDIT_EVENTS = 100

        fun getInstance(): OpenCodeCustomCommandApprovalStore =
            ApplicationManager.getApplication()
                .getService(OpenCodeCustomCommandApprovalStore::class.java)
    }
}

/**
 * Preflight, dispatch, notifications and the local audit share one outcome. Failure names persist.
 */
internal sealed interface OpenCodeCustomCommandSendResult {
    data object Sent : OpenCodeCustomCommandSendResult

    enum class Failure : OpenCodeCustomCommandSendResult {
        NOT_DISCOVERED,
        SOURCE_CHANGED,
        APPROVAL_REQUIRED,
        WORKSPACE_CHANGED,
        INVALID_REQUEST,
        UNSUPPORTED_SERVER,
        COMMAND_CHECK_FAILED,
        SESSION_NOT_VERIFIED,
        PROMPT_NOT_CONFIRMED,
    }

    val auditName: String
        get() =
            when (this) {
                Sent -> "SENT"
                is Failure -> name
            }
}

/**
 * Persist only these fields. Never include source, arguments, paths, session IDs or server URLs.
 */
internal class OpenCodeCustomCommandAuditEventBean {
    var timestampMillis: Long = 0
    var locationKey: String = ""
    var name: String = ""
    var fingerprint: String = ""
    var outcome: String = ""

    fun copy() =
        OpenCodeCustomCommandAuditEventBean().also {
            it.timestampMillis = timestampMillis
            it.locationKey = locationKey
            it.name = name
            it.fingerprint = fingerprint
            it.outcome = outcome
        }

    fun isValid() =
        timestampMillis > 0 &&
            locationKey.length == 64 &&
            locationKey.all { it in '0'..'9' || it in 'a'..'f' } &&
            OpenCodeCustomCommandSource.validName(name) &&
            (fingerprint.isEmpty() ||
                (fingerprint.length == 64 &&
                    fingerprint.all { it in '0'..'9' || it in 'a'..'f' })) &&
            (outcome == OpenCodeCustomCommandSendResult.Sent.auditName ||
                OpenCodeCustomCommandSendResult.Failure.entries.any { it.name == outcome })

    companion object {
        fun from(
            approval: OpenCodeCustomCommandApproval?,
            locationKey: String,
            name: String,
            outcome: OpenCodeCustomCommandSendResult,
            nowMillis: Long,
        ) =
            OpenCodeCustomCommandAuditEventBean().apply {
                timestampMillis = nowMillis
                this.locationKey = locationKey
                this.name = name
                fingerprint = approval?.fingerprint.orEmpty()
                this.outcome = outcome.auditName
            }
    }
}
