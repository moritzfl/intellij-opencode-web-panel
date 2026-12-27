package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import de.moritzf.opencodewebpanel.server.SbxCli
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodePromptTargetTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun nativeTargetRequiresTheWholeConnectionSnapshotAndCurrentTrust() {
        val root = temp.newFolder("project").toPath().toRealPath()
        val other = temp.newFolder("other").toPath().toRealPath()
        val connection = connection(root.toString())
        val target =
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                connection,
                "ses_test",
                root.toString(),
            )!!

        assertEquals(root, target.hostIdentity)
        assertTrue(current(target, connection, root.toString()))
        assertFalse(current(target, connection, root.toString(), trusted = false))
        assertFalse(current(target, connection, root.toString(), sessionID = "ses_other"))
        assertFalse(current(target, connection, other.toString()))
        for (changed in
            listOf(
                connection.copy(locationDirectory = other.toString()),
                connection.copy(projectID = "other-project"),
                connection.copy(projectRoot = other.toString()),
                connection.copy(browserUrl = "http://other.localhost"),
                connection.copy(wireProtocol = OpenCodeWireProtocol.V1_18),
                connection.copy(version = "2.6.6"),
            )) {
            assertFalse(current(target, changed, root.toString()))
        }
    }

    @Test
    fun symlinkRetargetingInvalidatesCapturedHostIdentity() {
        val first = temp.newFolder("first").toPath().toRealPath()
        val second = temp.newFolder("second").toPath().toRealPath()
        val link = temp.getRoot().toPath().resolve("project-link")
        assumeTrue("Symbolic links are required", createLink(link, first))
        val connection = connection(first.toString())
        val target =
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                connection,
                "ses_test",
                link.toString(),
            )!!
        assertTrue(current(target, connection, link.toString()))
        assertTrue(target.sameDirectory(first.toString(), link.toString()))

        Files.delete(link)
        assumeTrue("Symbolic links are required", createLink(link, second))

        assertFalse(current(target, connection, link.toString()))
        assertFalse(target.sameDirectory(first.toString(), link.toString()))
    }

    @Test
    fun sandboxUsesLexicalGuestPathsAndStillChecksHostIdentity() {
        val root = temp.newFolder("sandbox-project").toPath().toRealPath()
        val guest = SbxCli.guestBindPath(root.toString())
        val connection = connection(guest)
        val target =
            resolveOpenCodePromptTarget("sbx:test", connection, "ses_test", root.toString())!!

        assertEquals(guest, target.mappedDirectory)
        assertTrue(target.sameDirectory(guest, "$guest/"))
        assertFalse(target.sameDirectory(guest, guest.uppercase()))
        assertTrue(current(target, connection, root.toString(), backendId = "sbx:test"))
        assertFalse(
            current(
                target,
                connection.copy(locationDirectory = "/another/workspace"),
                root.toString(),
                backendId = "sbx:test",
            ),
        )
    }

    @Test
    fun missingDirectoriesAndLocationsFailClosed() {
        val root = temp.newFolder("project").toPath().toRealPath()
        val other = temp.newFolder("other").toPath().toRealPath()
        val missing = temp.getRoot().toPath().resolve("missing")
        assertNull(
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                connection(root.toString()),
                "ses_test",
                missing.toString(),
            ),
        )
        assertNull(
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                connection(other.toString()),
                "ses_test",
                root.toString(),
            ),
        )
        assertNull(
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                connection(null),
                "ses_test",
                root.toString(),
            ),
        )

        val v1 = connection(null, OpenCodeWireProtocol.V1_18)
        val target =
            resolveOpenCodePromptTarget(
                OpenCodeServerBackend.NATIVE_ID,
                v1,
                "ses_test",
                root.toString(),
            )!!
        assertTrue(current(target, v1, root.toString()))
    }

    private fun current(
        target: OpenCodePromptTarget,
        connection: OpenCodeServerConnection,
        hostDirectory: String,
        backendId: String = OpenCodeServerBackend.NATIVE_ID,
        sessionID: String = "ses_test",
        trusted: Boolean = true,
    ) = target.isCurrent(backendId, connection, sessionID, hostDirectory, trusted)

    private fun connection(
        directory: String?,
        protocol: OpenCodeWireProtocol = OpenCodeWireProtocol.V2_CLI,
    ) =
        OpenCodeServerConnection(
            "http://127.0.0.1:4096",
            "pw",
            if (protocol == OpenCodeWireProtocol.V2_CLI) "2.6.7" else "1.18.0",
            protocol,
            7L,
            123L,
            locationDirectory = directory,
            projectID = if (protocol == OpenCodeWireProtocol.V2_CLI) "project" else null,
            projectRoot = directory,
            browserUrl = "http://ocwp-test.localhost",
        )

    private fun createLink(link: Path, target: Path): Boolean =
        try {
            Files.createSymbolicLink(link, target)
            true
        } catch (_: UnsupportedOperationException) {
            false
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
}
