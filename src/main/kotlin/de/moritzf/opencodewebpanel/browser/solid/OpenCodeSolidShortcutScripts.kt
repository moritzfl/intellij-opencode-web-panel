package de.moritzf.opencodewebpanel.browser.solid

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserCommand
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeCommandScope
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeShortcutScripts
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.objectMember
import de.moritzf.opencodewebpanel.server.parseJsonObject
import de.moritzf.opencodewebpanel.server.stringMember
import java.net.URI
import org.intellij.lang.annotations.Language

internal data class OpenCodeResolvedKeybinds(val newLayout: List<String>, val classic: List<String>)

/** Solid uses path routes and the mirrored bare settings.v3 keymap on both layouts. */
internal object OpenCodeSolidShortcutScripts : OpenCodeShortcutScripts {
    override val autoAcceptPreviewMillis = 500
    override val verifyOwnedAutoAcceptSession = false

    override fun isAvailable(
        command: OpenCodeBrowserCommand,
        pageUrl: String,
        settingsBarrier: Boolean,
    ): Boolean {
        if (
            command.scope == OpenCodeCommandScope.PANEL &&
                command != OpenCodeBrowserCommand.TOGGLE_AUTO_ACCEPT
        )
            return true
        val uri = runCatching { URI(pageUrl) }.getOrNull() ?: return false
        val route =
            OpenCodeServerProtocol.navigationRoute(uri, OpenCodeServerProtocol.queryParameters(uri))
                ?: return false
        val path = uri.rawPath.removeSuffix("/")
        if (path.isEmpty() && route.sessionID != null) return false
        return when (command.scope) {
            OpenCodeCommandScope.PANEL -> true
            OpenCodeCommandScope.COMPOSER ->
                path == "/new-session" || route.sessionID != null || path.endsWith("/session")
            OpenCodeCommandScope.SESSION -> route.sessionID != null
            OpenCodeCommandScope.DRAFT -> path == "/new-session"
        }
    }

    fun resolveOpenCodeKeybinds(
        command: OpenCodeBrowserCommand,
        snapshot: String?,
    ): OpenCodeResolvedKeybinds {
        val custom =
            snapshot
                ?.let(::parseJsonObject)
                ?.stringMember("settings.v3")
                ?.let(::parseJsonObject)
                ?.objectMember("keybinds")

        fun resolve(id: String?, default: String): List<String> {
            val keybind = id?.let { custom?.stringMember(it) } ?: default
            return if (keybind.isBlank() || keybind.equals("none", ignoreCase = true)) emptyList()
            else listOf(keybind)
        }

        val current = resolve(command.commandID, command.defaultKeybind)
        val classic =
            when {
                !command.supportsClassic -> emptyList()
                command == OpenCodeBrowserCommand.NEW_SESSION ->
                    resolve("session.new", "mod+shift+s")
                command == OpenCodeBrowserCommand.TOGGLE_HOME -> resolve("sidebar.toggle", "mod+b")
                else -> current
            }
        return OpenCodeResolvedKeybinds(current, classic)
    }

    override fun buildDispatchScript(
        command: OpenCodeBrowserCommand,
        requiredPageUrl: String?,
        snapshot: () -> String?,
    ): String? {
        val keybinds = resolveOpenCodeKeybinds(command, snapshot())
        return buildShortcutDispatchScript(keybinds.newLayout, keybinds.classic, requiredPageUrl)
    }

    fun buildShortcutDispatchScript(
        newLayoutKeybinds: List<String>,
        classicKeybinds: List<String>,
        requiredPageUrl: String? = null,
    ): String? {
        if (newLayoutKeybinds.isEmpty() && classicKeybinds.isEmpty()) return null
        fun configs(chords: List<String>) =
            chords.joinToString(", ", prefix = "[", postfix = "]") { "'${escapeJavaScript(it)}'" }
        val newLayout = configs(newLayoutKeybinds)
        val bindings =
            if (newLayoutKeybinds == classicKeybinds) newLayout
            else
                "document.querySelector('[data-slot=\"titlebar-v2\"]') ? $newLayout : ${configs(classicKeybinds)}"
        val guard =
            requiredPageUrl
                ?.let { "if (location.href !== '${escapeJavaScript(it)}') return;" }
                .orEmpty()
        @Language("JavaScript")
        val script =
            $$"""
            (() => {
              $$guard
              const configs = $${bindings};
              const isMac = /(Mac|iPod|iPhone|iPad)/.test(navigator.platform);
              const namedKeys = {
                comma: ',', plus: '+', space: ' ', escape: 'Escape', esc: 'Escape',
                enter: 'Enter', return: 'Enter', tab: 'Tab', backspace: 'Backspace',
                delete: 'Delete', insert: 'Insert', home: 'Home', end: 'End',
                pageup: 'PageUp', pagedown: 'PageDown', arrowup: 'ArrowUp',
                arrowdown: 'ArrowDown', arrowleft: 'ArrowLeft', arrowright: 'ArrowRight'
              };
              const codeFor = (key) => {
                if (/^[a-z]$/.test(key)) return 'Key' + key.toUpperCase();
                if (/^[0-9]$/.test(key)) return 'Digit' + key;
                if (/^F(?:[1-9]|1[0-9]|2[0-4])$/.test(key)) return key;
                return ({
                  "'": 'Quote', '.': 'Period', ',': 'Comma', ';': 'Semicolon',
                  '/': 'Slash', '\\': 'Backslash', '-': 'Minus', '=': 'Equal',
                  '+': 'NumpadAdd', ' ': 'Space', Escape: 'Escape'
                })[key] || key;
              };
              const parse = (chord) => {
                const binding = { key: '', ctrlKey: false, metaKey: false, altKey: false, shiftKey: false };
                for (const part of chord.trim().toLowerCase().split('+').filter(Boolean)) {
                  if (part === 'mod') {
                    if (isMac) binding.metaKey = true;
                    else binding.ctrlKey = true;
                  } else if (part === 'meta' || part === 'cmd' || part === 'command') {
                    binding.metaKey = true;
                  } else if (part === 'ctrl' || part === 'control') {
                    binding.ctrlKey = true;
                  } else if (part === 'alt' || part === 'option') {
                    binding.altKey = true;
                  } else if (part === 'shift') {
                    binding.shiftKey = true;
                  } else if (!binding.key) {
                    binding.key = namedKeys[part] || (/^f[0-9]+$/.test(part) ? part.toUpperCase() : part);
                  } else {
                    return null;
                  }
                }
                if (!binding.key) return null;
                return { ...binding, code: codeFor(binding.key) };
              };
              const target = document.activeElement instanceof Element ? document.activeElement : document;
              for (const config of configs) {
                for (const chord of config.split(',')) {
                  $$guard
                  const binding = parse(chord);
                  if (!binding) continue;
                  const event = new KeyboardEvent('keydown', {
                    ...binding,
                    bubbles: true,
                    cancelable: true,
                    composed: true
                  });
                  target.dispatchEvent(event);
                  if (event.defaultPrevented) return;
                }
              }
            })();
            """
        return script.trimIndent()
    }
}
