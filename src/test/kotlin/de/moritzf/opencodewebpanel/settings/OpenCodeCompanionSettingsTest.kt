package de.moritzf.opencodewebpanel.settings

import com.intellij.ide.impl.HeadlessDataManager
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurableGroup
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.replaceService
import com.intellij.ui.components.BrowserLink
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupState
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupStatus
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpEntryState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetup
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetupStatus
import de.moritzf.opencodewebpanel.ui.OpenCodeCompanionLinks.Availability
import java.awt.Component
import java.awt.Container
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JCheckBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.text.JTextComponent
import org.jetbrains.concurrency.resolvedPromise
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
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
    fun installedLinkSelectsCompanionSettingsWithoutFilteringOtherPages() =
        SwingUtilities.invokeAndWait {
            val root = open(Availability.INSTALLED)
            checkSettingsLink(
                root,
                "LLM Subscription Usage settings…",
                "openai.usage.quota.settings",
            )
            assertTrue(texts(root).any { it.contains("Select MCP URL Sync") })
            assertTrue(texts(root).any { it.contains("Add missing entries in OpenCode first") })
        }

    @Test
    fun missingSettingsContextOffersManualNavigation() = SwingUtilities.invokeAndWait {
        val root = open(Availability.INSTALLED)
        val messages = mutableListOf<String>()
        TestDialogManager.setTestDialog(
            { message ->
                messages.add(message)
                Messages.OK
            },
            disposable.disposable,
        )
        links(root).single { it.text == "LLM Subscription Usage settings…" }.doClick(0)
        assertTrue(messages.single().contains("LLM Subscription Usage"))
        assertTrue(messages.single().contains("Settings → Plugins"))
    }

    @Test
    fun mcpServerLinkOnlyAppearsForADisabledServerWithThePluginLoaded() =
        SwingUtilities.invokeAndWait {
            var status =
                IntellijMcpServerStartupStatus(
                    IntellijMcpServerStartupState.PLUGIN_UNAVAILABLE,
                    "Plugin unavailable",
                )
            val root =
                open(Availability.UNSUPPORTED_IDE) {
                    OpenCodeHostMcpSetup.evaluate(status, emptyList())
                }
            val settings = links(root).single { it.text == "MCP Server settings…" }
            val copy = links(root).single { it.text == "Copy endpoint" }
            val refresh = links(root).single { it.text == "Refresh status" }
            fun awaitStatus() {
                PlatformTestUtil.waitWithEventsDispatching(
                    "Expected the MCP status to refresh",
                    { refresh.isEnabled },
                    5,
                )
            }
            awaitStatus()
            assertFalse(settings.isVisible || copy.isVisible)
            assertTrue(texts(root).any { it.contains("Settings → Plugins") })

            status =
                IntellijMcpServerStartupStatus(IntellijMcpServerStartupState.DISABLED, "Disabled")
            refresh.doClick(0)
            awaitStatus()
            assertTrue(settings.isVisible)
            assertFalse(copy.isVisible)
            checkSettingsLink(root, settings.text, "com.intellij.mcpserver.settings")

            status =
                IntellijMcpServerStartupStatus.running(streamUrl = "http://localhost:64342/stream")
            refresh.doClick(0)
            assertFalse(settings.isVisible || copy.isVisible)
            awaitStatus()
            assertFalse(settings.isVisible)
            assertTrue(copy.isVisible)
        }

    private fun checkSettingsLink(root: JComponent, link: String, configurableId: String) {
        val page =
            object : SearchableConfigurable {
                override fun getId() = configurableId

                override fun getDisplayName() = "Target page"

                override fun createComponent() = null

                override fun isModified() = false

                override fun apply() = Unit
            }
        val group =
            object : ConfigurableGroup {
                override fun getDisplayName() = "Tools"

                override fun getConfigurables() = arrayOf<Configurable>(page)
            }
        val settings =
            object : Settings(listOf(group)) {
                var selected: Configurable? = null
                var filter: String? = null

                override fun selectImpl(configurable: Configurable) =
                    resolvedPromise<Any>(Unit).also { selected = configurable }

                override fun setSearchText(option: String) {
                    filter = option
                }

                override fun checkModifiedImpl(configurable: Configurable) = Unit

                override fun getConfigurableWithInitializedUiComponentImpl(
                    configurable: Configurable,
                    initializeUiComponentIfNotYet: Boolean,
                ) = configurable
            }
        HeadlessDataManager.fallbackToProductionDataManager(disposable.disposable)
        UiDataProvider.wrapComponent(
            root,
            object : UiDataProvider {
                override fun uiDataSnapshot(sink: DataSink) {
                    sink[Settings.KEY] = settings
                }
            },
        )
        links(root).single { it.text == link }.doClick(0)
        assertSame(page, settings.selected)
        assertNull(settings.filter)
    }

    @Test
    fun absentStateOffersCompanionDetailsWithoutInstallPrompt() = SwingUtilities.invokeAndWait {
        val root = open(Availability.NOT_INSTALLED)

        val link =
            links(root).filterIsInstance<BrowserLink>().single {
                it.text == "About LLM Subscription Usage"
            }
        assertEquals("https://plugins.jetbrains.com/plugin/30690-llm-subscription-usage", link.url)
        assertTrue(texts(root).any { it.contains("optional plugin") && it.contains("in sync") })
    }

    @Test
    fun olderIdeExplainsCompatibilityAndKeepsCorePanelAvailable() = SwingUtilities.invokeAndWait {
        val root = open(Availability.UNSUPPORTED_IDE)

        assertTrue(texts(root).any { it.contains("IDE 2026.1 or later") })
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
    fun anExistingSseEntryFollowsTheSelectedCliOnAnIdeWithBothTransports() =
        SwingUtilities.invokeAndWait {
            val stream = "http://127.0.0.1:64342/stream"
            val sse = "http://127.0.0.1:64342/sse"
            val root =
                open(Availability.INSTALLED) {
                    OpenCodeHostMcpSetup.evaluate(
                        IntellijMcpServerStartupStatus.running(streamUrl = stream, sseUrl = sse),
                        listOf("""{"mcp":{"idea":{"type":"remote","url":"$sse"}}}"""),
                    )
                }
            val copy = links(root).single { it.text == "Copy endpoint" }
            PlatformTestUtil.waitWithEventsDispatching(
                "Expected the preferred endpoint",
                { copy.isVisible && texts(root).any { it.contains(stream) } },
                5,
            )
            configurable!!.hostMcpVersion = "1.19.6"
            assertTrue(texts(root).any { it.contains("matches an enabled global OpenCode entry") })
            assertTrue(texts(root).any { it.contains(sse) })
            configurable!!.hostMcpVersion = "2.6.7"
            assertTrue(copy.isVisible && copy.isEnabled)
            assertTrue(texts(root).any { it.contains("no matching endpoint") })
            assertTrue(texts(root).any { it.contains(stream) })
            assertFalse(texts(root).any { it.contains(sse) })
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
    fun returningToWebPanelRefreshesMcpWithoutResettingUnsavedChanges() =
        SwingUtilities.invokeAndWait {
            val loads = AtomicInteger()
            val root =
                open(Availability.INSTALLED) {
                    if (loads.incrementAndGet() == 1) {
                        OpenCodeHostMcpSetup.evaluate(
                            IntellijMcpServerStartupStatus(
                                IntellijMcpServerStartupState.DISABLED,
                                "Disabled",
                            ),
                            emptyList(),
                        )
                    } else fakeHostSetup(OpenCodeHostMcpEntryState.MISSING)
                }
            val page = JPanel().apply { add(root) }
            val wait =
                components(root).filterIsInstance<JCheckBox>().single {
                    it.text.orEmpty().startsWith("Wait for the IntelliJ MCP")
                }
            val refresh = links(root).single { it.text == "Refresh status" }
            val copy = links(root).single { it.text == "Copy endpoint" }
            try {
                page.addNotify()
                PlatformTestUtil.waitWithEventsDispatching(
                    "Expected the disabled server",
                    { refresh.isEnabled && root.isShowing },
                    5,
                )
                assertEquals(1, loads.get())
                assertFalse(copy.isVisible)
                assertTrue(wait.isSelected)
                wait.doClick(0)
                page.isVisible = false
                page.isVisible = true
                assertTrue(refresh.isVisible)
                assertFalse(refresh.isEnabled)
                PlatformTestUtil.waitWithEventsDispatching(
                    "Expected the new endpoint on return",
                    { refresh.isEnabled && copy.isVisible },
                    5,
                )
                assertEquals(2, loads.get())
                assertFalse(wait.isSelected)
                assertTrue(configurable!!.isModified)
                assertTrue(OpenCodeSettingsState.getInstance().waitForIntellijMcpServer)
            } finally {
                page.removeNotify()
            }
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
            IntellijMcpServerStartupStatus.running(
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
