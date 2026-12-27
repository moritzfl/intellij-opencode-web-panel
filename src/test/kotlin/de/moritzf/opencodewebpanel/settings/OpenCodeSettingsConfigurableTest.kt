package de.moritzf.opencodewebpanel.settings

import com.intellij.ide.DataManager
import com.intellij.ide.impl.HeadlessDataManager
import com.intellij.mock.MockProject
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataSink
import com.intellij.openapi.actionSystem.UiDataProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.SystemInfo
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.DisposableRule
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.replaceService
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsListener
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.server.OpenCodeLogPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceConnection
import de.moritzf.opencodewebpanel.server.OpenCodeSharedServiceDiscovery
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import javax.swing.AbstractButton
import javax.swing.JPasswordField
import javax.swing.JTabbedPane
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeSettingsConfigurableTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val disposable = DisposableRule()
    @get:Rule val temp = TemporaryFolder()

    private val settings = OpenCodeSettingsState()
    private lateinit var configurable: OpenCodeSettingsConfigurable

    @Before
    fun setUp() {
        ApplicationManager.getApplication()
            .replaceService(OpenCodeSettingsState::class.java, settings, disposable.disposable)
    }

    @After
    fun tearDown() {
        if (::configurable.isInitialized) {
            SwingUtilities.invokeAndWait { configurable.disposeUIResources() }
        }
    }

    private fun open() {
        configurable = OpenCodeSettingsConfigurable()
        configurable.createComponent()
    }

    @Test
    fun permissionReviewRefreshesPendingActionsOnApplyOnly() {
        val app = ApplicationManager.getApplication()
        val changes = mutableListOf<Boolean>()
        app.messageBus
            .connect(disposable.disposable)
            .subscribe(
                OpenCodeSettingsListener.TOPIC,
                object : OpenCodeSettingsListener {
                    override fun systemNotificationsChanged(enabled: Boolean) {
                        changes += enabled
                    }
                },
            )
        app.invokeAndWait {
            open()
            val notifications = field<AbstractButton>("enableSystemNotificationsCheckBox")
            val review = field<AbstractButton>("enablePermissionNotificationActionsCheckBox")
            assertTrue(notifications.isSelected && review.isEnabled && review.isSelected)
            review.doClick()
            configurable.reset()
            assertTrue(changes.isEmpty())
            assertTrue(review.isSelected)
            review.doClick()
            configurable.apply()
            assertFalse(settings.enablePermissionNotificationActions)
            assertEquals(listOf(true), changes)
            configurable.apply()
            notifications.doClick()
            assertFalse(review.isEnabled)
            configurable.apply()
            notifications.doClick()
            assertTrue(review.isEnabled)
            assertFalse(review.isSelected)
            configurable.apply()
            assertEquals(listOf(true, false, true), changes)
        }
    }

    @Test
    fun automaticHostIsDefaultAndResetRestoresExplicitChoices() {
        SwingUtilities.invokeAndWait {
            open()
            val automatic = field<AbstractButton>("autoHostRadioButton")
            val shared = field<AbstractButton>("sharedRadioButton")
            val dedicated = field<AbstractButton>("dedicatedRadioButton")
            val autoStart = field<AbstractButton>("autoStartSharedServiceCheckBox")
            assertTrue(automatic.isSelected)
            assertTrue(autoStart.isSelected)
            assertTrue(autoStart.isEnabled)
            assertFalse(configurable.isModified)
            autoStart.isSelected = false
            assertTrue(configurable.isModified)
            configurable.apply()
            assertFalse(settings.autoStartSharedService)
            dedicated.isSelected = true
            assertFalse(autoStart.isEnabled)
            assertTrue(configurable.isModified)
            configurable.apply()
            assertEquals(false, settings.useSharedService)
            automatic.isSelected = true
            configurable.reset()
            assertTrue(dedicated.isSelected)
            shared.isSelected = true
            assertTrue(autoStart.isEnabled)
            assertFalse(dedicated.isSelected)
            assertTrue(configurable.isModified)
            configurable.apply()
            assertEquals(true, settings.useSharedService)
            dedicated.isSelected = true
            autoStart.isSelected = true
            configurable.reset()
            assertTrue(shared.isSelected)
            assertFalse(autoStart.isSelected)
            assertFalse(configurable.isModified)
        }
    }

    @Test
    fun automaticUsesTheSelectedInstallationAndRechecksAfterAnExplicitOverride() {
        val home = temp.root.toPath()
        val custom = temp.newFile("opencode").apply { setExecutable(true) }.absolutePath
        var version = "2.0.17"
        val discovery =
            OpenCodeSharedServiceDiscovery(
                home.resolve("registration"),
                home.resolve("config"),
                installedVersion = { path ->
                    check(!SwingUtilities.isEventDispatchThread())
                    if (path == custom) version else "1.18.31"
                },
            )
        val registry = OpenCodeServerBackendRegistry(OpenCodeSharedServiceConnection(discovery))
        ApplicationManager.getApplication()
            .replaceService(
                OpenCodeServerBackendRegistry::class.java,
                registry,
                disposable.disposable,
            )
        try {
            ApplicationManager.getApplication().invokeAndWait {
                open()
                field<AbstractButton>("customBinaryRadioButton").isSelected = true
                field<TextFieldWithBrowseButton>("binaryPathField").text = custom
                configurable.apply()
                assertFalse(registry.backendForCanonicalDirectory(home.toString()).ownsProcess)
                assertEquals(null, settings.useSharedService)
                field<AbstractButton>("dedicatedRadioButton").isSelected = true
                configurable.apply()
                assertTrue(registry.backendForCanonicalDirectory(home.toString()).ownsProcess)
                version = "2.0.16"
                field<AbstractButton>("autoHostRadioButton").isSelected = true
                configurable.apply()
                assertTrue(registry.backendForCanonicalDirectory(home.toString()).ownsProcess)
                assertEquals(null, settings.useSharedService)
            }
        } finally {
            registry.dispose()
        }
    }

    @Test
    fun applyRejectsANewCustomPathThatIsNotAnExecutable() {
        SwingUtilities.invokeAndWait {
            open()
            field<AbstractButton>("customBinaryRadioButton").isSelected = true
            field<TextFieldWithBrowseButton>("binaryPathField").text =
                temp.root.resolve("missing").absolutePath
            configurable.selectTab(OpenCodeSettingsTab.PANEL)
            val error = assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertTrue(
                error.messageHtml.toString(),
                error.messageHtml.toString().contains("not found"),
            )
            assertEquals(OpenCodeBinaryMode.AUTO, settings.binaryModeValue())
            assertEquals(
                OpenCodeSettingsTab.SERVER.ordinal,
                field<JTabbedPane>("panel").selectedIndex,
            )
            field<AbstractButton>("autoBinaryRadioButton").isSelected = true
            field<AbstractButton>("customSbxRadioButton").isSelected = true
            field<TextFieldWithBrowseButton>("sbxPathField").text = ""
            assertThrows(ConfigurationException::class.java) { configurable.apply() }
            assertEquals(
                OpenCodeSettingsTab.DOCKER_SANDBOXES.ordinal,
                field<JTabbedPane>("panel").selectedIndex,
            )
        }
    }

    @Test
    fun passwordActionsFollowTypingAndRemaskWhenLeavingTheTab() {
        SwingUtilities.invokeAndWait {
            open()
            val input = field<JPasswordField>("passwordField")
            val copy = field<AbstractButton>("copyPasswordButton")
            val show = field<AbstractButton>("showPasswordButton")
            val hint = field<JTextArea>("hintLabel")
            input.text = "example"
            assertTrue(copy.isEnabled)
            assertTrue(hint.isVisible && hint.text.contains("Apply"))
            assertEquals("Show", show.text)
            val maskedSize = show.preferredSize
            show.doClick(0)
            assertEquals("Hide", show.text)
            assertEquals(maskedSize, show.preferredSize)
            assertTrue(show.selectedIcon != null && show.selectedIcon != show.icon)
            assertEquals(0, input.echoChar.code)
            configurable.selectTab(OpenCodeSettingsTab.PANEL)
            configurable.selectTab(OpenCodeSettingsTab.SERVER)
            assertTrue(input.echoCharIsSet())
            assertFalse(show.isSelected)
            assertEquals("Show", show.text)
            show.doClick(0)
            input.text = ""
            assertTrue(input.echoCharIsSet())
            assertFalse(copy.isEnabled)
            assertFalse(show.isEnabled)
            input.text = "another example"
            show.doClick(0)
            field<AbstractButton>("generatePasswordButton").doClick(0)
            assertTrue(copy.isEnabled)
            assertTrue(show.isEnabled)
            assertTrue(input.echoCharIsSet())
        }
    }

    @Test
    fun policySetupRequiresAConfirmedAbsenceAndStaysBusyAcrossFormUpdates() {
        SwingUtilities.invokeAndWait {
            open()
            val action = field<AbstractButton>("initSbxPolicyButton")
            val status = field<JTextArea>("sbxPolicyHintLabel")
            set("policyCheckedExecutable", "sbx")
            set("policyStatus", SbxPolicyStatus.ABSENT)
            configurable.reset()
            assertTrue(action.isEnabled && action.text.startsWith("Set Up"))
            set("policyStatus", SbxPolicyStatus.SETTING_UP)
            configurable.reset()
            assertFalse(action.isEnabled)
            assertTrue(status.text.contains("Setting up"))
            settings.sbxNetworkPolicyConsent = true
            set("policyStatus", SbxPolicyStatus.UNKNOWN)
            configurable.reset()
            assertTrue(action.isEnabled && action.text == "Check Network Policy")
            assertTrue(status.text.contains("check failed"))
        }
    }

    @Test
    fun anUnchangedSavedPathIsNotRevalidated() {
        settings.binaryMode = OpenCodeBinaryMode.CUSTOM.name
        settings.binaryPath = temp.root.resolve("uninstalled").absolutePath
        SwingUtilities.invokeAndWait {
            open()
            // A zoom change must not fail because an untouched saved path is gone.
            call("validateChangedExecutables", settings)
        }
    }

    @Test
    fun customPathStartsFromTheDetectedOneAndAutoDropsTheUntouchedPrefill() {
        SwingUtilities.invokeAndWait {
            open()
            set("detectedOpenCodePath", "/detected/opencode")
            field<AbstractButton>("customBinaryRadioButton").isSelected = true
            assertEquals(
                "/detected/opencode",
                field<TextFieldWithBrowseButton>("binaryPathField").text,
            )
            assertTrue(configurable.isModified)
            field<AbstractButton>("autoBinaryRadioButton").isSelected = true
            assertEquals("", field<TextFieldWithBrowseButton>("binaryPathField").text)
            assertFalse("Toggling back changes nothing", configurable.isModified)
        }
    }

    @Test
    fun resetNeverPrefillsAndAStrayAutoPathChangesNoLaunch() {
        settings.binaryMode = OpenCodeBinaryMode.CUSTOM.name
        SwingUtilities.invokeAndWait {
            open()
            set("detectedOpenCodePath", "/detected/opencode")
            configurable.reset()
            assertEquals("", field<TextFieldWithBrowseButton>("binaryPathField").text)
            assertFalse(configurable.isModified)
            field<AbstractButton>("autoBinaryRadioButton").isSelected = true
            field<TextFieldWithBrowseButton>("binaryPathField").text = "/typed/but/unused"
            assertFalse(
                "Auto detect ignores the disabled field",
                call("hostLaunchChanged", OpenCodeSettingsState().apply { binaryMode = "AUTO" })
                    as Boolean,
            )
        }
    }

    @Test
    fun restoreDefaultsResetsOnlyThePanelTab() {
        settings.forceCompactLayout = false
        settings.hidePromotionalTips = false
        settings.warnForeignSession = true
        settings.autoContinueInterruptedSessions = true
        settings.enableServerLogs = false
        settings.logNavigationMisses = true
        settings.uiZoomPercent = 150
        SwingUtilities.invokeAndWait {
            open()
            configurable.javaClass
                .getDeclaredMethod("restorePanelDefaults")
                .apply { isAccessible = true }
                .invoke(configurable)
            assertTrue(field<AbstractButton>("forceCompactLayoutCheckBox").isSelected)
            assertTrue(field<AbstractButton>("hidePromotionalTipsCheckBox").isSelected)
            assertFalse(
                "Off by default",
                field<AbstractButton>("warnForeignSessionCheckBox").isSelected,
            )
            assertFalse(field<AbstractButton>("autoContinueInterruptedSessionsCheckBox").isSelected)
            assertTrue(settings.autoContinueInterruptedSessions)
            assertEquals(100, field<javax.swing.JSpinner>("uiZoomSpinner").value)
            assertFalse(
                "Server tab options keep their value",
                field<AbstractButton>("enableServerLogsCheckBox").isSelected,
            )
            assertTrue(field<AbstractButton>("logNavigationMissesCheckBox").isSelected)
            assertTrue("Restored values wait for Apply", configurable.isModified)
        }
    }

    @Test
    fun everyCheckBoxSitsOnTheTabItsBindingNames() {
        SwingUtilities.invokeAndWait {
            open()
            val tabs = field<javax.swing.JTabbedPane>("panel")
            val bindings = field<List<Any>>("checkBoxSettingBindings")
            assertTrue(bindings.isNotEmpty())
            for (binding in bindings) {
                val checkBox = binding.javaClass.getMethod("getCheckBox").invoke(binding)
                val tab = binding.javaClass.getMethod("getTab").invoke(binding)
                tab as OpenCodeSettingsTab
                checkBox as javax.swing.JCheckBox
                assertTrue(
                    "${checkBox.text} is not on the ${tab.title} tab",
                    SwingUtilities.isDescendingFrom(checkBox, tabs.getComponentAt(tab.ordinal)),
                )
            }
            assertEquals(
                OpenCodeSettingsTab.entries.map { it.title },
                (0 until tabs.tabCount).map { tabs.getTitleAt(it) },
            )
        }
    }

    @Test
    fun copyAndRevealButtonsForBothLogsAreOnTheServerTab() {
        SwingUtilities.invokeAndWait {
            open()
            val tabs = field<JTabbedPane>("panel")
            val server = tabs.getComponentAt(OpenCodeSettingsTab.SERVER.ordinal)
            for (name in listOf("serverLogPathButtons", "navigationLogPathButtons")) {
                val buttons = field<OpenCodeLogPathButtons>(name)
                assertTrue(SwingUtilities.isDescendingFrom(buttons.copyButton, server))
                assertTrue(SwingUtilities.isDescendingFrom(buttons.revealButton, server))
                assertEquals(
                    when {
                        SystemInfo.isMac -> "Reveal in Finder"
                        SystemInfo.isWindows -> "Reveal in File Explorer"
                        else -> "Reveal in File Manager"
                    },
                    buttons.revealButton.text,
                )
            }
        }
    }

    @Test
    fun navigationCopyUsesTheProjectFromSettingsContextEvenBeforeTheFirstMiss() {
        val project =
            object : MockProject(null, disposable.disposable) {
                override fun getBasePath(): String = temp.root.absolutePath
            }
        ApplicationManager.getApplication().invokeAndWait {
            open()
            HeadlessDataManager.fallbackToProductionDataManager(disposable.disposable)
            UiDataProvider.wrapComponent(
                field<JTabbedPane>("panel"),
                object : UiDataProvider {
                    override fun uiDataSnapshot(sink: DataSink) {
                        sink[CommonDataKeys.PROJECT] = project
                    }
                },
            )
            val clipboard = CopyPasteManager.getInstance()
            val previous = clipboard.contents
            val button = field<OpenCodeLogPathButtons>("navigationLogPathButtons").copyButton
            assertSame(
                project,
                CommonDataKeys.PROJECT.getData(DataManager.getInstance().getDataContext(button)),
            )
            try {
                button.doClick(0)
                val expected = checkNotNull(OpenCodeLogPaths.navigationFile(project)).toString()
                PlatformTestUtil.waitWithEventsDispatching(
                    "Settings did not copy the project's navigation log path",
                    { clipboard.getContents<String>(DataFlavor.stringFlavor) == expected },
                    5,
                )
                assertEquals("Copied navigation log path", button.text)
            } finally {
                clipboard.setContents(previous ?: StringSelection(""))
            }
        }
    }

    @Test
    fun linksCanOpenATabBeforeAndAfterThePageExists() {
        SwingUtilities.invokeAndWait {
            configurable = OpenCodeSettingsConfigurable()
            configurable.selectTab(OpenCodeSettingsTab.DOCKER_SANDBOXES)
            configurable.createComponent()
            val tabs = field<javax.swing.JTabbedPane>("panel")
            assertEquals(OpenCodeSettingsTab.DOCKER_SANDBOXES.ordinal, tabs.selectedIndex)
            configurable.selectTab(OpenCodeSettingsTab.PANEL)
            assertEquals(OpenCodeSettingsTab.PANEL.ordinal, tabs.selectedIndex)
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(name: String): T =
        OpenCodeSettingsConfigurable::class
            .java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .get(configurable) as T

    private fun set(name: String, value: Any?) {
        OpenCodeSettingsConfigurable::class
            .java
            .getDeclaredField(name)
            .apply { isAccessible = true }
            .set(configurable, value)
    }

    private fun call(name: String, settings: OpenCodeSettingsState): Any? =
        OpenCodeSettingsConfigurable::class
            .java
            .getDeclaredMethod(name, OpenCodeSettingsState::class.java)
            .apply { isAccessible = true }
            .invoke(configurable, settings)
}
