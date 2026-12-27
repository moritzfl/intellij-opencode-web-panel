package de.moritzf.opencodewebpanel.ui

import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import de.moritzf.opencodewebpanel.server.SbxSandboxRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeRuntimeDialogsTest {
    @Test
    fun resetDistinguishesReusingConversationsFromLeavingThemOnDisk() {
        val spec = SbxLaunchSpec.defaults("/example/project").copy(useSandbox = true)
        val store = SbxCli.sandboxPersistDataHome(spec.name)
        val record =
            SbxSandboxRecord(
                "fixture-id",
                spec.name,
                SbxCli.AGENT,
                spec.canonicalDirectory,
                createSnapshot = SbxCli.createSnapshot("4g", "2", true, listOf(store)),
                sessionStoreLinked = true,
            )
        val reuse = sandboxSessionRetentionSummary(record, spec)
        assertTrue(reuse, reuse.contains("reuse"))
        val disable =
            sandboxSessionRetentionSummary(record, spec.copy(persistSandboxSessions = false))
        assertTrue(disable, disable.contains(store))
        assertTrue(disable, disable.contains("only in the new VM"))
        val changed = sandboxSessionRetentionSummary(record, spec.copy(name = "other"))
        assertTrue(changed, changed.contains(store))
        assertTrue(changed, changed.contains(SbxCli.sandboxPersistDataHome("other")))
        val uncertain =
            sandboxSessionRetentionSummary(record.copy(sessionStoreLinked = false), spec)
        assertTrue(uncertain, uncertain.contains("unknown"))
        val adopted =
            sandboxSessionRetentionSummary(record.copy(adopted = true), spec.copy(name = "next-vm"))
        assertTrue(adopted, adopted.contains(record.name) && adopted.contains("next-vm"))
        assertTrue(adopted, adopted.contains("unknown"))
    }

    @Test
    fun pinnedImagesNeverOfferResetAsAnUpdateEvenWithACachedNewerRelease() {
        val upgradeOnly = listOf("Upgrade in Sandbox", "Cancel")
        assertEquals(upgradeOnly, openCodeSandboxUpdateButtons("2.4.0", "2.3.1", "Cancel").toList())
        assertEquals(upgradeOnly, openCodeSandboxUpdateButtons(null, null, "Cancel").toList())
        assertEquals(
            listOf("Upgrade in Sandbox", "Reset Sandbox", "Cancel"),
            openCodeSandboxUpdateButtons("2.4.0", null, "Cancel").toList(),
        )
    }

    @Test
    fun sandboxUpdateNamesWhatEachChoiceInstallsAndDrops() {
        assertEquals(
            "OpenCode 2.3.1 is available. This sandbox runs 2.2.7.\n\n" +
                "Upgrade in Sandbox installs OpenCode 2.3.1 inside this VM with OpenCode's own " +
                "installer and restarts OpenCode. The VM and sessions stay; a later Reset Sandbox " +
                "returns to Docker's image.\n\n" +
                "Reset Sandbox recreates the VM from Docker's OpenCode image, which has OpenCode " +
                "2.3.0. Recreating the sandbox deletes installed packages, sandbox-specific secrets and other VM-only data. Retention.",
            openCodeSandboxUpdateMessage("2.2.7", "2.3.1", "2.3.0", "Retention."),
        )
        assertEquals(
            "OpenCode 2.3.1 is available. This sandbox runs 2.3.0.\n\n" +
                "Upgrade in Sandbox installs OpenCode 2.3.1 inside this VM with OpenCode's own " +
                "installer and restarts OpenCode. The VM and sessions stay; a later Reset Sandbox " +
                "returns to Docker's image.\n\n" +
                "Docker's OpenCode image has no newer release yet, so Reset Sandbox would not " +
                "update OpenCode.",
            openCodeSandboxUpdateMessage("2.3.0", "2.3.1", null, "Retention."),
        )
        assertTrue(
            openCodeSandboxUpdateMessage(
                    "2.2.7",
                    "2.3.1",
                    null,
                    "Retention.",
                    pinnedImage = "2.2.7",
                )
                .endsWith(
                    "This project pins Docker's OpenCode image to 2.2.7, so Reset Sandbox would not update OpenCode.",
                ),
        )
    }

    @Test
    fun serversRestartMessageCountsOnlyAffectedRunningServers() {
        assertNull("Nothing running: no prompt", openCodeServersRestartMessage(0, 0))
        assertEquals(
            "Applying restarts the running OpenCode server (1 Dedicated Server) in all open projects. " +
                "Agent work in progress is interrupted; conversations are kept.",
            openCodeServersRestartMessage(1, 0),
        )
        assertTrue(
            openCodeServersRestartMessage(2, 1)!!.startsWith(
                "Applying restarts 3 running OpenCode servers (2 Dedicated Server, 1 Docker Sandbox)",
            ),
        )
    }
}
