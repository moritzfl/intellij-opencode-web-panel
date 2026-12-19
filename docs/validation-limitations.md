# Validation scope and remaining limitations

Updated 2026-12-19.

## Proven in this pass

- macOS JCEF source/diff clicks open the intended native editors, including preview-provider reselection and exact before/after documents.
- macOS browser and JVM gates pass for Rune 2.6.1, Solid 2.5.1, and OpenCode 1.19.6.
- A real provider turn succeeded with `opencode/deepseek-v4.1-flash-free#high`, a zero-listed-cost model; no host API credential was used.
- The catalog offered `low`, `high`, and `max`. The persisted answering assistant message contained `providerID: "opencode"`, `id: "deepseek-v4.1-flash-free"`, and `variant: "high"`, with real input/output token usage.
- The production Rune overlay displayed the catalog model name and `High` beside Copy response. The measured model/variant gap was 4px, matching the native visual separation. Wide and narrow screenshots were inspected.
- In the standalone control probe, putting `#high` only in the default config produced a successful turn whose assistant message omitted `variant`; adding an explicit session `model: { providerID, id, variant }` recorded `high`. The live lane therefore sets the session model explicitly.

The live lane is opt-in and uses the production exported snippet:

```sh
OPENCODE_RUNE_LIVE_MODEL='opencode/deepseek-v4.1-flash-free#high' \
  node scripts/check-browser-contract.mjs /path/to/opencode
```

`OPENCODE_RUNE_LIVE_MODEL` is specific to this lane; it does not change the `OPENCODE_NAVIGATION_LIVE_MODEL` opt-in used by the navigation smoke test. Set `OPENCODE_LIVE_EVIDENCE_DIR` to an output directory to preserve the wide and narrow screenshots. When it is unset, the lane captures no image files. Later validation attempts received `provider.free-limit` (HTTP 429); no limit bypass was attempted. The successful turn and label evidence above was captured before that response, so a post-limit live rerun is not claimed.

## Native Windows JCEF — proven on manual CI

Manual main-branch run [50457139275](https://github.com/moritzfl/intellij-opencode-web-panel/actions/runs/50457139275), at commit `415791b`, completed with `conclusion: success` on 2026-12-19. `OpenCodeSolidNavigationLiveTest` and `OpenCodeRuneSettingsLiveTest` each ran one test. The separate per-frontend XML validators required `tests=1`, `skipped=0`, `failures=0`, and `errors=0`; both passed before the run completed. The job log contains zero `FAILED` markers and three `BUILD SUCCESSFUL` lines (Solid, Rune, and cleanup).

`.github/workflows/windows-click.yml` remains **manual-only and main-branch**, with exactly those two click test classes and no scheduled run, browser gate, DOM/wire gate, or full JVM suite. Main-only dispatch lets `setup-gradle` seed and reuse the main cache. The fixtures use Windows `.cmd` launchers with an environment whitelist, isolated credential paths, CRLF batch files, and a UTF-8 code-page prolog. The earlier run `50456383462` failed before test execution because `GITHUB_ENV` does not apply to the current step; commit `415791b` moved the CLI path into the test process environment and is the successful run above.

## Live empty-diff fallback — blocked by current server behavior

CLI 2.0.18, 2.5.1, and 2.6.1 were exercised with an ordinary untracked file. Each returned an added-file patch from `/api/vcs/diff?mode=working`, so the empty-diff workspace-file fallback was not reached. A nested Git repository was also checked, but Rune Review did not expand it to a file row.

Consequently, current evidence for that fallback is limited to its predicate, the shared text-editor helper, and call-site inspection. It is **not** live end-to-end proof. A live fallback scenario requires a compatible server that actually returns an empty diff for the clicked file; no such response was produced by the tested servers. This limitation must not be described as a passing live fallback test.

## Deferred `window.open` ownership — explicit boundary

Link ownership is dispatch-scoped and survives bubble listeners and the default action. Cleanup uses a generation-checked task, not a time-based cooldown or a globally blocked rejected generation.

After cleanup there is no dispatch owner. An untagged deferred callback is therefore indistinguishable from an independent direct `window.open` call and follows the independent scripted-open policy (external HTTP(S) opens go to the IDE). Strict suppression of arbitrary untagged deferred opens is **not implemented or claimed**. Providing it requires explicit async generation context through Rune's scheduling/open-request chain. Global timer/Promise monkeypatching was rejected because it would alter unrelated page behavior and still would not cover every async chain.

## Accepted scope

Sign-off covers the proven macOS and native Windows JCEF click navigation, browser/JVM gates, and the real provider model/variant turn above. A live empty-diff fallback response and suppression of arbitrary untagged deferred opens remain open items rather than claimed successes.
