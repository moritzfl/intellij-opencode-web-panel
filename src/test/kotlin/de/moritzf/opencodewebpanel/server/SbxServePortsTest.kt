package de.moritzf.opencodewebpanel.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SbxServePortsTest {
    private val fixed = SbxPortMapping("127.0.0.1", 49123, 4096, "tcp4")
    private val row =
        """{"host_ip":"127.0.0.1","host_port":49123,"sandbox_port":4096,"protocol":"tcp4"}"""
    private var listing = SbxCommandResult(0, "[$row]")
    private var status = "running"
    private var id = "owned"
    private var workspace = "/workspace"
    private var inventoryPorts = "[]"
    private var afterRemove: () -> Unit = {}
    private val writes = mutableListOf<String>()
    private val runner = SbxCommandRunner { command, _, _, _ ->
        when {
            command[1] == "ls" ->
                SbxCommandResult(
                    0,
                    """[{"id":"$id","name":"fixture","agent":"opencode","workspaces":["$workspace"],"status":"$status","ports":$inventoryPorts}]""",
                )
            "--unpublish" in command -> {
                writes += "remove ${command.last()}"
                listing = SbxCommandResult(0, "[]")
                afterRemove()
                SbxCommandResult(0, "")
            }
            "--publish" in command -> {
                writes += "publish ${command.last()}"
                SbxCommandResult(0, "")
            }
            else -> listing
        }
    }
    private val ports =
        SbxServePorts(
            runner,
            "sbx",
            SbxSandboxRecord("owned", "fixture", "opencode", "/workspace"),
        )

    @Test
    fun stoppedVmAndUnverifiedInventoryNeverProvideAPort() {
        status = "stopped"
        assertNull(ports.read())
        status = "running"
        id = "replacement"
        assertThrows(SbxCommandFailure::class.java) { ports.read() }
        id = "owned"
        workspace = "/other"
        assertThrows(SbxCommandFailure::class.java) { ports.read() }
        assertTrue(writes.isEmpty())
    }

    @Test
    fun readDistinguishesUnavailableMappingsFromAnEmptyList() {
        listing = SbxCommandResult(0, "[]")
        assertTrue(ports.read()!!.isEmpty())
        inventoryPorts = "[$row]"
        assertEquals(listOf(fixed), ports.read())
        inventoryPorts = "[]"
        for (invalid in listOf(SbxCommandResult(1, "unavailable"), SbxCommandResult(0, "{"))) {
            listing = invalid
            assertThrows(SbxCommandFailure::class.java) { ports.read() }
        }
    }

    @Test
    fun conflictingPortReportsCannotAuthorizeAnAuthenticatedProbe() {
        inventoryPorts = "[${row.replace("49123", "49124")}]"
        assertThrows(SbxCommandFailure::class.java) { ports.read() }
    }

    @Test
    fun incompleteOrAmbiguousInventoryCannotVerifyAPort() {
        for (invalid in listOf("{}", "[null]", "[$row,{}]", "[$row,$row]")) {
            inventoryPorts = invalid
            assertThrows(invalid, SbxCommandFailure::class.java) { ports.read() }
        }
        listing = SbxCommandResult(0, "[]")
        inventoryPorts = "[$row,{}]"
        assertThrows(SbxCommandFailure::class.java) { ports.read() }
    }

    @Test
    fun conflictingGuestPortsCannotShareOneTcpBindingButUdpIsIndependent() {
        val otherGuest = row.replace("4096", "9191")
        listing = SbxCommandResult(0, "[$row,$otherGuest]")
        assertThrows(SbxCommandFailure::class.java) { ports.read() }
        listing = SbxCommandResult(0, "[$row,${otherGuest.replace("tcp4", "udp4")}]")
        assertEquals(listOf(fixed), ports.read())
    }

    @Test
    fun cleanupCannotRemoveAnotherBindingAfterTheCurrentCheckChanges() {
        val other = fixed.copy(hostPort = 49124)
        val both = listOf(fixed, other)
        listing = SbxCommandResult(0, "[$row,${row.replace("49123", "49124")}]")
        var current = true
        assertNull(
            ports.retirePrevious(both, "http://127.0.0.1:49123", other.hostPort) {
                current.also { current = false }
            },
        )
        assertFalse(current)
        assertTrue(writes.isEmpty())
    }

    @Test
    fun forcedStartupRepairLeavesDualStackAndAmbiguousBindingsAlone() {
        val dual = fixed.copy(protocol = "tcp")
        for (present in listOf(listOf(dual), listOf(dual, fixed), listOf(fixed, fixed))) {
            val result = ports.publishIfMissing(present, fixed.hostPort, force = true)
            assertFalse(result.published)
            assertNotNull(result.error)
            assertTrue(writes.isEmpty())
        }
    }

    @Test
    fun startupRepairChecksTheVmAgainAfterRemovingAStaleBinding() {
        afterRemove = { id = "replacement" }
        assertThrows(SbxCommandFailure::class.java) {
            ports.publishIfMissing(listOf(fixed), fixed.hostPort, force = true)
        }
        assertEquals(listOf("remove ${SbxCli.unpublishSpec(fixed)}"), writes)
    }

    @Test
    fun startupRepairReplacesOnlyTheStaleFixedBinding() {
        val result =
            ports.publishIfMissing(
                listOf(fixed, fixed.copy(hostPort = 49124)),
                fixed.hostPort,
                force = true,
            )
        assertTrue(result.published)
        assertEquals(
            listOf(
                "remove ${SbxCli.unpublishSpec(fixed)}",
                "publish ${SbxCli.publishSpec(fixed.hostPort)}",
            ),
            writes,
        )
    }
}
