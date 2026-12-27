package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.RoamingType
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage

@State(
    name = "OpenCodeWebPanelSbxSandboxes",
    storages = [Storage("opencode-web-panel-sbx.xml", roamingType = RoamingType.DISABLED)],
)
@Service(Service.Level.APP)
internal class SbxSandboxRecordStore : PersistentStateComponent<SbxSandboxRecordStore> {
    var records: MutableMap<String, SbxSandboxRecordBean> = HashMap()

    /** Directory → [SbxExposure.fingerprint] the user allowed for this sandbox. */
    var acknowledgedExposure: MutableMap<String, String> = HashMap()
    private val lock = Any()

    override fun getState(): SbxSandboxRecordStore {
        val snapshot = SbxSandboxRecordStore()
        synchronized(lock) {
            snapshot.records = HashMap()
            records.forEach { (key, value) -> snapshot.records[key] = value.copy() }
            snapshot.acknowledgedExposure = HashMap(acknowledgedExposure)
        }
        return snapshot
    }

    override fun loadState(state: SbxSandboxRecordStore) {
        synchronized(lock) {
            records = HashMap()
            state.records.forEach { (key, value) ->
                if (key.isBlank() || !value.hasValidIdentity()) return@forEach
                records[key] = value.copy()
            }
            acknowledgedExposure =
                HashMap(
                    state.acknowledgedExposure.filter { (key, value) ->
                        key.isNotBlank() && value.isNotBlank()
                    },
                )
        }
    }

    fun recordFor(canonicalDirectory: String): SbxSandboxRecord? {
        val key = OpenCodeServerProtocol.filesystemPathKey(canonicalDirectory) ?: canonicalDirectory
        return synchronized(lock) { records[key]?.toRecord() }
    }

    /** Directory that owns [sandboxId], if any. */
    fun directoryForSandboxId(sandboxId: String): String? {
        if (sandboxId.isBlank()) return null
        return synchronized(lock) {
            records.entries.firstOrNull { it.value.sandboxId == sandboxId }?.value?.workspace
        }
    }

    fun isExposureAcknowledged(canonicalDirectory: String, fingerprint: String): Boolean {
        if (fingerprint.isBlank()) return true
        val key = OpenCodeServerProtocol.filesystemPathKey(canonicalDirectory) ?: canonicalDirectory
        return synchronized(lock) { acknowledgedExposure[key] == fingerprint }
    }

    fun acknowledgeExposure(canonicalDirectory: String, fingerprint: String) {
        val key = OpenCodeServerProtocol.filesystemPathKey(canonicalDirectory) ?: canonicalDirectory
        synchronized(lock) {
            if (fingerprint.isBlank()) acknowledgedExposure.remove(key)
            else acknowledgedExposure[key] = fingerprint
        }
    }

    fun save(canonicalDirectory: String, record: SbxSandboxRecord) {
        val key = OpenCodeServerProtocol.filesystemPathKey(canonicalDirectory) ?: canonicalDirectory
        synchronized(lock) { records[key] = SbxSandboxRecordBean.from(record) }
    }

    /** A slow CLI completion must not overwrite ownership established in the meantime. */
    fun replaceIfCurrent(
        canonicalDirectory: String,
        expected: SbxSandboxRecord?,
        replacement: SbxSandboxRecord?,
    ): Boolean {
        val key = OpenCodeServerProtocol.filesystemPathKey(canonicalDirectory) ?: canonicalDirectory
        synchronized(lock) {
            if (records[key]?.toRecord() != expected) return false
            // Two projects can finish verifying the same unowned VM at the same time.
            if (
                replacement != null &&
                    records.any { (directory, record) ->
                        directory != key && record.sandboxId == replacement.sandboxId
                    }
            )
                return false
            if (replacement == null) records.remove(key)
            else records[key] = SbxSandboxRecordBean.from(replacement)
            return true
        }
    }

    fun remove(canonicalDirectory: String) {
        val key = OpenCodeServerProtocol.filesystemPathKey(canonicalDirectory) ?: canonicalDirectory
        synchronized(lock) { records.remove(key) }
    }

    companion object {
        fun getInstance(): SbxSandboxRecordStore {
            return ApplicationManager.getApplication().getService(SbxSandboxRecordStore::class.java)
        }
    }
}

internal class SbxSandboxRecordBean {
    var sandboxId: String = ""
    var name: String = ""
    var agent: String = ""
    var workspace: String = ""
    var kits: String = ""
    var shareHostConfig: Boolean = false
    var hostPort: Int = 0
    var createSnapshot: String = ""
    var adopted: Boolean = false
    var openCodeImage: String = ""
    var sessionStoreLinked: Boolean = false

    fun copy(): SbxSandboxRecordBean {
        return SbxSandboxRecordBean().also {
            it.sandboxId = sandboxId
            it.name = name
            it.agent = agent
            it.workspace = workspace
            it.kits = kits
            it.shareHostConfig = shareHostConfig
            it.hostPort = hostPort
            it.createSnapshot = createSnapshot
            it.adopted = adopted
            it.openCodeImage = openCodeImage
            it.sessionStoreLinked = sessionStoreLinked
        }
    }

    internal fun hasValidIdentity() =
        SbxCli.isValidSandboxId(sandboxId) &&
            SbxCli.isValidSandboxName(name) &&
            workspace.isNotBlank()

    fun toRecord(): SbxSandboxRecord? {
        if (!hasValidIdentity()) return null
        return SbxSandboxRecord(
            sandboxId = sandboxId,
            name = name,
            agent = agent.ifBlank { SbxCli.AGENT },
            workspace = workspace,
            kits = SbxCli.normalizeLineList(kits),
            shareHostConfig = shareHostConfig,
            hostPort = hostPort.takeIf { it in 1..65535 },
            createSnapshot = createSnapshot,
            adopted = adopted,
            openCodeImage = openCodeImage,
            sessionStoreLinked = sessionStoreLinked,
        )
    }

    companion object {
        fun from(record: SbxSandboxRecord): SbxSandboxRecordBean {
            return SbxSandboxRecordBean().also {
                it.sandboxId = record.sandboxId
                it.name = record.name
                it.agent = record.agent
                it.workspace = record.workspace
                it.kits = record.kits
                it.shareHostConfig = record.shareHostConfig
                it.hostPort = record.hostPort ?: 0
                it.createSnapshot = record.createSnapshot
                it.adopted = record.adopted
                it.openCodeImage = record.openCodeImage
                it.sessionStoreLinked = record.sessionStoreLinked
            }
        }
    }
}
