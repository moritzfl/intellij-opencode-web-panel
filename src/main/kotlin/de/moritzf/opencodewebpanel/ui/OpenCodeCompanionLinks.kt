package de.moritzf.opencodewebpanel.ui

import com.intellij.ide.BrowserUtil
import com.intellij.ide.DataManager
import com.intellij.ide.plugins.PluginManagerCore
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.extensions.PluginId
import com.intellij.openapi.options.SearchableConfigurable
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.options.ex.Settings
import com.intellij.openapi.ui.Messages
import javax.swing.JComponent

/** Loose, optional navigation to the companion plugin; no classpath dependency. */
internal object OpenCodeCompanionLinks {
    const val PLUGIN_ID = "de.moritzf.openai-usage-quota"
    const val CONFIGURABLE_ID = "openai.usage.quota.settings"
    const val MCP_TAB = "MCP URL Sync"
    const val MARKETPLACE_URL = "https://plugins.jetbrains.com/plugin/30690-openai-usage-quota"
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

    fun openMcpUrlSync(invoker: JComponent) {
        val context = DataManager.getInstance().getDataContext(invoker)
        val settings = Settings.KEY.getData(context)
        if (settings != null) {
            val target = settings.find(CONFIGURABLE_ID)
            if (target != null) {
                settings.select(target, MCP_TAB)
            } else {
                Messages.showInfoMessage(
                    invoker,
                    "Enable LLM Subscription Usage in Settings → Plugins, then reopen this page.",
                    "Companion Plugin Unavailable",
                )
            }
            return
        }
        ShowSettingsUtil.getInstance().showSettingsDialog(
            CommonDataKeys.PROJECT.getData(context),
            { (it as? SearchableConfigurable)?.id == CONFIGURABLE_ID },
        ) { configurable ->
            (configurable as? SearchableConfigurable)?.enableSearch(MCP_TAB)?.run()
        }
    }

    fun openMarketplace() {
        BrowserUtil.browse(MARKETPLACE_URL)
    }
}
