package de.moritzf.opencodewebpanel.browser.solid

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeFrontend

/** Solid spans both the original 1.x API and the CLI 2.x API. */
internal object OpenCodeSolidFrontend : OpenCodeFrontend {
    override val layout = OpenCodeSolidLayoutScripts
    override val storage = OpenCodeSolidStorage
    override val shortcuts = OpenCodeSolidShortcutScripts
    override val clipboard = OpenCodeSolidClipboard
    override val chunkRecovery = OpenCodeSolidChunkRecovery

    override fun buildResponseModelLabelScript(enabled: Boolean): String? =
        OpenCodeSolidLayoutScripts.buildResponseModelLabelScript(enabled)

    override fun buildFileLinkHandlerScript(
        projectBasePath: String?,
        enabled: Boolean,
        openFileCallback: String?,
        version: String?,
    ): String? =
        OpenCodeNavigationScripts.buildFileLinkHandlerScript(
            projectBasePath,
            enabled,
            openFileCallback,
            version,
        )

    override fun buildExternalLinkHandlerScript(
        enabled: Boolean,
        openExternalCallback: String?,
    ): String? =
        OpenCodeNavigationScripts.buildExternalLinkHandlerScript(enabled, openExternalCallback)

    override fun buildCodeNavigationScript(enabled: Boolean, openCodeCallback: String?): String? =
        OpenCodeNavigationScripts.buildCodeNavigationScript(enabled, openCodeCallback)

    override fun buildDiffNavigationScript(
        enabled: Boolean,
        openDiffCallback: String?,
        version: String?,
    ): String? =
        OpenCodeNavigationScripts.buildDiffNavigationScript(enabled, openDiffCallback, version)
}
