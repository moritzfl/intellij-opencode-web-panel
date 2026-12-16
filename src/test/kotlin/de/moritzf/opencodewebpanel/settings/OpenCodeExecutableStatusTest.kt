package de.moritzf.opencodewebpanel.settings

import de.moritzf.opencodewebpanel.server.OpenCodeExecutableProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeExecutableStatusTest {
    @Test
    fun openCodeStatusNamesTheExecutableOrWhatIsWrong() {
        assertEquals(
            ExecutableStatus("OpenCode 2.1.2 · /bin/opencode", false),
            openCodeExecutableStatus(OpenCodeExecutableProbe("/bin/opencode", "2.1.2"), false, ""),
        )
        assertEquals(
            ExecutableStatus("/bin/opencode", false),
            openCodeExecutableStatus(OpenCodeExecutableProbe("/bin/opencode", null), true, "x"),
        )
        assertEquals(
            ExecutableStatus("Not found or not executable: /nope", true),
            openCodeExecutableStatus(OpenCodeExecutableProbe(null, null), true, "/nope"),
        )
        assertTrue(openCodeExecutableStatus(OpenCodeExecutableProbe(null, null), false, "").problem)
        assertTrue(
            "An executable that does not answer --version is flagged",
            openCodeExecutableStatus(
                    OpenCodeExecutableProbe("/bin/opencode", null, failed = true),
                    true,
                    "/bin/opencode",
                )
                .problem,
        )
        assertEquals(
            ExecutableStatus(
                "/A/OpenCode.app/Contents/MacOS/OpenCode is the Desktop launcher. " +
                    "Choose Auto detect or its bundled opencode-cli executable.",
                true,
            ),
            openCodeExecutableStatus(
                OpenCodeExecutableProbe(
                    "/A/OpenCode.app/Contents/MacOS/OpenCode",
                    null,
                    desktopApp = true,
                ),
                true,
                "x",
            ),
        )
    }

    @Test
    fun sandboxPrerequisitesNameWhatIsMissing() {
        val installed = OpenCodeExecutableProbe("/bin/sbx", "0.53.0")
        assertEquals(
            ExecutableStatus("This computer: sbx 0.53.0 · network policy set up", false),
            sandboxPrerequisitesText(installed, SbxPolicyStatus.PRESENT),
        )
        assertEquals(
            ExecutableStatus("This computer: sbx not found", true),
            sandboxPrerequisitesText(OpenCodeExecutableProbe(null, null), null),
        )
        assertEquals(
            ExecutableStatus("This computer: sbx 0.53.0 · could not check network policy", true),
            sandboxPrerequisitesText(installed, SbxPolicyStatus.UNKNOWN),
        )
        assertEquals(
            ExecutableStatus("This computer: sbx 0.53.0 · no network policy yet", true),
            sandboxPrerequisitesText(installed, SbxPolicyStatus.ABSENT),
        )
        assertTrue(
            sandboxPrerequisitesText(OpenCodeExecutableProbe("/bin/sbx", "0.48.0", true), null)
                .text
                .contains("sbx 0.48.0 is too old (needs 0.51.0)"),
        )
    }

    @Test
    fun missingSbxIsOnlyAProblemWhenAPathWasGiven() {
        assertFalse(sbxExecutableStatus(OpenCodeExecutableProbe(null, null), false, "").problem)
        assertTrue(sbxExecutableStatus(OpenCodeExecutableProbe(null, null), true, "/x").problem)
        val old =
            sbxExecutableStatus(OpenCodeExecutableProbe("/bin/sbx", "0.48.0", true), false, "")
        assertTrue(old.problem)
        assertTrue(old.text, old.text.contains("need sbx 0.51.0 or later"))
    }
}
