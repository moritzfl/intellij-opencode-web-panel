# Validation summary and retest

Updated 2026-12-22.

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

## Not verified or accepted boundaries

- Fresh installed-IDE JCEF coverage and native Project View window focus.
- One uninterrupted Rune 2.6.6 final matrix.
- Strict ownership of arbitrary untagged deferred `window.open`; the independent scripted-open policy applies.
- Natural empty-diff responses; live fallback coverage uses a JVM compatibility proxy.
- Current provider availability and behavior beyond the recorded turn.
- DOM meaning, storage semantics, or synthetic-event acceptance from presence/script-text checks alone.

## Retest rule

After OpenCode or injection/wire changes, run **DOM → wire → feature-specific real-browser** gates. Headful JCEF is opt-in and does not replace `check`. Before release, run `verifyPlugin`; update the table with target, date, result, and retest command, and list only current limitations.
