# Validation summary and retest

Updated 2026-12-23.

> Keep this page compact: one row per area with target, recorded result, and retest steps. No run narratives, stopped attempts, superseded failures, log timelines, or internal diagnostics. Detailed logs belong in CI or temporary artifacts. Evidence is point-in-time; rerun before claiming current coverage.

## Tested

| Area | Recorded coverage | Retest |
|---|---|---|
| Release `2.16.3` | `check` and `verifyPlugin` passed on IU-253.33813.136, 261.27258.209, 262.13339.17, and 263.9005.84; all Compatible, with no deprecated-API entries. | `rtk ./gradlew check` and `rtk ./gradlew verifyPlugin` |
| Browser/JVM | Recorded gates passed for Solid 2.5.1, OpenCode 1.19.6, and Rune 2.6.0, 2.6.4, and 2.6.6. | `node scripts/check-browser-contract.mjs /path/to/opencode` |
| Rune promotions | Browse and Hex native/suppressed visibility, absent-key enumeration, reset, and toggle-off passed on OpenCode 2.6.4 (2026-12-22). | `OPENCODE_RUNE_PROMO_CONTRACT=1 OPENCODE_PROMO_TIP=browse node scripts/check-browser-contract.mjs /path/to/opencode`; repeat with `OPENCODE_PROMO_TIP=hex` |
| JCEF navigation | Recorded macOS source/diff clicks and manual Windows Solid/Rune tests passed. | `rtk ./gradlew test -Pjcef`; manual [Windows workflow](https://github.com/moritzfl/intellij-opencode-web-panel/blob/main/.github/workflows/windows-click.yml) |
| Diff fallback | 19 focused tests and a CLI 2.5.1/IU-2025.3.5 compatibility-proxy scenario passed. | `rtk ./gradlew test --tests 'de.moritzf.opencodewebpanel.features.OpenCodeDiffNavigationFallbackTest'`; opt-in `OpenCodeSolidNavigationLiveTest` |
| Provider metadata | Recorded live turn captured model variant and token usage; the production overlay displayed the variant. | `OPENCODE_RUNE_LIVE_MODEL='opencode/deepseek-v4.1-flash-free#high' node scripts/check-browser-contract.mjs /path/to/opencode` |
| Explain workflows | Headful selection and registered-`ConsoleView.PopupMenu` stack workflows passed on IU-253.33514.17 with OpenCode 1.18.0, 1.19.6/Solid, 2.0.17, and 2.6.7/Rune, and on IU-261.27258.209 with 2.6.7. Each sent one prompt to the original session and rendered the fixture response; stack prompts passed path/credential leak checks (2026-12-23). | `OPENCODE_JCEF_EXECUTABLE=/path/to/opencode rtk ./gradlew cleanTest test -Pjcef -PlocalIdePath=/path/to/IDE --no-build-cache --tests 'de.moritzf.opencodewebpanel.jcef.OpenCodeNavigationDiagnosticsSmokeTest.explainsSelectionInVerifiedPanelSession' --tests 'de.moritzf.opencodewebpanel.jcef.OpenCodeNavigationDiagnosticsSmokeTest.explainsStackTraceInVerifiedPanelSession'` |
| Shared Service Explain | Isolated paired-service selection and registered-`ConsoleView.PopupMenu` stack workflows passed on IU-253.33514.17 with OpenCode 2.0.17 and IU-261.27258.209 with 2.6.7/Rune; each sent one prompt to the original session and rendered the fixture response, with zero skips. Stack prompts passed path/credential leak checks (2026-12-23). | `OPENCODE_JCEF_EXECUTABLE=/path/to/opencode rtk ./gradlew cleanTest test -Pjcef -PlocalIdePath=/path/to/IDE --no-build-cache --tests 'de.moritzf.opencodewebpanel.jcef.OpenCodeNavigationDiagnosticsSmokeTest.explainsSelectionInSharedServiceSession' --tests 'de.moritzf.opencodewebpanel.jcef.OpenCodeNavigationDiagnosticsSmokeTest.explainsStackTraceInSharedServiceSession'` |
| Sandbox MCP + Explain | Disposable-VM workflow passed on IU-261.27258.209 with OpenCode 2.6.7: `/stream` MCP reached `idea=connected` for the exact guest Location, and selection plus registered-`ConsoleView.PopupMenu` stack actions each sent one prompt to the original session and rendered the fixture response. Fixture VM and scoped network rule were removed; sbx inventory/policy returned to baseline (2026-12-23). | `rtk ./gradlew cleanTest test -Pjcef -PsbxJcef -PlocalIdePath=/path/to/IDE --no-build-cache --tests 'de.moritzf.opencodewebpanel.jcef.OpenCodeNavigationDiagnosticsSmokeTest.explainsSelectionAndStackTraceWithStreamableMcpInDisposableDockerSandbox'` |
| IntelliJ MCP transport | Real `initialize` → `notifications/initialized` → `tools/list` handshakes passed on IU-261.27258.209 with `/stream` and IU-253.33514.17 with `/sse`; each applicable test ran once with zero skips; all four enabled/running restore states passed headlessly, and enabled-but-stopped restoration passed live on both IDEs (2026-12-23). | `rtk ./gradlew cleanTest test -Pjcef -PlocalIdePath=/path/to/IDE --no-build-cache --tests 'de.moritzf.opencodewebpanel.jcef.IntellijMcpTransportLiveTest'`; run on each IDE and require the applicable transport test to have zero skips; `rtk ./gradlew test --tests 'de.moritzf.opencodewebpanel.server.IntellijMcpRuntimeRestoreTest'` |

## Not verified or accepted boundaries

- Fresh installed-IDE JCEF coverage and native Project View window focus.
- One uninterrupted Rune 2.6.6 final matrix.
- Strict ownership of arbitrary untagged deferred `window.open`; the independent scripted-open policy applies.
- Natural empty-diff responses; live fallback coverage uses a JVM compatibility proxy.
- Current provider availability and behavior beyond the recorded turn.
- DOM meaning, storage semantics, or synthetic-event acceptance from presence/script-text checks alone.
- Live Explain workflows on IU 262/263 (Java 25 unavailable) and CLI 2.x versions other than 2.0.17 and 2.6.7. Sandbox MCP + Explain coverage is recorded on one OpenCode 2.6.7 kit; it does not cover other kit/image versions. Read-only wording is not a permission sandbox; credential redaction covers common patterns, not every secret format.

## Retest rule

After OpenCode or injection/wire changes, run **DOM → wire → feature-specific real-browser** gates. Headful JCEF is opt-in and does not replace `check`. Before release, run `verifyPlugin`; update the table with target, date, result, and retest command, and list only current limitations.
