package de.moritzf.opencodewebpanel.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.replaceService
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupState
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupStatus
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpEntryState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetupStatus
import de.moritzf.opencodewebpanel.ui.OpenCodeCompanionLinks.Availability
import java.awt.Component
import java.awt.Container
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test

class OpenCodeCompanionSettingsTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    private var configurable: OpenCodeSettingsConfigurable? = null

    @Before
    fun setUp() {
        ApplicationManager.getApplication()
            .replaceService(
                OpenCodeSettingsState::class.java,
                OpenCodeSettingsState(),
                disposable.disposable,
            )
    }

    @After
    fun tearDown() {
        SwingUtilities.invokeAndWait { configurable?.disposeUIResources() }
    }

    @Test
    fun installedStateOffersDirectMcpSyncLinkAndExplainsRemainingGap() =
        SwingUtilities.invokeAndWait {
            val root = open(Availability.INSTALLED)

            assertTrue(links(root).any { it.text == "Open MCP URL Sync" })
            assertTrue(texts(root).any { it.contains("does not create missing OpenCode entries") })
        }

    @Test
    fun absentStateOffersCompanionDetailsWithoutInstallPrompt() = SwingUtilities.invokeAndWait {
        val root = open(Availability.NOT_INSTALLED)

        assertTrue(links(root).any { it.text == "About LLM Subscription Usage" })
        assertTrue(texts(root).any { it.contains("Optional companion") })
    }

    @Test
    fun olderIdeExplainsCompatibilityAndKeepsCorePanelAvailable() = SwingUtilities.invokeAndWait {
        val root = open(Availability.UNSUPPORTED_IDE)

        assertTrue(texts(root).any { it.contains("IDE build 261 or newer") })
        assertTrue(texts(root).any { it.contains("Core panel features remain available") })
        assertFalse(links(root).any { it.text == "About LLM Subscription Usage" })
    }

    @Test
    fun sseCopyRequiresACompatibleProbeAndTracksExecutableChanges() = SwingUtilities.invokeAndWait {
        val loads = AtomicInteger(0)
        val root =
            open(Availability.UNSUPPORTED_IDE) {
                loads.incrementAndGet()
                fakeHostSetup(OpenCodeHostMcpEntryState.CURRENT, stream = null)
            }
        val copy = links(root).single { it.text == "Copy endpoint" }
        PlatformTestUtil.waitWithEventsDispatching(
            "Expected legacy SSE guidance",
            { texts(root).any { it.contains("only offers legacy SSE") } },
            5,
        )
        assertFalse(copy.isVisible || copy.isEnabled)
        configurable!!.hostMcpVersion = "1.18.0"
        assertTrue(copy.isVisible && copy.isEnabled)
        assertTrue(texts(root).any { it.endsWith("/sse") })
        configurable!!.hostMcpVersion = "2.6.7"
        assertFalse(copy.isVisible || copy.isEnabled)
        assertFalse(texts(root).any { it.contains("/sse") })
        configurable!!.hostMcpVersion = "1.19.6"
        assertTrue(copy.isVisible && copy.isEnabled)
        components(root)
            .filterIsInstance<javax.swing.JRadioButton>()
            .first { it.text == "Custom path" }
            .doClick(0)
        assertFalse(copy.isVisible || copy.isEnabled)
        assertEquals(1, loads.get())
    }

    @Test
    fun versionMayArriveBeforeMcpStatusAndInspectionFailuresStayPrivate() =
        SwingUtilities.invokeAndWait {
            val loads = AtomicInteger(0)
            val root =
                open(Availability.UNSUPPORTED_IDE) {
                    if (loads.incrementAndGet() == 1)
                        fakeHostSetup(OpenCodeHostMcpEntryState.CURRENT, stream = null)
                    else error("sensitive config content")
                }
            configurable!!.hostMcpVersion = "1.19.6"
            val copy = links(root).single { it.text == "Copy endpoint" }
            PlatformTestUtil.waitWithEventsDispatching(
                "Expected compatible endpoint",
                { copy.isVisible && texts(root).any { it.endsWith("/sse") } },
                5,
            )
            links(root).single { it.text == "Refresh status" }.doClick(0)
            assertFalse(copy.isVisible || copy.isEnabled)
            PlatformTestUtil.waitWithEventsDispatching(
                "Expected setup error",
                { texts(root).any { it.contains("Cannot check IntelliJ MCP") } },
                5,
            )
            assertFalse(texts(root).any { it.contains("sensitive config") || it.contains("/sse") })
        }

    @Test
    fun hostSetupLoadsInBackgroundAndRefreshesOnDemand() = SwingUtilities.invokeAndWait {
        val loads = AtomicInteger(0)
        val root =
            open(Availability.INSTALLED) {
                loads.incrementAndGet()
                fakeHostSetup(OpenCodeHostMcpEntryState.STALE)
            }
        PlatformTestUtil.waitWithEventsDispatching(
            "Host MCP setup was not rendered",
            { loads.get() == 1 && texts(root).any { it.contains("no matching endpoint") } },
            5,
        )

        val copy = links(root).single { it.text == "Copy endpoint" }
        assertTrue(copy.isVisible)
        assertTrue(copy.isEnabled)
        links(root).single { it.text == "Refresh status" }.doClick(0)
        PlatformTestUtil.waitWithEventsDispatching(
            "Host MCP setup did not refresh",
            { loads.get() == 2 },
            5,
        )
    }

    private fun open(
        availability: Availability,
        hostMcpSetupProvider: () -> OpenCodeHostMcpSetupStatus = {
            fakeHostSetup(OpenCodeHostMcpEntryState.CURRENT)
        },
    ): JComponent {
        configurable = OpenCodeSettingsConfigurable({ availability }, hostMcpSetupProvider)
        return configurable!!.createComponent()
    }

    private fun fakeHostSetup(
        entry: OpenCodeHostMcpEntryState,
        stream: String? = "http://127.0.0.1:64342/stream",
    ) =
        OpenCodeHostMcpSetupStatus(
            IntellijMcpServerStartupStatus(
                IntellijMcpServerStartupState.ENABLED,
                "running",
                sseUrl = "http://127.0.0.1:64342/sse",
                streamUrl = stream,
            ),
            entry,
            stream ?: "http://127.0.0.1:64342/sse",
        )

    private fun links(root: Component) =
        components(root).filterIsInstance<com.intellij.ui.components.ActionLink>()

    private fun texts(root: Component) =
        components(root).mapNotNull { component ->
            when (component) {
                is JLabel -> component.text?.replace(Regex("\\s+"), " ")
                is JTextComponent -> component.text?.replace(Regex("\\s+"), " ")
                else -> null
            }
        }

    private fun components(root: Component): List<Component> {
        val result = mutableListOf(root)
        if (root is Container) root.components.forEach { result += components(it) }
        return result
    }
}
