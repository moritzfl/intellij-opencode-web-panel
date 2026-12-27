package de.moritzf.opencodewebpanel.ui

import de.moritzf.opencodewebpanel.ui.OpenCodeCompanionLinks.Availability
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenCodeCompanionLinksTest {
    @Test
    fun availabilityRequiresSupportedIdeAndInstalledPlugin() {
        assertEquals(Availability.UNSUPPORTED_IDE, OpenCodeCompanionLinks.forState(true, 253))
        assertEquals(Availability.UNSUPPORTED_IDE, OpenCodeCompanionLinks.forState(false, 253))
        assertEquals(Availability.INSTALLED, OpenCodeCompanionLinks.forState(true, 261))
        assertEquals(Availability.NOT_INSTALLED, OpenCodeCompanionLinks.forState(false, 261))
    }

    @Test
    fun navigationContractUsesPublicIds() {
        assertEquals("de.moritzf.openai-usage-quota", OpenCodeCompanionLinks.PLUGIN_ID)
        assertEquals("openai.usage.quota.settings", OpenCodeCompanionLinks.CONFIGURABLE_ID)
        assertEquals("MCP URL Sync", OpenCodeCompanionLinks.MCP_TAB)
    }
}
