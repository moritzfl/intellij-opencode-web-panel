package de.moritzf.opencodewebpanel.browser.rune

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.browser.shared.OpenCodeStorageScripts
import de.moritzf.opencodewebpanel.server.OpenCodeServerConnection
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.intellij.lang.annotations.Language

/** Rune stores a flat legacy document or a pair of complementary settings documents. */
internal object OpenCodeRuneStorage : OpenCodeStorageScripts() {
    override fun buildProjectSeed(
        connection: OpenCodeServerConnection,
        backendId: String,
        directory: String,
    ): String? {
        if (connection.wireProtocol != OpenCodeWireProtocol.V2_CLI) return null
        return buildPermissionOwnerGuardScript(backendId, directory, connection.browserUrl)
    }

    /** Never seed Solid project markers, project state or tabs on a Rune origin. */
    fun buildPermissionOwnerGuardScript(
        backendId: String?,
        canonicalDirectory: String?,
        serverUrl: String? = null,
    ): String? {
        if (backendId.isNullOrBlank() || canonicalDirectory.isNullOrBlank()) return null
        @Language("JavaScript")
        val script =
            """
            (() => {
              ${originGuard(serverUrl)}
              const directory = '${escapeJavaScript(canonicalDirectory)}';
              $SAME_WORKTREE_JS
              try {
                ${permissionOwner(backendId)}
              } catch (_) {}
            })();
            """
        return script.trimIndent()
    }

    /** Mirrors settings/stored.rs for the fields read by shortcuts, navigation and Auto-Accept. */
    @Language("JavaScript")
    val settingsReader =
        """
        $SETTINGS_READER_JS
        const readRuneSettings = () => {
          const rune = readSettingsJson(runeSettingsKey);
          // A flat pre-split document is complete. A namespaced V3 entry, even malformed,
          // prevents migration of the bare key.
          const beforeSplit = rune && Object.hasOwn(rune, 'showAgentPicker');
          const v3 = beforeSplit ? undefined : readSettingsJson(
            localStorage.getItem(namespacedSettingsKey) === null ? bareSettingsKey : namespacedSettingsKey);
          return {
            keybinds: v3?.keybinds ?? rune?.keybinds,
            timelineDetail: v3?.general?.timelineDetail ?? rune?.timelineDetail,
            newCodeModeTimeline: rune?.newCodeModeTimeline,
            // Missing and malformed settings are distinct: don't flip an existing toggle
            // on a parse failure. The project map is a single shared field, even when empty.
            permissions: rune === null || v3 === null ? null : {
              autoApprove: v3?.permissions?.autoApprove ?? rune?.permissions?.autoApprove,
              autoApproveProjects: v3?.permissions?.autoApproveProjects ?? rune?.permissions?.projects,
            },
          };
        };
        """
            .trimIndent()

    @Language("JavaScript")
    override val permissionReader =
        """
        $settingsReader
        const observes = isSettingsKey;
        const readPermissions = () => readRuneSettings().permissions;
        """
            .trimIndent()

    @Language("JavaScript")
    override val restoreSettings =
        """
        const live = key => localStorage.getItem(key) !== null;
        const hasV3 = live(namespacedSettingsKey) || live(bareSettingsKey);
        const v3Key = typeof snapshot[namespacedSettingsKey] === 'string'
          ? namespacedSettingsKey : bareSettingsKey;
        const saved = snapshot[runeSettingsKey];
        let rune;
        if (typeof saved === 'string') {
          try {
            const value = JSON.parse(saved);
            rune = typeof value === 'string' ? JSON.parse(value) : value;
          } catch (_) {}
        }
        const hasRune = rune && typeof rune === 'object' && !Array.isArray(rune);
        // A pre-split snapshot wins by itself only on an empty profile. Split documents
        // fill missing halves without resurrecting a non-authoritative V3 generation.
        if (hasRune && Object.hasOwn(rune, 'showAgentPicker')) {
          if (!hasV3) restoreMissing(runeSettingsKey);
        } else {
          if (!hasV3 && (hasRune || !live(runeSettingsKey))) restoreMissing(v3Key);
          if (hasRune) restoreMissing(runeSettingsKey);
        }
        """
            .trimIndent()
}
