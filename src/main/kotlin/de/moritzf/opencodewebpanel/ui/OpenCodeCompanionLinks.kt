package de.moritzf.opencodewebpanel.ui

import com.intellij.ide.DataManager
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.ui.Messages
import javax.swing.JComponent

/** Navigate by settings ID. Both plugins are optional, and the IDE moved MCP Server in 263. */
internal object OpenCodeCompanionLinks {
    private const val MCP_SERVER_SETTINGS_ID = "com.intellij.mcpserver.settings"
    const val PLUGIN_ID = "de.moritzf.openai-usage-quota"
    const val CONFIGURABLE_ID = "openai.usage.quota.settings"
    const val MARKETPLACE_URL = "https://plugins.jetbrains.com/plugin/30690-llm-subscription-usage"
    const val MIN_IDE_BUILD = 261

    enum class Availability {
        INSTALLED,
        NOT_INSTALLED,
        UNSUPPORTED_IDE,
    }

    fun forState(installed: Boolean, baselineVersion: Int): Availability =
        if (baselineVersion < MIN_IDE_BUILD) Availability.UNSUPPORTED_IDE
        else if (installed) Availability.INSTALLED else Availability.NOT_INSTALLED

    fun currentAvailability(): Availability {
        val pluginId = PluginId.getId(PLUGIN_ID)
        return forState(
            installed =
                PluginManagerCore.isLoaded(pluginId) && !PluginManagerCore.isDisabled(pluginId),
            baselineVersion = ApplicationInfo.getInstance().build.baselineVersion,
        )
    }

    fun openMcpServerSettings(invoker: JComponent) =
        openSettings(invoker, MCP_SERVER_SETTINGS_ID, "MCP Server")

    fun openUsageSettings(invoker: JComponent) =
        openSettings(invoker, CONFIGURABLE_ID, "LLM Subscription Usage")

    private fun openSettings(invoker: JComponent, id: String, name: String) {
        val settings = Settings.KEY.getData(DataManager.getInstance().getDataContext(invoker))
        val target = settings?.find(id)
        if (settings != null && target != null) {
            // The companion has no search handler for MCP URL Sync. Passing the tab name
            // would filter the whole Settings dialog instead of selecting that tab.
            settings.select(target)
        } else {
            // Optional pages can disappear. ShowSettingsUtil's predicate overload throws then.
            Messages.showInfoMessage(
                invoker,
                "Search Settings for $name. If the page is missing, check Settings → Plugins.",
                "Settings Unavailable",
            )
        }
    }
}
