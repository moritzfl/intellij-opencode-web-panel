package de.moritzf.opencodewebpanel.settings

import com.intellij.icons.AllIcons
import com.intellij.ide.BrowserUtil
import com.intellij.ide.DataManager
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.ui.MessageDialogBuilder
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.util.IconLoader
import com.intellij.openapi.util.ThrowableComputable
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBRadioButton
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.HyperlinkEventAction
import com.intellij.ui.dsl.builder.MAX_LINE_LENGTH_WORD_WRAP
import com.intellij.ui.dsl.builder.RightGap
import com.intellij.ui.dsl.builder.TopGap
import com.intellij.ui.dsl.builder.panel
import com.intellij.util.ui.UIUtil
import de.moritzf.opencodewebpanel.configuration.OpenCodeBinaryMode
import de.moritzf.opencodewebpanel.configuration.OpenCodePasswordStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeProxyMode
import de.moritzf.opencodewebpanel.configuration.OpenCodeRestartScope
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsListener
import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import de.moritzf.opencodewebpanel.configuration.OpenCodeUiSetting
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupState
import de.moritzf.opencodewebpanel.server.IntellijMcpServerStartupStatus
import de.moritzf.opencodewebpanel.server.OpenCodeExecutableProbe
import de.moritzf.opencodewebpanel.server.OpenCodeExecutableProbes
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpEntryState
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetup
import de.moritzf.opencodewebpanel.server.OpenCodeHostMcpSetupStatus
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.server.OpenCodeServerLifecycleState
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxProcessRunner
import de.moritzf.opencodewebpanel.ui.OpenCodeCompanionLinks
import de.moritzf.opencodewebpanel.ui.OpenCodeCopyButton
import de.moritzf.opencodewebpanel.ui.OpenCodeStatusDot
import de.moritzf.opencodewebpanel.ui.OpenCodeStatusLine
import de.moritzf.opencodewebpanel.ui.confirmOpenCodeServersRestart
import de.moritzf.opencodewebpanel.ui.openCodeWrappingText
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.HierarchyEvent
import java.awt.event.ItemEvent
import java.util.concurrent.atomic.AtomicLong
import javax.swing.ButtonGroup
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JSpinner
import javax.swing.JToggleButton
import javax.swing.SpinnerNumberModel
import javax.swing.Timer
import javax.swing.event.DocumentEvent

