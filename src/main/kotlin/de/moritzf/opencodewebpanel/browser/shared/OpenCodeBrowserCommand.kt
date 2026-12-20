package de.moritzf.opencodewebpanel.browser.shared

internal enum class OpenCodeCommandScope {
    PANEL,
    COMPOSER,
    SESSION,
    DRAFT,
}

/**
 * IDE action ids, common CLI 2.x bindings and default command scopes. The page adapters own their
 * route exceptions, keymap decoding and any different command names or legacy bindings.
 */
internal enum class OpenCodeBrowserCommand(
    action: String,
    val commandID: String?,
    val defaultKeybind: String,
    val scope: OpenCodeCommandScope = OpenCodeCommandScope.PANEL,
    val supportsClassic: Boolean = false,
) {
    // mod+t can open a side-pane tab. Try the unambiguous tab.new chord first.
    NEW_SESSION("NewSession", "tab.new", "mod+n,mod+t", supportsClassic = true),
    CLOSE_TAB("CloseTab", "tab.close", "mod+w", supportsClassic = true),
    TOGGLE_HOME("ToggleHome", "home.toggle", "mod+b", supportsClassic = true),
    CHOOSE_MODEL("ChooseModel", "model.choose", "mod+'", OpenCodeCommandScope.COMPOSER, true),
    CYCLE_AGENT("CycleAgent", "agent.cycle", "mod+.", OpenCodeCommandScope.COMPOSER, true),
    CYCLE_AGENT_REVERSE(
        "CycleAgentReverse",
        "agent.cycle.reverse",
        "shift+mod+.",
        OpenCodeCommandScope.COMPOSER,
        true,
    ),
    CYCLE_THINKING_EFFORT(
        "CycleThinkingEffort",
        "model.variant.cycle",
        "shift+mod+d",
        OpenCodeCommandScope.COMPOSER,
        true,
    ),
    ATTACH_FILES("AttachFiles", "file.attach", "mod+u", OpenCodeCommandScope.COMPOSER, true),
    CANCEL_OR_STOP("CancelOrStop", null, "escape", supportsClassic = true),
    // The 1.x toggle is answered on the JVM. CLI 2.x always uses the page's native command.
    TOGGLE_AUTO_ACCEPT("ToggleAutoAcceptPermissions", "permissions.autoaccept", "mod+shift+a"),
    TOGGLE_REVIEW_PANEL("ToggleReviewPanel", "review.toggle", "mod+shift+r"),
    JUMP_TO_MESSAGE(
        "JumpToMessage",
        "session.jumpToMessage",
        "mod+alt+g",
        OpenCodeCommandScope.SESSION,
    ),
    SEARCH_SESSIONS("SearchSessions", "sessions.search", "mod+shift+f"),
    OPEN_FILE("OpenFile", "file.open", "mod+p", OpenCodeCommandScope.COMPOSER),
    OPEN_SETTINGS("OpenSettings", "settings.open", "mod+comma"),
    COMMAND_PALETTE("CommandPalette", "command.palette", "mod+k,mod+shift+p"),
    FOCUS_INPUT("FocusInput", "input.focus", "ctrl+l", OpenCodeCommandScope.COMPOSER),
    FIND_IN_SESSION("FindInSession", "session.search", "mod+f", OpenCodeCommandScope.SESSION),
    TOGGLE_SHELL("ToggleShell", "prompt.mode.toggle", "mod+shift+x", OpenCodeCommandScope.COMPOSER),
    CHOOSE_MCP("ChooseMcp", "mcp.toggle", "mod+;", OpenCodeCommandScope.SESSION),
    PREVIOUS_MESSAGE(
        "PreviousMessage",
        "message.previous",
        "mod+alt+[",
        OpenCodeCommandScope.SESSION,
    ),
    NEXT_MESSAGE("NextMessage", "message.next", "mod+alt+]", OpenCodeCommandScope.SESSION),
    PREVIOUS_SESSION("PreviousSession", "session.previous", "alt+arrowup"),
    NEXT_SESSION("NextSession", "session.next", "alt+arrowdown"),
    GO_BACK("GoBack", "common.goBack", "mod+["),
    GO_FORWARD("GoForward", "common.goForward", "mod+]"),
    CLOSE_SESSION("CloseSession", "tab.closeSession", "mod+alt+w", OpenCodeCommandScope.COMPOSER),
    TOGGLE_ARCHIVE("ToggleArchive", "session.archive", "mod+shift+s", OpenCodeCommandScope.SESSION),
    SELECT_PROJECT("SelectProject", "project.select", "mod+shift+o"),
    SELECT_WORKTREE(
        "SelectWorktree",
        "session.location.select",
        "mod+alt+o",
        OpenCodeCommandScope.DRAFT,
    ),
    CYCLE_LOCATION(
        "CycleLocation",
        "session.location.cycle",
        "mod+alt+l",
        OpenCodeCommandScope.DRAFT,
    ),
    CHOOSE_BRANCH("ChooseBranch", "session.branch.choose", "mod+alt+b", OpenCodeCommandScope.DRAFT);

    val intellijActionID = "OpenCodeWebPanel.$action"
}

internal interface OpenCodeShortcutScripts {
    val autoAcceptPreviewMillis: Int
    val verifyOwnedAutoAcceptSession: Boolean

    /** True when keymap changes may still be pending in the running document. */
    fun isSettingsRoute(pageUrl: String?): Boolean = false

    fun isAvailable(
        command: OpenCodeBrowserCommand,
        pageUrl: String,
        settingsBarrier: Boolean,
    ): Boolean

    /** Read the IDE's settings snapshot only for clients that need it. */
    fun buildDispatchScript(
        command: OpenCodeBrowserCommand,
        requiredPageUrl: String? = null,
        snapshot: () -> String? = { null },
    ): String?
}
