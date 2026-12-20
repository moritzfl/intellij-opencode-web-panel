package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeFullWidthLayoutTest {
    @Test
    fun fullWidthUsesSessionAndHomeWidthWithoutChangingTheViewportOrSavedSettings() {
        val script =
            OpenCodeSolidFrontend.layout.buildCompactLayoutScript(
                true,
                OpenCodeWireProtocol.V2_CLI,
            )!!

        assertTrue(script.contains("--container-session: 100%"))
        assertTrue(script.contains("[data-message-id][data-timeline-row]"))
        assertTrue(script.contains("[data-component=\"session-composer-dock\"] > div"))
        assertTrue(script.contains("[data-component=\"home-session-search\"]"))
        assertTrue(script.contains("max-width: none !important"))
        assertTrue(script.contains("grid-template-columns: minmax(0, 1fr) !important"))
        assertFalse(script.contains("lg:"))
        assertFalse(script.contains("Recent sessions"))
        assertFalse(script.contains("querySelectorAll"))
        assertFalse(script.contains("window.matchMedia ="))
        assertFalse(script.contains("localStorage"))
    }

    @Test
    fun fullWidthKeepsOneStylesheetAcrossEarlyInjectionRetries() {
        val script =
            OpenCodeSolidFrontend.layout.buildCompactLayoutScript(
                true,
                OpenCodeWireProtocol.V2_CLI,
            )!!

        assertTrue(
            script.contains("if (window.__opencodeIntellijFullWidthInstalled) return;"),
        )
        assertTrue(script.contains("document.adoptedStyleSheets.push(sheet)"))
        assertFalse(script.contains("MutationObserver"))
    }
}
