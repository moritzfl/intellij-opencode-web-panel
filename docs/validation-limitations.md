# Validation summary and retest

Unreleased changes, tested locally on 2026-12-27/28. macOS targets: IntelliJ IDEA Ultimate 2025.3.5 (253.33514.17), 2026.1.5.3 (261.27258.209), 2026.2.7 (262.13339.17) and 2026.3.2 (263.9005.84).

## Reproduce

- Run `rtk ./gradlew ktfmtFormat` and `rtk ./gradlew check`. Before release, run `rtk ./gradlew verifyPlugin` against the recommended IDEs and check each report for compatibility, deprecated API usage and configuration defects.
- After an OpenCode, injection or protocol change, run `node --test scripts/classify-persist-keys.test.mjs` and `node scripts/check-browser-contract.mjs /path/to/opencode` for each CLI: **DOM → wire → real browser**.
- For a headful test, use an unlocked, idle display and `OPENCODE_JCEF_EXECUTABLE=/path/to/opencode rtk ./gradlew cleanTest test -Pjcef -PlocalIdePath=/path/to/IDE --no-build-cache --tests '*Suite.method'`. Substitute the filters below or use the [compatibility workflow](../.github/workflows/jcef.yml). The tests use isolated projects and a local model fixture.

## Recorded coverage

| Area | Result | Retest |
|---|---|---|
| Context and commands | All four macOS IDEs with 1.18.0, 1.19.6, 2.0.17, 2.5.1 and 2.6.7: unsent drafts, selection, console menu and inline JVM explanations passed on Dedicated Server. All three 2.x versions also passed on Shared Service and ran approved commands on both backends. | `*OpenCodeNavigationDiagnosticsSmokeTest.explains*Session`, `*.addsSelectionAndFileToThe*Draft`, `*.executesApprovedProjectCommandAfterSafetyPreflight` and `*.executesApprovedProjectCommandInSharedServiceSession` |
| Notifications and permissions | The same matrix passed permission review, Auto-Accept, trust changes and completion, failure and cancellation checks. | `*.verifiesPermissionScopeBeforeTogglingAutoAccept` and `*.reportsTurnOutcomesAndOpensThe*` |
| MCP settings | All four IDEs opened MCP Server settings with the server still disabled and retained unsaved edits on return. On 261–263, LLM Subscription Usage 2.0.1 opened its settings and synced existing 1.x JSON and 2.x JSONC URLs. | In a disposable IDE, follow [MCP setup](user-guide.md#intellij-mcp) with and without the companion. Change a port and check the selected URL and unrelated settings. |
| MCP transport | IDE 253 served `/sse`; 261–263 served `/stream`. Initialization, tool listing and restoration of the previous server state passed on each applicable transport. | `*IntellijMcpTransportLiveTest`; select the applicable transport and `restorePreservesEnabledButNotRunning`. |
| Sandbox and launcher | 13 CLI surfaces passed across the minimum and later sbx releases (exact versions in CI run artifacts; current verified pin in `.github/sbx-known-version`); live inventory, ports, policy and diagnostics passed. Launcher smoke: 148 passed. Session storage survived VM replacement on kits 1.18.31 and 2.6.7. | [Sandbox gates](development.md#compatibility-ci); use a disposable workspace for Reset. |
| Browser contract | Nine CLIs passed DOM → wire → real browser: 1.18.0/1.19.6 (19 operations), 2.0.17/2.5.1 (22), 2.6.0/2.6.1/2.6.4/2.6.6/2.6.7 (23, 10 Rune suites each). Includes the offline Shared Service late-listener wake and Solid cold-draft preload controls. Origin-scoped Basic auth leaked nothing to a foreign origin on 1.19.6/2.6.1/2.6.4/2.6.6; only 2.6.1 honored omitted `/api/` credentials. | `node scripts/check-browser-contract.mjs /path/to/opencode` per CLI |
| Unit and verifier | `check`: 1,923 tests, 1 Windows-only skip, 0 failures. `verifyPlugin`: all four IDEs Compatible, 841 classes, zero deprecated-API or configuration-defect entries; 253/261 report 12 experimental `TrustedProjectsListener` usages. ZIP SHA-256 `305dcf0d…52e5223d`. | `rtk ./gradlew ktfmtFormat`, `rtk ./gradlew check`, `rtk ./gradlew verifyPlugin` |
| Linux JCEF (local, network-isolated) | IU-253 classic 1.19.6: 18/18. IU-253 Solid 2.5.1: 22/24 — two injection/draft waits timed out under heavy host swap pressure (macOS Solid passed 24/24 on the same code); no OOM, fatal assertions or post-close browser messages. | Rerun the two methods on an idle host: `recordsOnlyOptedInMissesAndRunsOnePrivateSearchConversation`, `addsSelectionAndFileToTheUnsentDraft` |

## Boundaries

- IDEA 2026.1 and 2026.2 can log `Connection closed` during MCP shutdown when a client subscribes too late for `roots/list`. Verify the tool result with an explicit IDE `projectPath`. [Transport ordering](development.md#intellij-mcp)
- OpenCode runs a command by name. The plugin cannot pin the server revision after its final check. Explanation instructions cannot enforce read-only behavior, and redaction covers only recognized patterns.
- An untagged deferred `window.open` cannot always be attributed to a click. The independent scripted-open policy applies.
- Hosted Linux CI, the [Windows click workflow](../.github/workflows/windows-click.yml) and screen-reader behavior have not been verified for these changes.
