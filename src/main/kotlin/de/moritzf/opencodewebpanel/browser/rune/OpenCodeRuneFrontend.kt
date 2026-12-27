package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeFrontend
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeLayoutScripts
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol

internal object OpenCodeRuneFrontend : OpenCodeFrontend {
    override val storage = OpenCodeRuneStorage
    override val shortcuts = OpenCodeRuneShortcutScripts
    override val clipboard = OpenCodeRuneClipboard
    override val chunkRecovery = OpenCodeRuneChunkRecovery

    // Rune owns its canvas layout and session hover preview.
    override val layout: OpenCodeLayoutScripts? = null

    // Rune omits the model in narrow panels and offers no web entry point to add it natively.
    override fun buildResponseModelLabelScript(enabled: Boolean): String? = null

    override fun buildFileLinkHandlerScript(
        projectBasePath: String?,
        enabled: Boolean,
        openFileCallback: String?,
        version: String?,
    ): String? {
        if (!enabled || projectBasePath.isNullOrBlank() || openFileCallback == null) return null
        return OpenCodeRuneLinkScripts.buildFileLinkHandlerScript(openFileCallback)
    }

    override fun buildExternalLinkHandlerScript(
        enabled: Boolean,
        openExternalCallback: String?,
    ): String? {
        if (!enabled || openExternalCallback == null) return null
        return OpenCodeRuneLinkScripts.buildExternalLinkHandlerScript(openExternalCallback)
    }

    override fun buildCodeNavigationScript(enabled: Boolean, openCodeCallback: String?): String? {
        if (!enabled || openCodeCallback == null) return null
        return OpenCodeRuneCodeReferences.buildScript(openCodeCallback)
    }

    override fun buildDiffNavigationScript(
        enabled: Boolean,
        openDiffCallback: String?,
        version: String?,
    ): String? {
        if (!enabled || openDiffCallback == null) return null
        return OpenCodeRuneNavigationScripts.buildDiffNavigationScript(
            openDiffCallback,
            groupsWaitCalls = OpenCodeServerProtocol.runeGroupsWaitCalls(version),
        )
    }
}
