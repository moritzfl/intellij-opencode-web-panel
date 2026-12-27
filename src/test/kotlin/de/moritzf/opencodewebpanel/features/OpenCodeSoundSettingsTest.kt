package de.moritzf.opencodewebpanel.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeSoundSettingsTest {

    @Test
    fun unknownBrowserStateIsSilentAndAnEmptySoundDocumentUsesDefaults() {
        assertNull(OpenCodeAlertPreferences.parse("{}")?.sounds)
        assertNull(OpenCodeAlertPreferences.parse("not json"))
        assertNull(
            OpenCodeAlertPreferences.parse("""{"sounds":{},"open":["${"x".repeat(131072)}"]}"""),
        )
        val settings = checkNotNull(OpenCodeAlertPreferences.parse("""{"sounds":{}}""")?.sounds)
        assertTrue(settings.agentEnabled)
        assertTrue(settings.permissionsEnabled)
        assertFalse(settings.questionsEnabled)
        assertTrue(settings.errorsEnabled)
        assertEquals(OpenCodeSoundSettings.DEFAULT_AGENT, settings.agent)
        assertEquals(OpenCodeSoundSettings.DEFAULT_PERMISSIONS, settings.permissions)
        assertEquals(OpenCodeSoundSettings.DEFAULT_ERRORS, settings.errors)
    }

    @Test
    fun readsOnlyExplicitSoundSettingsFromThePanel() {
        val report =
            """
            {
              "sounds":{"agentEnabled":false,"agent":"alert-03","permissionsEnabled":true,
                "permissions":"yup-02","questionsEnabled":true,"errorsEnabled":false,"errors":"nope-01"}
            }
            """
                .trimIndent()
        val settings = checkNotNull(OpenCodeAlertPreferences.parse(report)?.sounds)
        assertFalse(settings.agentEnabled)
        assertEquals("alert-03", settings.agent)
        assertTrue(settings.permissionsEnabled)
        assertEquals("yup-02", settings.permissions)
        assertTrue(settings.questionsEnabled)
        assertEquals("staplebops-05", settings.questions)
        assertFalse(settings.errorsEnabled)
        assertEquals("nope-01", settings.errors)
    }

    @Test
    fun unknownSoundIdsFallBackToDefaults() {
        val report =
            """{"sounds":{"agent":"not-a-real-sound","permissions":"","errors":"alert-99"}}"""
        val settings = checkNotNull(OpenCodeAlertPreferences.parse(report)?.sounds)
        assertEquals(OpenCodeSoundSettings.DEFAULT_AGENT, settings.agent)
        assertEquals(OpenCodeSoundSettings.DEFAULT_PERMISSIONS, settings.permissions)
        assertEquals(OpenCodeSoundSettings.DEFAULT_ERRORS, settings.errors)
    }

    @Test
    fun knownSoundIdsCoverOpenCodeCatalog() {
        assertEquals(45, OpenCodeSoundSettings.KNOWN_SOUND_IDS.size)
        assertTrue("staplebops-01" in OpenCodeSoundSettings.KNOWN_SOUND_IDS)
        assertTrue("nope-03" in OpenCodeSoundSettings.KNOWN_SOUND_IDS)
    }

    @Test
    fun bundledWavResourcesExistForEveryKnownId() {
        for (id in OpenCodeSoundSettings.KNOWN_SOUND_IDS) {
            val url = javaClass.getResource("/sounds/$id.wav")
            assertTrue("missing /sounds/$id.wav", url != null)
        }
    }
}
