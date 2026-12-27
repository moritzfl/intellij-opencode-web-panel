package de.moritzf.opencodewebpanel.browser.shared

import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol

/** Page-local behavior. A missing builder result means there is nothing to inject or schedule. */
internal interface OpenCodeFrontend {
    val layout: OpenCodeLayoutScripts?
    val storage: OpenCodeStorageScripts
    val shortcuts: OpenCodeShortcutScripts
    val clipboard: OpenCodeClipboardScripts
    val chunkRecovery: OpenCodeChunkRecovery

    fun buildBootScript(
        serverUrl: String,
        isLinux: Boolean,
        sharedService: Boolean = false,
    ): String? = null

    /** Post-load fallback until the document makes its first Shared Service event request. */
    val resumeSharedEventsScript: String?
        get() = null

    fun buildResponseModelLabelScript(enabled: Boolean): String?

    fun buildFileLinkHandlerScript(
        projectBasePath: String?,
        enabled: Boolean,
        openFileCallback: String? = null,
        version: String? = null,
    ): String?

    fun buildExternalLinkHandlerScript(enabled: Boolean, openExternalCallback: String?): String?

    fun buildCodeNavigationScript(enabled: Boolean, openCodeCallback: String?): String?

    /**
     * The callback receives a `diffTarget` object. Tool rows bind each part to its assistant
     * message. The user message identifies the turn snapshot.
     */
    fun buildDiffNavigationScript(
        enabled: Boolean,
        openDiffCallback: String? = null,
        version: String? = null,
    ): String?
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
