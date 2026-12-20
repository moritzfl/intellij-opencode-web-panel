package de.moritzf.opencodewebpanel.browser.shared

import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol

/** Page-local behavior. A missing builder result means there is nothing to inject or schedule. */
internal interface OpenCodeFrontend {
    val layout: OpenCodeLayoutScripts?

    fun buildResponseModelLabelScript(enabled: Boolean): String?

    fun buildFileLinkHandlerScript(
        projectBasePath: String?,
        enabled: Boolean,
        openFileCallback: String? = null,
    ): String?

    fun buildExternalLinkHandlerScript(enabled: Boolean, openExternalCallback: String?): String?

    fun buildCodeNavigationScript(enabled: Boolean, openCodeCallback: String?): String?

    /**
     * Forwards a validated change as JSON. Tool rows identify the part and path; turn summaries
     * identify the user message. Review can also specify a working-tree or branch diff.
     */
    fun buildDiffNavigationScript(enabled: Boolean, openDiffCallback: String? = null): String?
}

/** Optional overrides for frontends where the panel can control the native layout. */
internal interface OpenCodeLayoutScripts {
    fun buildCompactLayoutScript(enabled: Boolean, wireProtocol: OpenCodeWireProtocol): String?

    fun buildHideWebsiteButtonScript(enabled: Boolean): String?

    fun buildPathHoverPreviewScript(
        enabled: Boolean,
        wireProtocol: OpenCodeWireProtocol = OpenCodeWireProtocol.UNKNOWN,
    ): String?

    fun buildProjectSwitchPromptSuppressionScript(enabled: Boolean): String?
}
