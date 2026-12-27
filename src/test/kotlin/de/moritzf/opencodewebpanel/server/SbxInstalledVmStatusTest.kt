package de.moritzf.opencodewebpanel.server

import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SbxInstalledVmStatusTest {
    @Test
    fun pendingWhenCreateSnapshotDiffers() {
        val spec =
            SbxLaunchSpec.defaults("/tmp/p", hostPort = OpenCodeSettingsState().hostPortOrNull())
                .copy(memory = "8g", useSandbox = true)
        val record =
            SbxSandboxRecord(
                "id",
                "ide-ocwp-x",
                "opencode",
                "/tmp/p",
                createSnapshot = SbxCli.createSnapshot("4g", "2", true, emptyList()),
            )
        val statuses = SbxInstalledVmStatus.settings(spec, record)
        assertTrue(statuses.single { it.label == "Memory" }.pending)
        assertFalse(statuses.single { it.label == "CPUs" }.pending)
        val hint = SbxInstalledVmStatus.hint(statuses)
        assertTrue(hint!!.contains("Memory"))
        assertTrue(hint.contains("Reset Sandbox"))
    }

    @Test
    fun onlyARecordedKitCanShowAPendingVersionSwitch() {
        val spec = SbxLaunchSpec.defaults("/project").copy(useSandbox = true)
        val record = SbxSandboxRecord("id", spec.name, "opencode", "/project")
        fun hint(image: String) =
            SbxInstalledVmStatus.hint(
                SbxInstalledVmStatus.settings(spec, record.copy(openCodeImage = image)),
            )
        assertNull(hint(""))
        assertNull(hint(SbxCli.V1_KIT))
        val pending = "Pending until Reset Sandbox: OpenCode kit (installed 2.x, desired 1.x)"
        assertEquals(pending, hint(SbxCli.AGENT))
        assertEquals(pending, hint(SbxCli.agentFor(SbxOpenCodeVersion.V2, "2.6.7")))
    }

    @Test
    fun aPendingNameChangeIdentifiesBothSandboxesIncludingAdoptedVms() {
        val spec = SbxLaunchSpec.defaults("/project").copy(name = "next-vm", useSandbox = true)
        val record = SbxSandboxRecord("id", "current-vm", SbxCli.AGENT, "/project")
        for (adopted in listOf(false, true)) {
            val statuses = SbxInstalledVmStatus.settings(spec, record.copy(adopted = adopted))
            val hint = checkNotNull(SbxInstalledVmStatus.hint(statuses, adopted))
            assertTrue(hint, hint.contains("current-vm"))
            assertTrue(hint, hint.contains("next-vm"))
            assertTrue(hint, hint.contains("Reset Sandbox"))
        }
    }

    @Test
    fun adoptedHintIgnoresSnapshot() {
        val spec =
            SbxLaunchSpec.defaults("/tmp/p", hostPort = OpenCodeSettingsState().hostPortOrNull())
        assertEquals(
            "Adopted sandbox: create-time settings are unknown until Reset Sandbox.",
            SbxInstalledVmStatus.hint(SbxInstalledVmStatus.settings(spec, null), adopted = true),
        )
        assertNull(SbxInstalledVmStatus.hint(SbxInstalledVmStatus.settings(spec, null)))
    }
}
