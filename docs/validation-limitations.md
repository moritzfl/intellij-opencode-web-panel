# Validation summary and retest

## Release 2.17.1 · 2027-01-02

- [#26](https://github.com/moritzfl/intellij-opencode-web-panel/issues/26): PyCharm 2026.3.1 backend bridge classes delivered authenticated HTML, JSON and SSE from OpenCode 1.18.0, 2.5.1 and 2.7.0 with absent or stale browser credentials.
- Chromium emulated frontend delivery on 2.7.0 (1, 16 and 1,024 KiB packets). Startup, live rename, Shared Service alias tickets, rejection of writes while stopped and fixed-port credential rotation passed. Full SSH, WebSockets and the reporter's offline Linux ARM64 Docker relay remain unverified.
- Local JCEF on macOS, IDEA 2025.3.5 and 2026.3.2: main-frame history changes, authenticated loading, stalled-stream reconnects, Dedicated and Shared Service drafts and delayed event subscription passed with 2.7.0. Two panels also recovered after service replacement on 2025.3.5.
- OpenCode 2.6.6 and 2.7.0 each passed boot, wire (23 operations, 11 live response roots) and all ten Chromium suites, including Review headers and long inline drafts. Persistence classifiers: 12/12.
- `check`: 1,932 passed, one Windows-only skip. `verifyPlugin`: all four recommended targets (253–263) Compatible, no deprecated API or configuration defects. The existing 12 experimental `TrustedProjectsListener` usages remain on 253 and 261.
- To retest over SSH, open Dedicated Server on a fixed port. Switch chats, add an editor selection, rename the session from another client and check the live update. Stop and start the server, then repeat. On Shared Service, also check Disconnect unloads the page.

## Reproduce

- Run `rtk ./gradlew ktfmtFormat` and `rtk ./gradlew check`. Before release, run `rtk ./gradlew verifyPlugin` against the recommended IDEs and check each report for compatibility, deprecated API usage and configuration defects.
- After an OpenCode, injection or protocol change, run `node --test scripts/classify-persist-keys.test.mjs` and `node scripts/check-browser-contract.mjs /path/to/opencode` for each CLI: **DOM → wire → real browser**.
- For a headful test, use an unlocked, idle display and `OPENCODE_JCEF_EXECUTABLE=/path/to/opencode rtk ./gradlew cleanTest test -Pjcef -PlocalIdePath=/path/to/IDE --no-build-cache --tests '*Suite.method'`. Substitute the filters below or use the [compatibility workflow](../.github/workflows/jcef.yml). The tests use isolated projects and a local model fixture.

## Release 2.17.0 · 2026-12-27/28

Hosted CI passed on `a624bfb0`. macOS targets: IntelliJ IDEA Ultimate 2025.3.5 (253.33514.17), 2026.1.5.3 (261.27258.209), 2026.2.7 (262.13339.17) and 2026.3.2 (263.9005.84).

| Area | Result | Retest |
|---|---|---|
| Context and commands | All four macOS IDEs with 1.18.0, 1.19.6, 2.0.17, 2.5.1 and 2.6.7: unsent drafts, selection, console menu and inline JVM explanations passed on Dedicated Server. All three 2.x versions also passed on Shared Service and ran approved commands on both backends. | `*OpenCodeNavigationDiagnosticsSmokeTest.explains*Session`, `*.addsSelectionAndFileToThe*Draft`, `*.executesApprovedProjectCommandAfterSafetyPreflight` and `*.executesApprovedProjectCommandInSharedServiceSession` |
| Notifications and permissions | The same matrix passed permission review, Auto-Accept, trust changes and completion, failure and cancellation checks. | `*.verifiesPermissionScopeBeforeTogglingAutoAccept` and `*.reportsTurnOutcomesAndOpensThe*` |
| MCP settings | All four IDEs opened MCP Server settings with the server still disabled and retained unsaved edits on return. On 261–263, LLM Subscription Usage 2.0.1 opened its settings and synced existing 1.x JSON and 2.x JSONC URLs. | In a disposable IDE, follow [MCP setup](user-guide.md#intellij-mcp) with and without the companion. Change a port and check the selected URL and unrelated settings. |
| MCP transport | IDE 253 served `/sse`; 261–263 served `/stream`. Initialization, tool listing and restoration of the previous server state passed on each applicable transport. | `*IntellijMcpTransportLiveTest`; select the applicable transport and `restorePreservesEnabledButNotRunning`. |
| Sandbox and launcher | [Docker Sandboxes #73](https://github.com/moritzfl/intellij-opencode-web-panel/actions/runs/52280065892): both sbx versions passed 13 CLI surface checks and 148/148 launcher checks each. See the run artifacts for versions and [the verified pin](../.github/sbx-known-version) for current coverage. Live inventory, ports, policy and diagnostics passed. Session storage survived VM replacement on kits 1.18.31 and 2.6.7. | [Sandbox gates](development.md#compatibility-ci); use a disposable workspace for Reset. |
| Browser contract | Nine CLIs passed DOM → wire → real browser: 1.18.0/1.19.6 (19 operations), 2.0.17/2.5.1 (22), 2.6.0/2.6.1/2.6.4/2.6.6/2.6.7 (23, 10 Rune suites each). Includes the offline Shared Service late-listener wake and Solid cold-draft preload controls. Origin-scoped Basic auth leaked nothing to a foreign origin on 1.19.6/2.6.1/2.6.4/2.6.6; only 2.6.1 honored omitted `/api/` credentials. | `node scripts/check-browser-contract.mjs /path/to/opencode` per CLI |
| Unit and verifier | [Build #224](https://github.com/moritzfl/intellij-opencode-web-panel/actions/runs/52280066020) passed. Local `check`: 1,923 tests, 1 Windows-only skip, 0 failures. `verifyPlugin`: all four IDEs Compatible, 842 classes, zero deprecated-API or configuration-defect entries; 253/261 report 12 experimental `TrustedProjectsListener` usages. Local 2.17.0 ZIP SHA-256: `89600ff0967a77a5d11a9552bc0f414ab52346cbc338b4118f9a41cbcacdb3d5`. | `rtk ./gradlew ktfmtFormat`, `rtk ./gradlew check`, `rtk ./gradlew verifyPlugin` |
| Hosted JCEF | [Linux #20](https://github.com/moritzfl/intellij-opencode-web-panel/actions/runs/52280185506): 67/67 passed (Classic 18, Solid 24, Rune 25). [Windows #4](https://github.com/moritzfl/intellij-opencode-web-panel/actions/runs/52280267073): 4/4 passed (Solid 1, Rune 3) for file, directory and diff clicks and Project View focus. | [OpenCode compatibility](../.github/workflows/jcef.yml) and [Windows click navigation](../.github/workflows/windows-click.yml) |

## Boundaries

- IDEA 2026.1 and 2026.2 can log `Connection closed` during MCP shutdown when a client subscribes too late for `roots/list`. Verify the tool result with an explicit IDE `projectPath`. [Transport ordering](development.md#intellij-mcp)
- OpenCode runs a command by name. The plugin cannot pin the server revision after its final check. Explanation instructions cannot enforce read-only behavior, and redaction covers only recognized patterns.
- An untagged deferred `window.open` cannot always be attributed to a click. The independent scripted-open policy applies.
- Screen-reader behavior remains unverified.
