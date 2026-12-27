package de.moritzf.opencodewebpanel.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SbxDiagnosticsTest {
    @Test
    fun persistedOwnershipCannotSupplyInvalidNamesOrIdsToDiagnosticsOrCommands() {
        val directory = "/example/project"
        val legacy = SbxSandboxRecord("fixture_id", "legacy.name", "", directory)
        val store = SbxSandboxRecordStore()
        for (invalid in listOf(legacy.copy(name = "../other"), legacy.copy(sandboxId = "bad id"))) {
            store.save(directory, invalid)
            assertNull(store.recordFor(directory))
            val restored = SbxSandboxRecordStore().apply { loadState(store.getState()) }
            assertNull(restored.recordFor(directory))
            assertNull(restored.directoryForSandboxId(invalid.sandboxId))
        }
        store.save(directory, legacy)
        val restored = SbxSandboxRecordStore().apply { loadState(store.getState()) }
        assertEquals(legacy.copy(agent = SbxCli.AGENT), restored.recordFor(directory))
    }

    @Test
    fun aReadOnlyOrAmbiguousStoreCannotPromiseThatResetKeepsConversations() {
        val name = "ide-ocwp-test"
        val host = SbxCli.sandboxPersistDataHome(name)
        for (paths in
            listOf(listOf("$host:ro"), listOf(host, "$host:ro"), listOf(host, "$host/."))) {
            val record =
                SbxSandboxRecord(
                    "fixture-id",
                    name,
                    "opencode",
                    "/tmp/project",
                    createSnapshot = SbxCli.createSnapshot("4g", "2", true, paths),
                    sessionStoreLinked = true,
                )
            val status = SbxDiagnosticsSnapshot.from(name, record, false, null, null)
            assertTrue(paths.toString(), status.persistActive != true)
            assertTrue(status.format(), status.format().contains("Reset Sandbox deletes"))
        }
    }

    @Test
    fun retentionNeedsALinkVerifiedForThisVmEvenAfterReloadingTheIde() {
        val name = "ide-ocwp-record"
        val host = SbxCli.sandboxPersistDataHome(name)
        val record =
            SbxSandboxRecord(
                "fixture-id",
                name,
                "opencode",
                "/tmp/project",
                createSnapshot = SbxCli.createSnapshot("4g", "2", true, listOf(host)),
            )
        val store = SbxSandboxRecordStore()
        assertNull(SbxCli.recordHasPersistMount(record, host))
        store.save(record.workspace, record.copy(sessionStoreLinked = true))
        val restored = SbxSandboxRecordStore().apply { loadState(store.getState()) }
        val verified = checkNotNull(restored.recordFor(record.workspace))
        assertEquals(true, SbxCli.recordHasPersistMount(verified, host))
        assertNull(SbxCli.recordHasPersistMount(verified, "$host-elsewhere"))
        assertNull(SbxCli.recordHasPersistMount(verified.copy(adopted = true), host))
    }

    @Test
    fun formatsOwnedPersistAndForeignStates() {
        val persistHost = SbxCli.sandboxPersistDataHome("ide-ocwp-x")
        val owned =
            SbxDiagnosticsSnapshot.from(
                "ide-ocwp-x",
                SbxSandboxRecord(
                    "abc123456789",
                    "ide-ocwp-x",
                    "opencode",
                    "/tmp/p",
                    createSnapshot = SbxCli.createSnapshot("4g", "2", true, listOf(persistHost)),
                    sessionStoreLinked = true,
                ),
                foreign = false,
                serverUrl = "http://127.0.0.1:4096",
                version = "1.18.25",
            )
        assertEquals(SbxOwnership.OWNED, owned.ownership)
        assertEquals(true, owned.persistActive)
        assertEquals(
            "Sandbox: ide-ocwp-x (abc12345), created by the plugin\n" +
                "Server: http://127.0.0.1:4096\n" +
                "OpenCode: 1.18.25\n" +
                "Conversations: kept on this computer: $persistHost",
            owned.format(),
        )

        val adopted =
            SbxDiagnosticsSnapshot.from(
                "ide-ocwp-x",
                SbxSandboxRecord("id", "custom", "opencode", "/tmp/p", adopted = true),
                foreign = false,
                serverUrl = null,
                version = null,
            )
        assertEquals(SbxOwnership.ADOPTED, adopted.ownership)
        assertNull(adopted.persistActive)
        assertTrue(adopted.format().contains("Conversations: storage unknown"))

        val stale = SbxSandboxRecord("stale-id", "old-name", "opencode", "/tmp/p")
        val foreign = SbxDiagnosticsSnapshot.from("ide-ocwp-x", stale, true, null, null)
        assertEquals(SbxOwnership.FOREIGN, foreign.ownership)
        assertTrue(foreign.format().contains("ide-ocwp-x"))
        assertFalse(foreign.format().contains("old-name"))
        assertFalse(foreign.format().contains("Conversations:"))
        val legacy = SbxDiagnosticsSnapshot.from("ide-ocwp-x", stale, false, null, null)
        assertTrue(legacy.format().contains("Conversations: storage unknown"))
        val vmOnly =
            stale.copy(createSnapshot = SbxCli.createSnapshot("4g", "2", true, emptyList()))
        val pending = SbxDiagnosticsSnapshot.from("ide-ocwp-x", vmOnly, false, null, null)
        assertTrue(pending.format().contains("Reset Sandbox deletes them"))
        val none = SbxDiagnosticsSnapshot.from("ide-ocwp-x", null, false, null, null)
        assertEquals(SbxOwnership.NONE, none.ownership)
        val persistOff =
            SbxDiagnosticsSnapshot.from(
                "ide-ocwp-x",
                null,
                false,
                null,
                null,
                persistEnabled = false,
            )
        assertTrue(persistOff.format().endsWith("Conversations: will be stored only in the VM"))
    }
}