class OpenCodeSettingsConfigurable
internal constructor(
    private val companionAvailability: () -> OpenCodeCompanionLinks.Availability,
    private val hostMcpSetupProvider: () -> OpenCodeHostMcpSetupStatus = OpenCodeHostMcpSetup::load,
) : Configurable, Configurable.NoMargin {
    constructor() : this(OpenCodeCompanionLinks::currentAvailability)

    private var panel: JComponent? = null
    private val hostMcpStatus = OpenCodeStatusLine()
    private var hostMcpSetup: OpenCodeHostMcpSetupStatus? = null
    internal var hostMcpVersion: String? = null
        set(value) {
            if (field == value) return
            field = value
            showHostMcpSetup()
        }

    private val hostMcpSetupGeneration = AtomicLong(0)
    private val openMcpServerSettingsLink =
        ActionLink("MCP Server settings…") {
            panel?.let { OpenCodeCompanionLinks.openMcpServerSettings(it) }
        }
    private val copyHostMcpEndpointLink = ActionLink("Copy endpoint") { copyHostMcpEndpoint() }
    private val refreshHostMcpSetupLink =
        ActionLink("Refresh status") { refreshHostMcpSetup() }.apply { autoHideOnDisable = false }
    private val copyHostMcpEndpointFeedbackTimer =
        Timer(1_500) { copyHostMcpEndpointLink.text = "Copy endpoint" }.apply { isRepeats = false }
    private val passwordField =
        JBPasswordField().apply {
            columns = FIELD_COLUMNS
            toolTipText = "Password used for the local OpenCode web server"
        }
    private val showPasswordButton =
        JToggleButton("Show", AllIcons.Actions.Show).apply {
            selectedIcon =
                IconLoader.getIcon(
                    "/icons/hidePassword.svg",
                    OpenCodeSettingsConfigurable::class.java,
                )
            toolTipText = "Show password"
            accessibleContext.accessibleName = "Show password"
            // Reserve the larger native button size so Copy and Generate stay put.
            val showSize = preferredSize
            text = "Hide"
            val hideSize = preferredSize
            showSize.width = maxOf(showSize.width, hideSize.width)
            showSize.height = maxOf(showSize.height, hideSize.height)
            text = "Show"
            preferredSize = showSize
            minimumSize = showSize
        }
    private val copyPasswordButton = OpenCodeCopyButton("Copy", "Copy password")
    private val generatePasswordButton =
        JButton(
                "Generate",
                IconLoader.getIcon("/icons/dice.svg", OpenCodeSettingsConfigurable::class.java),
            )
            .apply {
                toolTipText = "Generate a new password; apply settings to save it"
                accessibleContext.accessibleName = "Generate password"
            }

    private val autoHostRadioButton = JBRadioButton("Automatic")
    private val dedicatedRadioButton = JBRadioButton("Dedicated Server")
    private val sharedRadioButton = JBRadioButton("Shared Service (OpenCode 2.0.17+)")
    private val autoStartSharedServiceCheckBox =
        JBCheckBox("Start the shared service automatically when opening the panel")
    private val autoBinaryRadioButton = JBRadioButton("Auto detect")
    private val customBinaryRadioButton = JBRadioButton("Custom path")
    private val autoSbxRadioButton = JBRadioButton("Auto detect")
    private val customSbxRadioButton = JBRadioButton("Custom path")
    private val binaryStatus = OpenCodeStatusLine()
    private val sbxStatus = OpenCodeStatusLine()
    private val probeTimer =
        Timer(PROBE_DELAY_MILLIS) { probeExecutables() }.apply { isRepeats = false }
    private val probeGeneration = AtomicLong(0)
    private var detectedOpenCodePath: String? = null
    private var detectedSbxPath: String? = null
    private var prefilledOpenCodePath: String? = null
    private var prefilledSbxPath: String? = null
    private val sbxPathField =
        TextFieldWithBrowseButton().apply {
            textField.columns = FIELD_COLUMNS
            toolTipText = "Path to the sbx executable"
            // The chooser stays usable in auto mode as a way to fill the path; only typing is
            // custom-only. Never disable the whole component: disabling hides the browse button
            // completely and it is not reliably shown again after re-enabling.
            addCustomPathChooser(executableChooser("Select sbx Executable")) {
                customSbxRadioButton.isSelected = true
            }
        }
    private val sbxPolicyHintLabel = openCodeWrappingText()
    private val initSbxPolicyButton = JButton("Set Up Default Network Policy…")
    private val binaryPathField =
        TextFieldWithBrowseButton().apply {
            textField.columns = FIELD_COLUMNS
            toolTipText = "Path to the opencode executable"
            addCustomPathChooser(executableChooser("Select OpenCode Executable")) {
                customBinaryRadioButton.isSelected = true
            }
        }
    private val ideProxyRadioButton = JBRadioButton("Use IDE HTTP Proxy")
    private val environmentProxyRadioButton = JBRadioButton("Use environment variables")
    private val noProxyRadioButton = JBRadioButton("No proxy")
    // Settings search indexes labels, not comments: labels carry the words people search for.
    private val enableServerLogsCheckBox = JBCheckBox("Write server logs to disk")
    private val serverLogPathButtons = OpenCodeLogPathButtons.server()
    private val openFileLinksInIdeCheckBox = JBCheckBox("Open file links in the IDE")
    private val openExternalLinksInBrowserCheckBox =
        JBCheckBox("Open web links in the system browser")
    private val enableCodeNavigationCheckBox =
        JBCheckBox("Also open file, class, and code references in chat")
    private val logNavigationMissesCheckBox = JBCheckBox("Log navigation misses locally")
    private val navigationLogPathButtons = OpenCodeLogPathButtons.navigation()
    private val openDiffsInIdeCheckBox = JBCheckBox("Open diffs in the IDE on plain click")
    private val enableChatFileDropCheckBox = JBCheckBox("Drop and paste files into chat")
    private val forceCompactLayoutCheckBox = JBCheckBox("Use full-width content or compact layout")
    private val showResponseModelInCompactLayoutCheckBox =
        JBCheckBox("Show agent and model in narrow panels (OpenCode 2.0–2.5)")
    private val hideWebsiteButtonCheckBox = JBCheckBox("Hide OpenCode's floating website button")
    private val hidePromotionalTipsCheckBox = JBCheckBox("Hide promotional tips (OpenCode 2)")
    private val fasterPathHoverPreviewCheckBox =
        JBCheckBox("Enhance path previews on Home and tabs")
    private val syncThemeWithIdeCheckBox =
        JBCheckBox("Match OpenCode’s color scheme to the IDE theme")
    private val suppressProjectSwitchPromptsCheckBox =
        JBCheckBox("Hide prompts to switch to another session or project")
    private val mirrorBrowserCursorCheckBox =
        JBCheckBox("Show the page's mouse cursors (text, link, resize)")
    private val recoverStalledEventStreamCheckBox =
        JBCheckBox("Reconnect after sleep or a network change (OpenCode 1.x)")
    private val recoverFailedChunkLoadsCheckBox =
        JBCheckBox("Reload the page when part of it fails to load")
    private val recoverStalledRendererCheckBox =
        JBCheckBox("Reload when the embedded browser stops responding")
    private val notifyOpenCodeUpdatesCheckBox =
        JBCheckBox("Show when a newer OpenCode release is available")
    private val enableSystemNotificationsCheckBox =
        JBCheckBox("Show OpenCode notifications in the IDE")
    private val enablePermissionNotificationActionsCheckBox =
        JBCheckBox("Review and answer permission requests from notifications")
    private val showAgentStatusBadgeCheckBox =
        JBCheckBox("Show agent status on the tool window icon")
    private val warnForeignSessionCheckBox =
        JBCheckBox("Warn about conversations from another workspace")
    private val autoContinueInterruptedSessionsCheckBox =
        JBCheckBox("Resume interrupted conversations automatically")
    private val waitForIntellijMcpServerCheckBox =
        JBCheckBox("Wait for the IntelliJ MCP server before starting OpenCode")
    private val uiZoomSpinner =
        JSpinner(
                SpinnerNumberModel(
                    OpenCodeSettingsState.DEFAULT_UI_ZOOM_PERCENT,
                    OpenCodeSettingsState.MIN_UI_ZOOM_PERCENT,
                    OpenCodeSettingsState.MAX_UI_ZOOM_PERCENT,
                    10,
                ),
            )
            .apply {
                toolTipText = "Scale the embedded OpenCode UI"
                accessibleContext.accessibleName = "OpenCode UI zoom percentage"
            }
    private val hintLabel = openCodeWrappingText().apply { isVisible = false }
    private val hiddenPasswordEchoChar = passwordField.echoChar
    private val passwordLoadGeneration = AtomicLong(0)
    private var savedPassword: String? = null
    private var passwordLoading = false
    private var passwordLoadError: String? = null
    private var controlListenersInstalled = false
    private val policyCheckGeneration = AtomicLong(0)
    private var policyStatus = SbxPolicyStatus.UNKNOWN
    private var policyCheckDetail: String? = null
    private var policyCheckedExecutable: String? = null
    private var resetting = false
    private var pendingTab: OpenCodeSettingsTab? = null

    private data class CheckBoxSettingBinding(
        val checkBox: JBCheckBox,
        /** Where the checkbox is laid out; Restore defaults resets the Panel tab's. */
        val tab: OpenCodeSettingsTab,
        val read: OpenCodeSettingsState.() -> Boolean,
        val write: OpenCodeSettingsState.(Boolean) -> Unit,
        /**
         * When set, a change to this toggle is broadcast as
         * [OpenCodeSettingsListener.uiSettingChanged].
         */
        val uiSetting: OpenCodeUiSetting? = null,
    )

    private val checkBoxSettingBindings =
        listOf(
            CheckBoxSettingBinding(
                openFileLinksInIdeCheckBox,
                OpenCodeSettingsTab.PANEL,
                { openFileLinksInIde },
                { value -> openFileLinksInIde = value },
                OpenCodeUiSetting.FILE_LINK_NAVIGATION,
            ),
            CheckBoxSettingBinding(
                openExternalLinksInBrowserCheckBox,
                OpenCodeSettingsTab.PANEL,
                { openExternalLinksInBrowser },
                { value -> openExternalLinksInBrowser = value },
                OpenCodeUiSetting.EXTERNAL_LINK_NAVIGATION,
            ),
            CheckBoxSettingBinding(
                enableCodeNavigationCheckBox,
                OpenCodeSettingsTab.PANEL,
                { enableCodeNavigation },
                { value -> enableCodeNavigation = value },
                OpenCodeUiSetting.CODE_NAVIGATION,
            ),
            CheckBoxSettingBinding(
                openDiffsInIdeCheckBox,
                OpenCodeSettingsTab.PANEL,
                { openDiffsInIde },
                { value -> openDiffsInIde = value },
                OpenCodeUiSetting.DIFF_NAVIGATION,
            ),
            CheckBoxSettingBinding(
                enableChatFileDropCheckBox,
                OpenCodeSettingsTab.PANEL,
                { enableChatFileDrop },
                { value -> enableChatFileDrop = value },
                OpenCodeUiSetting.CHAT_FILE_DROP,
            ),
            CheckBoxSettingBinding(
                forceCompactLayoutCheckBox,
                OpenCodeSettingsTab.PANEL,
                { forceCompactLayout },
                { value -> forceCompactLayout = value },
                OpenCodeUiSetting.COMPACT_LAYOUT,
            ),
            CheckBoxSettingBinding(
                showResponseModelInCompactLayoutCheckBox,
                OpenCodeSettingsTab.PANEL,
                { showResponseModelInCompactLayout },
                { value -> showResponseModelInCompactLayout = value },
                OpenCodeUiSetting.RESPONSE_MODEL_LABEL,
            ),
            CheckBoxSettingBinding(
                hideWebsiteButtonCheckBox,
                OpenCodeSettingsTab.PANEL,
                { hideWebsiteButton },
                { value -> hideWebsiteButton = value },
                OpenCodeUiSetting.HIDE_WEBSITE_BUTTON,
            ),
            CheckBoxSettingBinding(
                hidePromotionalTipsCheckBox,
                OpenCodeSettingsTab.PANEL,
                { hidePromotionalTips },
                { value -> hidePromotionalTips = value },
                OpenCodeUiSetting.HIDE_PROMOTIONAL_TIPS,
            ),
            CheckBoxSettingBinding(
                fasterPathHoverPreviewCheckBox,
                OpenCodeSettingsTab.PANEL,
                { fasterPathHoverPreview },
                { value -> fasterPathHoverPreview = value },
                OpenCodeUiSetting.PATH_HOVER_PREVIEW,
            ),
            CheckBoxSettingBinding(
                syncThemeWithIdeCheckBox,
                OpenCodeSettingsTab.PANEL,
                { syncThemeWithIde },
                { value -> syncThemeWithIde = value },
                OpenCodeUiSetting.IDE_THEME_SYNC,
            ),
            CheckBoxSettingBinding(
                suppressProjectSwitchPromptsCheckBox,
                OpenCodeSettingsTab.PANEL,
                { suppressProjectSwitchPrompts },
                { value -> suppressProjectSwitchPrompts = value },
                OpenCodeUiSetting.PROJECT_SWITCH_PROMPT_SUPPRESSION,
            ),
            CheckBoxSettingBinding(
                mirrorBrowserCursorCheckBox,
                OpenCodeSettingsTab.PANEL,
                { mirrorBrowserCursor },
                { value -> mirrorBrowserCursor = value },
                OpenCodeUiSetting.BROWSER_CURSOR_MIRROR,
            ),
            CheckBoxSettingBinding(
                recoverStalledEventStreamCheckBox,
                OpenCodeSettingsTab.PANEL,
                { recoverStalledEventStream },
                { value -> recoverStalledEventStream = value },
                OpenCodeUiSetting.EVENT_STREAM_WATCHDOG,
            ),
            CheckBoxSettingBinding(
                recoverFailedChunkLoadsCheckBox,
                OpenCodeSettingsTab.PANEL,
                { recoverFailedChunkLoads },
                { value -> recoverFailedChunkLoads = value },
                OpenCodeUiSetting.CHUNK_LOAD_RECOVERY,
            ),
            CheckBoxSettingBinding(
                recoverStalledRendererCheckBox,
                OpenCodeSettingsTab.PANEL,
                { recoverStalledRenderer },
                { value -> recoverStalledRenderer = value },
                OpenCodeUiSetting.RENDERER_WATCHDOG,
            ),
            // System notifications need no page interaction: the Kotlin-side event consumer
            // re-checks the setting on every event.
            CheckBoxSettingBinding(
                notifyOpenCodeUpdatesCheckBox,
                OpenCodeSettingsTab.SERVER,
                { notifyOpenCodeUpdates },
                { value -> notifyOpenCodeUpdates = value },
            ),
            CheckBoxSettingBinding(
                enableSystemNotificationsCheckBox,
                OpenCodeSettingsTab.PANEL,
                { enableSystemNotifications },
                { value -> enableSystemNotifications = value },
            ),
            CheckBoxSettingBinding(
                enablePermissionNotificationActionsCheckBox,
                OpenCodeSettingsTab.PANEL,
                { enablePermissionNotificationActions },
                { value -> enablePermissionNotificationActions = value },
            ),
            CheckBoxSettingBinding(
                showAgentStatusBadgeCheckBox,
                OpenCodeSettingsTab.PANEL,
                { showAgentStatusBadge },
                { value -> showAgentStatusBadge = value },
                OpenCodeUiSetting.AGENT_STATUS_BADGE,
            ),
            CheckBoxSettingBinding(
                warnForeignSessionCheckBox,
                OpenCodeSettingsTab.PANEL,
                { warnForeignSession },
                { value -> warnForeignSession = value },
                OpenCodeUiSetting.FOREIGN_SESSION_WARNING,
            ),
            CheckBoxSettingBinding(
                autoContinueInterruptedSessionsCheckBox,
                OpenCodeSettingsTab.PANEL,
                { autoContinueInterruptedSessions },
                { value -> autoContinueInterruptedSessions = value },
            ),
            CheckBoxSettingBinding(
                autoStartSharedServiceCheckBox,
                OpenCodeSettingsTab.SERVER,
                { autoStartSharedService },
                { value -> autoStartSharedService = value },
            ),
            CheckBoxSettingBinding(
                waitForIntellijMcpServerCheckBox,
                OpenCodeSettingsTab.SERVER,
                { waitForIntellijMcpServer },
                { value -> waitForIntellijMcpServer = value },
            ),
            CheckBoxSettingBinding(
                enableServerLogsCheckBox,
                OpenCodeSettingsTab.SERVER,
                { enableServerLogs },
                { value -> enableServerLogs = value },
            ),
            CheckBoxSettingBinding(
                logNavigationMissesCheckBox,
                OpenCodeSettingsTab.SERVER,
                { logNavigationMisses },
                { value -> logNavigationMisses = value },
            ),
        )

    override fun getDisplayName(): String = "OpenCode Web Panel"

    override fun createComponent(): JComponent {
        return try {
            createSettingsComponent()
        } catch (error: Throwable) {
            Logger.getInstance(OpenCodeSettingsConfigurable::class.java)
                .error("Failed to create OpenCode Web Panel settings", error)
            openCodeWrappingText(
                    "Failed to open OpenCode settings.\n${error.javaClass.simpleName}: ${error.message.orEmpty()}",
                )
                .also { panel = it }
        }
    }

    private fun createSettingsComponent(): JComponent {
        installControlListenersOnce()
        val companion = companionAvailability()

        val serverPanel = panel {
            group("Host CLI") {
                buttonsGroup {
                    row {
                        cell(autoHostRadioButton)
                            .comment(
                                "Use Shared Service when supported and enabled, otherwise Dedicated Server.",
                                MAX_LINE_LENGTH_WORD_WRAP,
                            )
                    }
                    row {
                        cell(dedicatedRadioButton)
                            .comment(
                                "Start a separate server for each OpenCode directory (1.x or 2.x).",
                                MAX_LINE_LENGTH_WORD_WRAP,
                            )
                    }
                    row {
                        cell(sharedRadioButton)
                            .comment(
                                "OpenCode manages the password, proxy and port for the panel, Desktop and TUI.",
                                MAX_LINE_LENGTH_WORD_WRAP,
                            )
                    }
                }
                row {
                    cell(autoStartSharedServiceCheckBox)
                        .comment("If off, the panel still connects to a running service.")
                }
                row {
                    comment(
                        "Applies to all Host CLI projects. Choose Docker Sandbox in <a href=\"project\">project settings</a>.",
                        MAX_LINE_LENGTH_WORD_WRAP,
                        action = HyperlinkEventAction { openProjectSettings() },
                    )
                }
            }
            group("OpenCode Executable") {
                buttonsGroup {
                    row {
                        cell(autoBinaryRadioButton)
                            .comment(
                                "Look for the standalone CLI first, then the CLI bundled with Desktop.",
                                MAX_LINE_LENGTH_WORD_WRAP,
                            )
                    }
                    row {
                        cell(customBinaryRadioButton).gap(RightGap.SMALL)
                        cell(binaryPathField).resizableColumn().align(AlignX.FILL)
                    }
                    row { cell(binaryStatus).resizableColumn().align(AlignX.FILL) }
                }
            }
            group("Authentication") {
                row("Password:") { cell(passwordField).resizableColumn().align(AlignX.FILL) }
                row {
                    cell(showPasswordButton).gap(RightGap.SMALL)
                    cell(copyPasswordButton).gap(RightGap.SMALL)
                    cell(generatePasswordButton)
                }
                row { cell(hintLabel).resizableColumn().align(AlignX.FILL) }
                row {
                    comment(
                        "Protects Dedicated Server and Docker Sandbox. Stored in the IDE's password safe.",
                        MAX_LINE_LENGTH_WORD_WRAP,
                    )
                }
            }
            group("HTTP Proxy") {
                buttonsGroup {
                    row {
                        cell(ideProxyRadioButton)
                            .comment(
                                "Includes auto-detect and PAC; PAC is resolved for a generic HTTPS address.",
                                MAX_LINE_LENGTH_WORD_WRAP,
                            )
                    }
                    row {
                        cell(environmentProxyRadioButton)
                            .comment(
                                "Use the IDE process’s HTTP_PROXY and HTTPS_PROXY.",
                            )
                    }
                    row { cell(noProxyRadioButton).comment("Provider traffic goes out directly.") }
                }
                row {
                    comment(
                        "Applies to Dedicated Server only. Docker manages the sandbox proxy.",
                        MAX_LINE_LENGTH_WORD_WRAP,
                    )
                }
            }
            group("IntelliJ MCP") {
                row { cell(hostMcpStatus).resizableColumn().align(AlignX.FILL) }
                row {
                        cell(openMcpServerSettingsLink)
                        cell(copyHostMcpEndpointLink)
                        cell(refreshHostMcpSetupLink)
                    }
                    .topGap(TopGap.SMALL)
                row {
                        cell(waitForIntellijMcpServerCheckBox)
                            .comment(
                                "Wait up to 30 seconds if the MCP server is enabled and still starting.",
                                MAX_LINE_LENGTH_WORD_WRAP,
                            )
                    }
                    .topGap(TopGap.SMALL)
                row {
                        when (companion) {
                            OpenCodeCompanionLinks.Availability.INSTALLED ->
                                link("LLM Subscription Usage settings…") {
                                        panel?.let { OpenCodeCompanionLinks.openUsageSettings(it) }
                                    }
                                    .comment(
                                        "Select MCP URL Sync to follow port changes. Add missing entries in OpenCode first.",
                                        MAX_LINE_LENGTH_WORD_WRAP,
                                    )
                            OpenCodeCompanionLinks.Availability.NOT_INSTALLED ->
                                browserLink(
                                        "About LLM Subscription Usage",
                                        OpenCodeCompanionLinks.MARKETPLACE_URL,
                                    )
                                    .comment(
                                        "This optional plugin keeps existing MCP URLs in sync when the IDE port changes.",
                                        MAX_LINE_LENGTH_WORD_WRAP,
                                    )
                            OpenCodeCompanionLinks.Availability.UNSUPPORTED_IDE ->
                                comment(
                                    "LLM Subscription Usage requires IDE 2026.1 or later. Core panel features remain available.",
                                    MAX_LINE_LENGTH_WORD_WRAP,
                                )
                        }
                    }
                    .topGap(TopGap.SMALL)
            }
            group("Logs") {
                row {
                    cell(enableServerLogsCheckBox)
                        .comment(
                            "Dedicated Server and Docker Sandbox only. Old logs are removed automatically.",
                            MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
                indent {
                    row {
                        cell(serverLogPathButtons.copyButton).gap(RightGap.SMALL)
                        cell(serverLogPathButtons.revealButton)
                    }
                }
                row {
                    cell(logNavigationMissesCheckBox)
                        .comment(
                            "Keeps the latest 100 misses in a per-project file in the IDE log directory.",
                            MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
                indent {
                    row {
                        cell(navigationLogPathButtons.copyButton).gap(RightGap.SMALL)
                        cell(navigationLogPathButtons.revealButton)
                    }
                }
            }
            group("Updates") {
                row {
                    cell(notifyOpenCodeUpdatesCheckBox)
                        .comment(
                            "Use the lightning bolt to upgrade a sandbox or copy the Host CLI upgrade command.",
                            MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
            }
        }
        val sandboxPanel = panel {
            row {
                comment(
                    "Choose Docker Sandbox in <a href=\"project\">project settings</a> to use this setup.",
                    MAX_LINE_LENGTH_WORD_WRAP,
                    action = HyperlinkEventAction { openProjectSettings() },
                )
            }
            group("sbx Executable") {
                buttonsGroup {
                    row {
                        cell(autoSbxRadioButton)
                            .comment("Searches PATH plus Homebrew and WinGet locations.")
                    }
                    row {
                        cell(customSbxRadioButton).gap(RightGap.SMALL)
                        cell(sbxPathField).resizableColumn().align(AlignX.FILL)
                    }
                    row { cell(sbxStatus).resizableColumn().align(AlignX.FILL) }
                }
            }
            group("Sign-In") {
                row {
                    text(
                        "Sign in to Docker once in a terminal with <code>sbx login</code>.",
                        MAX_LINE_LENGTH_WORD_WRAP,
                    )
                }
            }
            group("Network Policy") {
                row { cell(sbxPolicyHintLabel).resizableColumn().align(AlignX.FILL) }
                row {
                    cell(initSbxPolicyButton)
                        .comment(
                            "Docker’s balanced policy allows common AI APIs and package registries for all sandboxes on this computer. " +
                                "<a href=\"$SBX_POLICY_DOCS_URL\">Docker network defaults</a>",
                            MAX_LINE_LENGTH_WORD_WRAP,
                            action =
                                HyperlinkEventAction { event ->
                                    val href = event.url?.toString() ?: event.description
                                    if (!href.isNullOrBlank()) BrowserUtil.browse(href)
                                },
                        )
                }
            }
        }
        val uiSettingsPanel = panel {
            row {
                comment(
                        "If an update breaks a feature, disable it to reload the panel.",
                        MAX_LINE_LENGTH_WORD_WRAP,
                    )
                    .resizableColumn()
                link("Restore panel defaults") { restorePanelDefaults() }.align(AlignX.RIGHT)
            }
            group("Appearance") {
                row("Zoom:") {
                    cell(uiZoomSpinner).gap(RightGap.SMALL)
                    label("%")
                        .comment("Default: ${OpenCodeSettingsState.DEFAULT_UI_ZOOM_PERCENT}%.")
                }
                row {
                    cell(forceCompactLayoutCheckBox)
                        .comment(
                            "OpenCode 2 expands chat and Home. OpenCode 1 uses the mobile layout.",
                            MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
                row {
                    cell(showResponseModelInCompactLayoutCheckBox)
                        .comment(
                            "See which model answered, even with automatic routing.",
                        )
                }
                row {
                    cell(hideWebsiteButtonCheckBox)
                        .comment("It overlaps the message box in the panel.")
                }
                row {
                    cell(hidePromotionalTipsCheckBox)
                        .comment("Hide install offers for Browse, Voice and other tools.")
                }
                row {
                    cell(fasterPathHoverPreviewCheckBox)
                        .comment("Adds Home and compact previews and speeds up OpenCode 1.x tabs.")
                }
                row {
                    cell(syncThemeWithIdeCheckBox)
                        .comment("Applies while OpenCode's color scheme is set to System.")
                }
                row {
                    cell(mirrorBrowserCursorCheckBox)
                        .comment(
                            "Keep the cursor in sync when moving between text, links and resize handles.",
                            MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
            }
            group("Navigation and Input") {
                row {
                    cell(openFileLinksInIdeCheckBox)
                        .comment("Local links and changed files open in the editor.")
                }
                indent { row { cell(enableCodeNavigationCheckBox) } }
                row {
                    cell(openDiffsInIdeCheckBox)
                        .comment(
                            "Works in chat and the changes list. F4 jumps to the file.",
                        )
                }
                row {
                    cell(openExternalLinksInBrowserCheckBox)
                        .comment("Instead of navigating the panel away from OpenCode.")
                }
                row {
                    cell(enableChatFileDropCheckBox)
                        .comment(
                            "Project files become @path references. Other files and screenshots become attachments.",
                            MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
            }
            group("Notifications and Status") {
                row {
                    cell(enableSystemNotificationsCheckBox)
                        .comment("Clicking one shows its conversation in the panel.")
                }
                indent { row { cell(enablePermissionNotificationActionsCheckBox) } }
                row {
                    cell(showAgentStatusBadgeCheckBox)
                        .comment("While the agent works, and when it waits for your input.")
                }
                row {
                    cell(suppressProjectSwitchPromptsCheckBox)
                        .comment(
                            "Stay in the current conversation when another one needs approval.",
                            MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
                row {
                    cell(warnForeignSessionCheckBox)
                        .comment(
                            "Show a notification and red border outside the OpenCode directory or worktree.",
                            MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
            }
            group("Recovery") {
                row {
                    cell(autoContinueInterruptedSessionsCheckBox)
                        .comment(
                            "After a restart or wake, send “Continue” to recently interrupted chats.<br>" +
                                "This can run tools in any trusted project using Dedicated Server or Docker Sandbox.",
                            MAX_LINE_LENGTH_WORD_WRAP,
                        )
                }
                row {
                    cell(recoverStalledEventStreamCheckBox)
                        .comment("OpenCode 2 reconnects on its own and is left unchanged.")
                }
                row {
                    cell(recoverFailedChunkLoadsCheckBox)
                        .comment(
                            "Retry a failed download of part of the OpenCode interface.",
                        )
                }
                row {
                    cell(recoverStalledRendererCheckBox)
                        .comment(
                            "Reloads the page, then recreates the panel if it stays silent.",
                        )
                }
            }
        }
        val tabs =
            mapOf(
                OpenCodeSettingsTab.SERVER to serverPanel,
                OpenCodeSettingsTab.PANEL to uiSettingsPanel,
                OpenCodeSettingsTab.DOCKER_SANDBOXES to sandboxPanel,
            )
        panel =
            OpenCodeSettingsTabbedPane().apply {
                OpenCodeSettingsTab.entries.forEach { addTab(it.title, tabs.getValue(it)) }
                addChangeListener { hidePassword() }
                pendingTab?.let { selectedIndex = it.ordinal }
                pendingTab = null
            }
        reset()
        checkSbxPolicy()
        if (!buildingSearchIndex()) {
            refreshHostMcpSetup()
            // Settings keeps the page alive while the user changes MCP on another page.
            // Recheck on return without resetting edits or repeating the initial probe.
            var shown = false
            panel!!.addHierarchyListener { event ->
                if (
                    event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L &&
                        event.component === panel &&
                        event.component.isShowing
                ) {
                    if (shown) refreshHostMcpSetup()
                    shown = true
                }
            }
        }
        return panel!!
    }

    private fun refreshHostMcpSetup() {
        val generation = hostMcpSetupGeneration.incrementAndGet()
        val app = ApplicationManager.getApplication()
        hostMcpSetup = null
        hostMcpStatus.show(OpenCodeStatusDot.ATTENTION, "Checking IntelliJ MCP setup…")
        openMcpServerSettingsLink.isVisible = false
        copyHostMcpEndpointLink.isVisible = false
        copyHostMcpEndpointLink.isEnabled = false
        refreshHostMcpSetupLink.isEnabled = false
        app.executeOnPooledThread {
            val setup = runCatching {
                hostMcpSetupProvider()
            }
                .getOrElse {
                    OpenCodeHostMcpSetupStatus(
                        IntellijMcpServerStartupStatus(
                            IntellijMcpServerStartupState.UNAVAILABLE,
                            "Could not read IntelliJ MCP setup",
                        ),
                        OpenCodeHostMcpEntryState.MISSING,
                        null,
                    )
                }
            app.invokeLater(
                {
                    if (generation != hostMcpSetupGeneration.get() || panel == null)
                        return@invokeLater
                    hostMcpSetup = setup
                    showHostMcpSetup()
                    refreshHostMcpSetupLink.isEnabled = true
                },
                ModalityState.any(),
            )
        }
    }

    private fun showHostMcpSetup() {
        val setup = hostMcpSetup?.forHostVersion(hostMcpVersion) ?: return
        val view = hostMcpSetupView(setup)
        hostMcpStatus.show(view.dot, view.summary, view.detail)
        openMcpServerSettingsLink.isVisible =
            setup.server.state == IntellijMcpServerStartupState.DISABLED
        copyHostMcpEndpointFeedbackTimer.stop()
        copyHostMcpEndpointLink.text = "Copy endpoint"
        copyHostMcpEndpointLink.isVisible = setup.endpoint != null
        copyHostMcpEndpointLink.isEnabled = setup.endpoint != null
    }

    private fun copyHostMcpEndpoint() {
        val endpoint = hostMcpSetup?.forHostVersion(hostMcpVersion)?.endpoint ?: return
        CopyPasteManager.getInstance().setContents(StringSelection(endpoint))
        copyHostMcpEndpointLink.text = "Copied"
        copyHostMcpEndpointFeedbackTimer.restart()
    }

    override fun isModified(): Boolean {
        val settings = OpenCodeSettingsState.getInstance()
        val passwordModified = passwordEdited()
        val binaryModeModified = selectedBinaryMode() != settings.binaryModeValue()
        val binaryPathModified = binaryPath() != settings.binaryPath.trim()
        val sbxBinaryModeModified = selectedSbxBinaryMode() != settings.sbxBinaryModeValue()
        val sbxBinaryPathModified = sbxPath() != settings.sbxBinaryPath.trim()
        val proxyModified = isProxySettingModified(settings)
        val checkBoxSettingsModified = checkBoxSettingBindings.any {
            it.checkBox.isSelected != it.read(settings)
        }
        val uiZoomModified =
            uiZoomPercent() != OpenCodeSettingsState.sanitizeUiZoomPercent(settings.uiZoomPercent)
        return selectedSharedService() != settings.useSharedService ||
            passwordModified ||
            binaryModeModified ||
            binaryPathModified ||
            sbxBinaryModeModified ||
            sbxBinaryPathModified ||
            proxyModified ||
            checkBoxSettingsModified ||
            uiZoomModified
    }

    override fun apply() {
        val settings = OpenCodeSettingsState.getInstance()
        validateChangedExecutables(settings)
        val selection = selectedSharedService()
        val registry = OpenCodeServerBackendRegistry.getInstance()
        val shared = registry.usesSharedService()
        val nextShared =
            if (
                selection != settings.useSharedService ||
                    openCodeExecutableForLaunch() != settings.executablePath()
            )
                resolveHostSelection(selection, openCodeExecutableForLaunch())
            else shared
        val switching = shared != nextShared
        val hostChanged = switching || (!shared && hostLaunchChanged(settings))
        val sandboxChanged = sandboxLaunchChanged(settings)
        // Before anything is saved, so declining leaves every setting and server unchanged.
        confirmServerRestart(
            appRestartScope(passwordEdited(), hostChanged, sandboxChanged),
            nextShared,
        )
        passwordLoadGeneration.incrementAndGet()
        passwordLoading = false
        val editedPassword = password().takeIf { it != savedPassword }
        val oldUiZoomPercent = OpenCodeSettingsState.sanitizeUiZoomPercent(settings.uiZoomPercent)
        val oldSystemNotificationsEnabled = settings.enableSystemNotifications
        val oldPermissionActionsEnabled = settings.enablePermissionNotificationActions
        val pendingBroadcasts = checkBoxSettingBindings.mapNotNull { binding ->
            val uiSetting = binding.uiSetting ?: return@mapNotNull null
            val newValue = binding.checkBox.isSelected
            if (binding.read(settings) == newValue) return@mapNotNull null
            uiSetting to newValue
        }

        val passwordUpdate = resolveAndSavePasswordOffEdt(editedPassword)
        val oldPassword = passwordUpdate.previous
        val nextPassword = passwordUpdate.current
        savedPassword = nextPassword
        hidePassword()
        setPasswordText(nextPassword)
        passwordLoadError = null

        val nextBinaryMode = selectedBinaryMode()
        val nextBinaryPath = binaryPath()
        val nextSbxBinaryMode = selectedSbxBinaryMode()
        val nextSbxBinaryPath = sbxPath()
        val nextUiZoomPercent = uiZoomPercent()
        settings.binaryMode = nextBinaryMode.name
        settings.binaryPath = nextBinaryPath
        settings.useSharedService = selection
        registry.hostSelectionApplied()
        settings.sbxBinaryMode = nextSbxBinaryMode.name
        settings.sbxBinaryPath = nextSbxBinaryPath
        if (sandboxChanged) {
            // A check of an unapplied path must not change what the saved executable can use.
            settings.sbxNetworkPolicyConsent =
                policyCheckedExecutable == settings.sbxExecutablePath() &&
                    policyStatus == SbxPolicyStatus.PRESENT
        }
        settings.proxyMode = selectedProxyMode().name
        checkBoxSettingBindings.forEach { it.write(settings, it.checkBox.isSelected) }
        settings.uiZoomPercent = nextUiZoomPercent
        binaryPathField.text = nextBinaryPath
        sbxPathField.text = nextSbxBinaryPath
        updatePasswordHint()
        updateBinaryControls()
        updateSbxControls()
        updateRuntimeControls()
        updateUiDependencyControls()
        val scope = appRestartScope(oldPassword != nextPassword, hostChanged, sandboxChanged)
        if (scope != null) {
            // Restart what was in use; a server the user stopped stays stopped until started.
            val inUse =
                registry
                    .backends()
                    .filter {
                        (switching || it.ownsProcess) &&
                            scope.covers(it.backendId) &&
                            it.getLifecycleState() != OpenCodeServerLifecycleState.STOPPED
                    }
                    .mapTo(HashSet()) { it.backendId }
            if (scope != OpenCodeRestartScope.SBX) registry.stopAllNativeBackends()
            if (switching)
                registry.backends().filterNot { it.ownsProcess }.forEach { it.stopServer() }
            if (scope != OpenCodeRestartScope.NATIVE) registry.stopAllSbxBackends()
            ApplicationManager.getApplication()
                .messageBus
                .syncPublisher(OpenCodeSettingsListener.TOPIC)
                .serverRestartRequested(scope, inUse)
        }
        if (oldUiZoomPercent != nextUiZoomPercent) {
            ApplicationManager.getApplication()
                .messageBus
                .syncPublisher(OpenCodeSettingsListener.TOPIC)
                .uiZoomChanged(nextUiZoomPercent)
        }
        if (pendingBroadcasts.isNotEmpty()) {
            val publisher =
                ApplicationManager.getApplication()
                    .messageBus
                    .syncPublisher(OpenCodeSettingsListener.TOPIC)
            pendingBroadcasts.forEach { (setting, enabled) ->
                publisher.uiSettingChanged(setting, enabled)
            }
        }
        if (
            oldSystemNotificationsEnabled != settings.enableSystemNotifications ||
                settings.enableSystemNotifications &&
                    oldPermissionActionsEnabled != settings.enablePermissionNotificationActions
        ) {
            ApplicationManager.getApplication()
                .messageBus
                .syncPublisher(OpenCodeSettingsListener.TOPIC)
                .systemNotificationsChanged(settings.enableSystemNotifications)
        }
    }

    override fun reset() {
        val settings = OpenCodeSettingsState.getInstance()
        resetting = true
        try {
            when (settings.useSharedService) {
                null -> autoHostRadioButton.isSelected = true
                true -> sharedRadioButton.isSelected = true
                false -> dedicatedRadioButton.isSelected = true
            }
            when (settings.binaryModeValue()) {
                OpenCodeBinaryMode.AUTO -> autoBinaryRadioButton.isSelected = true
                OpenCodeBinaryMode.CUSTOM -> customBinaryRadioButton.isSelected = true
            }
            binaryPathField.text = settings.binaryPath.trim()
            when (settings.sbxBinaryModeValue()) {
                OpenCodeBinaryMode.AUTO -> autoSbxRadioButton.isSelected = true
                OpenCodeBinaryMode.CUSTOM -> customSbxRadioButton.isSelected = true
            }
            sbxPathField.text = settings.sbxBinaryPath.trim()
            prefilledOpenCodePath = null
            prefilledSbxPath = null
        } finally {
            resetting = false
        }
        when (settings.proxyModeValue()) {
            OpenCodeProxyMode.IDE -> ideProxyRadioButton.isSelected = true
            OpenCodeProxyMode.ENVIRONMENT -> environmentProxyRadioButton.isSelected = true
            OpenCodeProxyMode.NONE -> noProxyRadioButton.isSelected = true
        }
        checkBoxSettingBindings.forEach { it.checkBox.isSelected = it.read(settings) }
        uiZoomSpinner.value = OpenCodeSettingsState.sanitizeUiZoomPercent(settings.uiZoomPercent)
        loadPasswordField()
        updatePasswordHint()
        updateBinaryControls()
        updateSbxControls()
        updateRuntimeControls()
        updateUiDependencyControls()
        scheduleExecutableProbe()
    }

    override fun disposeUIResources() {
        panel = null
        passwordLoadGeneration.incrementAndGet()
        hidePassword()
        savedPassword = null
        setPasswordText(null)
        policyCheckGeneration.incrementAndGet()
        policyStatus = SbxPolicyStatus.UNKNOWN
        policyCheckedExecutable = null
        probeGeneration.incrementAndGet()
        probeTimer.stop()
        hostMcpSetupGeneration.incrementAndGet()
        copyHostMcpEndpointFeedbackTimer.stop()
        hostMcpSetup = null
        hostMcpVersion = null
    }

    /**
     * The stored consent flag only says a policy existed once; a policy set up in a terminal, by
     * the organisation, or removed since is only visible live. Setup requires a fresh, conclusive
     * check and a separate confirmation after the user clicks the setup button.
     */
    private fun checkSbxPolicy(setUpIfAbsent: Boolean = false) {
        val app = ApplicationManager.getApplication()
        // Building searchable options creates this page headless; never run sbx there.
        if (
            app.isUnitTestMode ||
                app.isHeadlessEnvironment ||
                policyStatus == SbxPolicyStatus.SETTING_UP
        )
            return
        val generation = policyCheckGeneration.incrementAndGet()
        val executable = sbxExecutableForChecks()
        policyCheckedExecutable = executable
        val modality =
            if (setUpIfAbsent) ModalityState.stateForComponent(initSbxPolicyButton)
            else ModalityState.any()
        policyStatus = SbxPolicyStatus.CHECKING
        policyCheckDetail = null
        updateRuntimeControls()
        app.executeOnPooledThread {
            val resolved = runCatching {
                OpenCodeServerProtocol.detectExecutablePath(executable)
            }
                .getOrNull()
            val result = resolved?.let { sbx ->
                runCatching {
                    SbxProcessRunner.run(
                        SbxCli.buildPolicyLsCommand(sbx),
                        emptyMap(),
                        15_000L,
                    )
                }
                    .getOrNull()
            }
            val check = sbxPolicyCheckOf(resolved != null, result)
            app.invokeLater(
                {
                    if (
                        generation != policyCheckGeneration.get() ||
                            panel == null ||
                            executable != sbxExecutableForChecks()
                    ) {
                        return@invokeLater
                    }
                    policyStatus = check.status
                    policyCheckDetail = check.detail
                    rememberPolicyForSavedExecutable()
                    updateRuntimeControls()
                    if (
                        setUpIfAbsent &&
                            initSbxPolicyButton.isShowing &&
                            resolved != null &&
                            check.status == SbxPolicyStatus.ABSENT
                    ) {
                        initializeSbxPolicy(resolved, modality)
                    }
                },
                modality,
            )
        }
    }

    private fun rememberPolicyForSavedExecutable() {
        val settings = OpenCodeSettingsState.getInstance()
        if (policyCheckedExecutable != settings.sbxExecutablePath()) return
        when (policyStatus) {
            SbxPolicyStatus.PRESENT -> settings.sbxNetworkPolicyConsent = true
            SbxPolicyStatus.ABSENT -> settings.sbxNetworkPolicyConsent = false
            else -> Unit
        }
    }

    /** The sbx the form selects, applied or not; a blank custom path falls back like a start. */
    private fun sbxExecutableForChecks(): String =
        if (customSbxRadioButton.isSelected) sbxPath().ifBlank { SbxCli.DEFAULT_EXECUTABLE }
        else SbxCli.DEFAULT_EXECUTABLE

    /** A cleared field keeps the stored password, so only a non-blank new value counts. */
    private fun passwordEdited(): Boolean = password().let { it != null && it != savedPassword }

    /**
     * Compares what a start would launch, not the raw fields: a path left in the disabled field
     * under Auto detect changes nothing a server uses.
     */
    private fun hostLaunchChanged(settings: OpenCodeSettingsState): Boolean =
        openCodeExecutableForLaunch() != settings.executablePath() ||
            selectedProxyMode() != settings.proxyModeValue()

    private fun sandboxLaunchChanged(settings: OpenCodeSettingsState): Boolean =
        sbxExecutableForChecks() != settings.sbxExecutablePath()

    private fun openCodeExecutableForLaunch(): String =
        if (customBinaryRadioButton.isSelected) {
            binaryPath().ifBlank { OpenCodeSettingsState.DEFAULT_EXECUTABLE }
        } else {
            OpenCodeSettingsState.DEFAULT_EXECUTABLE
        }

    private fun selectedSharedService(): Boolean? =
        when {
            sharedRadioButton.isSelected -> true
            dedicatedRadioButton.isSelected -> false
            else -> null
        }

    private fun confirmServerRestart(scope: OpenCodeRestartScope?, nextShared: Boolean) {
        if (scope == null || ApplicationManager.getApplication().isUnitTestMode) return
        val interrupted =
            OpenCodeServerBackendRegistry.getInstance().backends().filter {
                it.ownsProcess &&
                    scope.covers(it.backendId) &&
                    it.getLifecycleState().isInterruptible()
            }
        val host = interrupted.count { OpenCodeServerBackend.isNative(it.backendId) }
        if (
            !confirmOpenCodeServersRestart(
                panel,
                host,
                interrupted.size - host,
                nextShared,
            )
        ) {
            throw applyCancelled()
        }
    }

    private fun resolveAndSavePasswordOffEdt(
        editedPassword: String?,
    ): OpenCodePasswordStore.PasswordUpdate {
        val store = OpenCodePasswordStore.getInstance()
        val operation =
            ThrowableComputable<OpenCodePasswordStore.PasswordUpdate, Exception> {
                store.resolveAndSaveBlocking(editedPassword)
            }
        val app = ApplicationManager.getApplication()
        return try {
            if (app.isDispatchThread && !app.isUnitTestMode) {
                ProgressManager.getInstance()
                    .runProcessWithProgressSynchronously(
                        operation,
                        "Saving OpenCode Password",
                        false,
                        null,
                    )
            } else {
                operation.compute()
            }
        } catch (error: Exception) {
            passwordLoadError =
                "Could not save password to secure storage: ${error.message ?: error::class.java.simpleName}"
            updatePasswordHint()
            selectTab(OpenCodeSettingsTab.SERVER)
            throw ConfigurationException(passwordLoadError!!)
        }
    }

    /**
     * The controls are fields of this configurable, so they survive `disposeUIResources()` and a
     * later `createComponent()`; registering listeners per creation would stack duplicates that
     * fire actions (e.g. password generation) multiple times per click.
     */
    private fun installControlListenersOnce() {
        if (controlListenersInstalled) return
        controlListenersInstalled = true
        ButtonGroup().apply {
            add(autoHostRadioButton)
            add(dedicatedRadioButton)
            add(sharedRadioButton)
        }
        ButtonGroup().apply {
            add(autoBinaryRadioButton)
            add(customBinaryRadioButton)
        }
        ButtonGroup().apply {
            add(autoSbxRadioButton)
            add(customSbxRadioButton)
        }
        ButtonGroup().apply {
            add(ideProxyRadioButton)
            add(environmentProxyRadioButton)
            add(noProxyRadioButton)
        }
        autoBinaryRadioButton.addItemListener { event ->
            hostMcpVersion = null
            // Back to Auto detect: drop an untouched prefill so the form is unmodified again.
            if (event.stateChange == ItemEvent.SELECTED && !resetting) {
                if (prefilledOpenCodePath != null && binaryPath() == prefilledOpenCodePath) {
                    binaryPathField.text = OpenCodeSettingsState.getInstance().binaryPath.trim()
                }
                prefilledOpenCodePath = null
            }
            updateBinaryControls()
            scheduleExecutableProbe()
        }
        customBinaryRadioButton.addItemListener { event ->
            hostMcpVersion = null
            // Choosing a custom path starts from what auto detection found.
            if (event.stateChange == ItemEvent.SELECTED && !resetting && binaryPath().isEmpty()) {
                detectedOpenCodePath?.let {
                    binaryPathField.text = it
                    prefilledOpenCodePath = it
                }
            }
            updateBinaryControls()
            scheduleExecutableProbe()
        }
        autoSbxRadioButton.addItemListener { event ->
            if (event.stateChange == ItemEvent.SELECTED && !resetting) {
                if (prefilledSbxPath != null && sbxPath() == prefilledSbxPath) {
                    sbxPathField.text = OpenCodeSettingsState.getInstance().sbxBinaryPath.trim()
                }
                prefilledSbxPath = null
            }
            updateSbxControls()
            scheduleExecutableProbe()
        }
        customSbxRadioButton.addItemListener { event ->
            if (event.stateChange == ItemEvent.SELECTED && !resetting && sbxPath().isEmpty()) {
                detectedSbxPath?.let {
                    sbxPathField.text = it
                    prefilledSbxPath = it
                }
            }
            updateSbxControls()
            scheduleExecutableProbe()
        }
        // Probe typed paths once typing ends (focus leaves the field), not on every pause: a
        // partial path could resolve to an unrelated program and run it. Browsing and prefills
        // change the text without focus and probe right away.
        for (field in listOf(binaryPathField.textField, sbxPathField.textField)) {
            field.document.addDocumentListener(
                object : DocumentAdapter() {
                    override fun textChanged(e: DocumentEvent) {
                        if (field === binaryPathField.textField) hostMcpVersion = null
                        if (field.isFocusOwner) {
                            // A pending timer must not launch a partially typed path. Ignore any
                            // older check, even if the user later types the original path again.
                            probeTimer.stop()
                            probeGeneration.incrementAndGet()
                            if (field === sbxPathField.textField) {
                                sbxStatus.show(null, "")
                                invalidatePolicySelection()
                            } else binaryStatus.show(null, "")
                        } else scheduleExecutableProbe()
                    }
                },
            )
            field.addFocusListener(
                object : FocusAdapter() {
                    override fun focusLost(e: FocusEvent) = scheduleExecutableProbe()
                },
            )
        }
        passwordField.document.addDocumentListener(
            object : DocumentAdapter() {
                override fun textChanged(e: DocumentEvent) {
                    copyPasswordButton.resetFeedback()
                    updatePasswordHint()
                }
            },
        )
        passwordField.addHierarchyListener { event ->
            if (
                event.changeFlags and HierarchyEvent.SHOWING_CHANGED.toLong() != 0L &&
                    !passwordField.isShowing
            ) {
                hidePassword()
            }
        }
        showPasswordButton.addItemListener { updatePasswordVisibility() }
        copyPasswordButton.addActionListener { copyPassword() }
        generatePasswordButton.addActionListener {
            hidePassword()
            setPasswordText(OpenCodePasswordStore.getInstance().generatePasswordForEditing())
        }
        initSbxPolicyButton.addActionListener {
            // Recheck before setup: a policy may already have been created outside the IDE.
            checkSbxPolicy(setUpIfAbsent = policyStatus == SbxPolicyStatus.ABSENT)
        }
        dedicatedRadioButton.addItemListener { updateUiDependencyControls() }
        openFileLinksInIdeCheckBox.addItemListener { updateUiDependencyControls() }
        enableSystemNotificationsCheckBox.addItemListener { updateUiDependencyControls() }
    }

    private fun password(): String? = String(passwordField.password).trim().ifBlank { null }

    private fun selectedBinaryMode(): OpenCodeBinaryMode {
        return if (customBinaryRadioButton.isSelected) OpenCodeBinaryMode.CUSTOM
        else OpenCodeBinaryMode.AUTO
    }

    private fun binaryPath(): String = binaryPathField.text.trim()

    private fun selectedSbxBinaryMode(): OpenCodeBinaryMode {
        return if (customSbxRadioButton.isSelected) OpenCodeBinaryMode.CUSTOM
        else OpenCodeBinaryMode.AUTO
    }

    private fun sbxPath(): String = sbxPathField.text.trim()

    private fun selectedProxyMode(): OpenCodeProxyMode {
        return when {
            environmentProxyRadioButton.isSelected -> OpenCodeProxyMode.ENVIRONMENT
            noProxyRadioButton.isSelected -> OpenCodeProxyMode.NONE
            else -> OpenCodeProxyMode.IDE
        }
    }

    private fun isProxySettingModified(settings: OpenCodeSettingsState): Boolean {
        return selectedProxyMode() != settings.proxyModeValue()
    }

    private fun uiZoomPercent(): Int {
        return OpenCodeSettingsState.sanitizeUiZoomPercent(
            (uiZoomSpinner.value as? Number)?.toInt()
                ?: OpenCodeSettingsState.DEFAULT_UI_ZOOM_PERCENT,
        )
    }

    private fun loadPasswordField() {
        if (buildingSearchIndex()) return
        val store = OpenCodePasswordStore.getInstance()
        val cachedPassword = store.cachedPassword()
        hidePassword()
        savedPassword = cachedPassword
        setPasswordText(cachedPassword)

        val generation = passwordLoadGeneration.incrementAndGet()
        passwordLoading = cachedPassword == null
        passwordLoadError = null
        updatePasswordHint()

        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching { store.loadFreshBlocking() }
            ApplicationManager.getApplication()
                .invokeLater(
                    {
                        if (generation != passwordLoadGeneration.get()) return@invokeLater
                        passwordLoading = false
                        result.fold(
                            onSuccess = { loadedPassword ->
                                savedPassword = loadedPassword
                                if (
                                    password() == cachedPassword && loadedPassword != cachedPassword
                                ) {
                                    hidePassword()
                                    setPasswordText(loadedPassword)
                                }
                            },
                            onFailure = { error ->
                                if (cachedPassword == null) {
                                    passwordLoadError =
                                        "Could not load password from secure storage: ${error.message ?: error::class.java.simpleName}"
                                }
                            },
                        )
                        updatePasswordHint()
                    },
                    ModalityState.any(),
                )
        }
    }

    private fun setPasswordText(password: String?) {
        passwordField.text = password.orEmpty()
    }

    private fun hidePassword() {
        showPasswordButton.isSelected = false
        copyPasswordButton.resetFeedback()
    }

    private fun updatePasswordVisibility() {
        val visible = showPasswordButton.isSelected
        passwordField.echoChar = if (visible) 0.toChar() else hiddenPasswordEchoChar
        val action = if (visible) "Hide" else "Show"
        showPasswordButton.text = action
        showPasswordButton.toolTipText = "$action password"
        showPasswordButton.accessibleContext.accessibleName = "$action password"
    }

    private fun copyPassword() {
        val password = password() ?: return
        Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(password), null)
        copyPasswordButton.copied()
    }

    private fun scheduleExecutableProbe() {
        val app = ApplicationManager.getApplication()
        if (panel == null || app.isUnitTestMode || app.isHeadlessEnvironment) return
        probeGeneration.incrementAndGet()
        invalidatePolicySelection()
        probeTimer.restart()
    }

    private fun invalidatePolicySelection() {
        if (
            policyStatus == SbxPolicyStatus.SETTING_UP ||
                policyCheckedExecutable == sbxExecutableForChecks()
        )
            return
        policyCheckGeneration.incrementAndGet()
        policyCheckedExecutable = null
        policyStatus = SbxPolicyStatus.UNKNOWN
        policyCheckDetail = null
        updateRuntimeControls()
    }

    /**
     * Shows which executables the form would launch, so a wrong path shows before a failed start.
     */
    private fun probeExecutables() {
        if (panel == null) return
        if (sbxExecutableForChecks() != policyCheckedExecutable) checkSbxPolicy()
        val generation = probeGeneration.incrementAndGet()
        val customOpenCode = customBinaryRadioButton.isSelected
        val customSbx = customSbxRadioButton.isSelected
        val openCodeEntered = binaryPath()
        val sbxEntered = sbxPath()
        // Label-only update: run even while the settings dialog is modal, before it is showing.
        val modality = ModalityState.any()
        for (line in listOf(binaryStatus, sbxStatus)) {
            line.summary.foreground = UIUtil.getContextHelpForeground()
            line.show(OpenCodeStatusDot.ATTENTION, "Checking…")
        }
        val app = ApplicationManager.getApplication()
        app.executeOnPooledThread {
            // A probe that throws must end as a status line, never as an IDE error report.
            val unknown = OpenCodeExecutableProbe(null, null)
            val openCode = runCatching {
                OpenCodeExecutableProbes.openCode(
                    if (customOpenCode) openCodeEntered
                    else OpenCodeSettingsState.DEFAULT_EXECUTABLE,
                )
            }
                .getOrDefault(unknown)
            val sbx = runCatching {
                OpenCodeExecutableProbes.sbx(
                    if (customSbx) sbxEntered else SbxCli.DEFAULT_EXECUTABLE,
                )
            }
                .getOrDefault(unknown)
            val autoOpenCode =
                if (customOpenCode) OpenCodeServerProtocol.detectExecutablePath() else openCode.path
            val autoSbx =
                if (customSbx)
                    OpenCodeServerProtocol.detectExecutablePath(SbxCli.DEFAULT_EXECUTABLE)
                else sbx.path
            app.invokeLater(
                {
                    if (generation != probeGeneration.get() || panel == null) return@invokeLater
                    detectedOpenCodePath = autoOpenCode
                    detectedSbxPath = autoSbx
                    hostMcpVersion = openCode.version
                    showStatus(
                        binaryStatus,
                        openCodeExecutableStatus(openCode, customOpenCode, openCodeEntered),
                    )
                    showStatus(sbxStatus, sbxExecutableStatus(sbx, customSbx, sbxEntered))
                },
                modality,
            )
        }
    }

    private fun showStatus(line: OpenCodeStatusLine, status: ExecutableStatus) {
        line.summary.foreground =
            if (status.problem) UIUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
        line.show(
            when {
                status.problem -> OpenCodeStatusDot.ERROR
                status.found -> OpenCodeStatusDot.OK
                else -> OpenCodeStatusDot.INACTIVE
            },
            status.text,
        )
    }

    /**
     * Rejects a newly entered custom path that cannot run; an unchanged saved one is left alone.
     */
    private fun validateChangedExecutables(settings: OpenCodeSettingsState) {
        if (
            customBinaryRadioButton.isSelected &&
                (settings.binaryModeValue() != OpenCodeBinaryMode.CUSTOM ||
                    binaryPath() != settings.binaryPath.trim())
        ) {
            requireRunnable(binaryPath(), "OpenCode", OpenCodeSettingsTab.SERVER)
        }
        if (
            customSbxRadioButton.isSelected &&
                (settings.sbxBinaryModeValue() != OpenCodeBinaryMode.CUSTOM ||
                    sbxPath() != settings.sbxBinaryPath.trim())
        ) {
            requireRunnable(sbxPath(), "sbx", OpenCodeSettingsTab.DOCKER_SANDBOXES)
        }
    }

    private fun requireRunnable(path: String, name: String, tab: OpenCodeSettingsTab) {
        val error =
            when {
                path.isEmpty() -> "Enter the $name executable path, or choose Auto detect."
                OpenCodeServerProtocol.detectExecutablePath(path) == null ->
                    "$name executable not found or not executable: $path"
                else -> return
            }
        selectTab(tab)
        throw ConfigurationException(error)
    }

    private fun initializeSbxPolicy(executable: String, modality: ModalityState) {
        val confirmed =
            MessageDialogBuilder.yesNo(
                    "Set Up Sandbox Network Policy",
                    "Docker Sandboxes start with no internet. This runs sbx policy init balanced once " +
                        "on this computer: typical AI APIs and package sites are allowed, and everything " +
                        "else stays blocked.\n\n" +
                        "It applies to every sandbox on this machine, including ones outside IntelliJ. " +
                        "The plugin will not change the policy again afterwards.",
                )
                .yesText("Set Up Policy")
                .noText("Cancel")
                .icon(Messages.getWarningIcon())
                .ask(panel)
        if (!confirmed || panel == null || policyCheckedExecutable != sbxExecutableForChecks())
            return
        val generation = policyCheckGeneration.incrementAndGet()
        policyStatus = SbxPolicyStatus.SETTING_UP
        updateRuntimeControls()
        ApplicationManager.getApplication().executeOnPooledThread {
            val result = runCatching {
                SbxProcessRunner.run(
                    SbxCli.buildPolicyInitCommand(executable),
                    emptyMap(),
                    60_000L,
                )
            }
                .getOrNull()
            ApplicationManager.getApplication()
                .invokeLater(
                    {
                        if (generation != policyCheckGeneration.get() || panel == null)
                            return@invokeLater
                        policyStatus = SbxPolicyStatus.UNKNOWN
                        if (policyCheckedExecutable != sbxExecutableForChecks()) {
                            invalidatePolicySelection()
                            if (!sbxPathField.textField.isFocusOwner) checkSbxPolicy()
                            return@invokeLater
                        }
                        if (result?.exitCode == 0) {
                            policyStatus = SbxPolicyStatus.PRESENT
                            policyCheckDetail = null
                            rememberPolicyForSavedExecutable()
                        } else {
                            val detail =
                                result?.let { "Exit ${it.exitCode}.\n${it.output.takeLast(2000)}" }
                                    ?: "Could not run sbx."
                            Messages.showErrorDialog(
                                panel ?: initSbxPolicyButton,
                                "sbx policy init failed. $detail",
                                "Sandbox Network Policy",
                            )
                            checkSbxPolicy()
                            return@invokeLater
                        }
                        updateRuntimeControls()
                    },
                    modality,
                )
        }
    }

    private fun updatePasswordHint() {
        if (buildingSearchIndex()) {
            hintLabel.isVisible = false
            return
        }
        val currentPassword = password()
        val loadError = passwordLoadError
        var isError = false
        val hint =
            when {
                passwordLoading && currentPassword == null ->
                    "Loading password from secure storage…"
                loadError != null -> {
                    isError = true
                    loadError
                }
                currentPassword == null && savedPassword == null ->
                    "OpenCode generates a password on first start, or you can set one now."
                currentPassword == null -> "Leave blank to keep the saved password."
                currentPassword != savedPassword ->
                    "Apply saves this password and restarts running dedicated and sandbox servers."
                else -> null
            }
        hintLabel.foreground =
            if (isError) UIUtil.getErrorForeground() else UIUtil.getContextHelpForeground()
        hintLabel.text = hint.orEmpty()
        hintLabel.isVisible = hint != null
        if (currentPassword == null) showPasswordButton.isSelected = false
        copyPasswordButton.isEnabled = currentPassword != null
        showPasswordButton.isEnabled = currentPassword != null
    }

    private fun updateBinaryControls() {
        binaryPathField.textField.isEnabled = customBinaryRadioButton.isSelected
    }

    private fun updateSbxControls() {
        sbxPathField.textField.isEnabled = customSbxRadioButton.isSelected
    }

    private fun updateRuntimeControls() {
        if (buildingSearchIndex()) {
            sbxPolicyHintLabel.text = ""
            return
        }
        val settings = OpenCodeSettingsState.getInstance()
        val consented =
            policyCheckedExecutable == settings.sbxExecutablePath() &&
                settings.sbxNetworkPolicyConsent
        val detail = policyCheckDetail?.let { " ($it)" }.orEmpty()
        sbxPolicyHintLabel.text =
            when (policyStatus) {
                SbxPolicyStatus.CHECKING -> "Checking the sandbox network policy…"
                SbxPolicyStatus.SETTING_UP -> "Setting up the sandbox network policy…"
                SbxPolicyStatus.PRESENT ->
                    "Network policy detected. OpenCode uses the existing policy."
                SbxPolicyStatus.ABSENT ->
                    "Set up a network policy to give sandboxes internet access."
                SbxPolicyStatus.UNKNOWN ->
                    if (policyCheckedExecutable == null) {
                        "The network policy will be checked when you finish choosing the sbx executable."
                    } else if (consented) {
                        "A policy was found earlier. The latest check failed$detail."
                    } else {
                        "Could not check the sandbox network policy$detail."
                    }
            }
        val setup = policyStatus == SbxPolicyStatus.ABSENT
        initSbxPolicyButton.text =
            if (setup) "Set Up Default Network Policy…" else "Check Network Policy"
        initSbxPolicyButton.isEnabled =
            policyStatus != SbxPolicyStatus.CHECKING && policyStatus != SbxPolicyStatus.SETTING_UP
        initSbxPolicyButton.toolTipText =
            if (setup) "Set up Docker’s balanced policy for all sandboxes on this computer"
            else "Check the network policy again using the selected sbx executable"
        updateSbxControls()
        updateBinaryControls()
    }

    /** The Panel tab only: executables, password and proxy have no safe "default". */
    private fun restorePanelDefaults() {
        val defaults = OpenCodeSettingsState()
        checkBoxSettingBindings
            .filter { it.tab == OpenCodeSettingsTab.PANEL }
            .forEach { it.checkBox.isSelected = it.read(defaults) }
        uiZoomSpinner.value = defaults.uiZoomPercent
        updateUiDependencyControls()
    }

    /**
     * Opens [tab] now, or when the page is created: links from the project page and the failure
     * card land on the tab that holds what they point to.
     */
    internal fun selectTab(tab: OpenCodeSettingsTab) {
        val tabs = panel as? OpenCodeSettingsTabbedPane
        if (tabs == null) pendingTab = tab else tabs.selectedIndex = tab.ordinal
    }

    private fun updateUiDependencyControls() {
        autoStartSharedServiceCheckBox.isEnabled = !dedicatedRadioButton.isSelected
        enableCodeNavigationCheckBox.isEnabled = openFileLinksInIdeCheckBox.isSelected
        enablePermissionNotificationActionsCheckBox.isEnabled =
            enableSystemNotificationsCheckBox.isSelected
    }

    /** The project page exists only when the dialog was opened from a project window. */
    private fun openProjectSettings() {
        val component = panel ?: return
        val settings = Settings.KEY.getData(DataManager.getInstance().getDataContext(component))
        val target = settings?.find(OpenCodeProjectSettingsConfigurable.ID)
        if (settings != null && target != null) {
            settings.select(target)
        } else {
            Messages.showInfoMessage(
                component,
                "Open Settings from a project window to choose that project's runtime.",
                "Project Runtime Settings",
            )
        }
    }

    companion object {
        private const val FIELD_COLUMNS = 36
        private const val PROBE_DELAY_MILLIS = 400

        /** plugin.xml `applicationConfigurable` id. */
        const val ID = "opencode.web.panel.settings"
        private const val SBX_POLICY_DOCS_URL =
            "https://docs.docker.com/ai/sandboxes/security/defaults/"

        /** Installers put both executables into dot-folders such as ~/.opencode/bin. */
        private fun executableChooser(title: String) =
            FileChooserDescriptorFactory.createSingleFileNoJarsDescriptor()
                .withTitle(title)
                .withShowHiddenFiles(true)
    }
}
