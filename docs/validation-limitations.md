# Validation scope and remaining limitations

Updated 2026-12-20.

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

## Live empty-diff fallback — proven with a compatibility proxy

CLI 2.0.18, 2.5.1, and 2.6.1 synthesize added-file patches for ordinary untracked files, so an unmodified server did not naturally exercise the empty-diff branch. `OpenCodeSolidNavigationLiveTest.untrackedReviewAndEmptyFallbackOpenNativeEditorsEndToEnd` uses a real CLI 2.5.1 server and one full JCEF panel on that server's unchanged origin. After proving the real added-file diff, a test-only forward proxy is installed through a target-scoped Java `ProxySelector`: Chromium continues directly against the real origin, while the plugin's JVM `HttpURLConnection` receives `{"data":[]}` for the working diff. No backend endpoint reflection or second page navigation is involved.

After a plain click selects the already rendered `ZEmpty.kt` Review row, a real plain click on its preview header opens the correct workspace file as the selected native `TextEditor`, replacing the deliberately selected preview provider, with exact document text `fallback\n`. The test asserts that the browser URL is unchanged and counts only successfully written JVM empty responses. The updated plain-click scenario passed on the IU-2025.3.5 baseline with CLI 2.5.1 on 2026-12-19; its XML record is one test, zero skipped, zero failures/errors. Earlier Alt-click executions are superseded and are not claimed as evidence for the current gesture model. This is live JVM-compatibility-proxy evidence, not a claim that the tested unmodified servers naturally return an empty diff.

## Deferred `window.open` ownership — accepted boundary

Link ownership is dispatch-scoped and survives bubble listeners and the default action. Cleanup uses a generation-checked task, not a time-based cooldown or a globally blocked rejected generation.

The focused real-page suite `scripts/rune-open-contract.js` passes against CLI 2.6.1. Its pointerup-after-cleanup scenario produced one owned external call and one explicitly independent call, with no native duplicate. Its microtask scenario attempted `https://example.com/microtask` but blocked that open while delivering the owned link once, again with no native duplicate. Run only these new scenarios with:

```sh
OPENCODE_RUNE_OPEN_CONTRACT=1 node scripts/check-browser-contract.mjs /path/to/opencode
```

The normal Rune browser gate also runs this suite. After cleanup there is no dispatch owner. An arbitrary untagged deferred callback is therefore indistinguishable from an independent direct `window.open` call and follows the independent scripted-open policy (external HTTP(S) opens go to the IDE). Strict suppression of arbitrary untagged deferred opens is **not implemented or claimed**. Rune 2.6.1 source inspection shows that its action/open-request queue carries no plugin generation and its web `window.open` sink is synchronous within DOM/immediate-frame delivery. Explicit ownership for a genuinely later untagged callback requires a coordinated Rune change through its action queue, `open_url`, and web bridge. Global timer/Promise monkeypatching was rejected because it would alter unrelated page behavior and still would not cover every async chain.

## Accepted scope

Sign-off covers the proven macOS and native Windows JCEF click navigation, browser/JVM gates, the real provider model/variant turn, and the live compatibility-proxy empty-diff fallback above. On 2026-12-19 the user explicitly accepted the remaining arbitrary-untagged-deferred-open boundary: such opens follow the independent scripted-open policy, and no strict generation suppression or upstream Rune change is claimed.

## Condensed compatibility history

The former root-agent diary is retained here only as release-relevant evidence, not as a list of current requirements. The gate scripts, CI workflows, and production parsers are authoritative for current marker/operation inventories.

| Date | Recorded evidence |
|---|---|
| 2026-12-19 | Full JVM `check`; Rune 2.6.4 and 2.6.1 wire plus real-canvas gates; Solid 2.5.1 compatibility fixes and loaded-renderer waits. |
| 2026-12-18 | Full JVM `check --no-build-cache`; Rune 2.6.1, Solid 2.5.1, and OpenCode 1.19.6 DOM/wire/browser gates, including grouped navigation, settings, clipboard, locale, and response-label coverage. |
| 2026-12-17 | Solid 2.5.1 grouped edit/write/patch and TurnDiff gate; Rune 2.6.1 query, Review, link, shortcut, settings, clipboard, recovery, and response-overlay gate. |
| 2026-11-17 | OpenCode 1.19.6 DOM/wire/browser gate; Desktop 2.3.0 detector and promotional-tip validation. |
| 2026-11-13 | CLI 2.3.0 DOM/wire/browser gate and Docker kit baseline. |
| 2026-10-31 | CLI 2.2.5 DOM/wire/browser gate, response-model metadata spans, side-pane Review, and virtualized Files-tree limitations. |
| 2026-10-19 | OpenCode 1.19.3 and CLI 2.0.32 DOM/wire/browser gates plus six installed-IDEA JCEF tests. |

Older marker counts, repeated compatibility runs, and intermediate development states were intentionally omitted from the root guide. They do not establish current behavior; rerun the appropriate gate after relevant changes.

## Incremental navigation evidence — not release sign-off

- The cited Solid 2.5.1 and OpenCode 1.19.6 DOM, wire, and real-page navigation gates passed with plain-IDE/modified-native clicks, modifier transitions, canceled pointers, changed targets, non-primary buttons, and keyboard activation. The cited full Gradle `check` passed; all 11 Persist-classifier tests also pass in the current tree. Full `check` subsequently passed at `ac5a26d` and again for the `2.16.2` release candidate.
- The cited `OpenCodeSolidNavigationLiveTest` run passed on the IU-2025.3.5 baseline with CLI 2.5.1, including the plain-click Review and empty-diff fallback paths. Commits `7ae20a1` and `2f82252` contain the validated Solid production and JCEF-test changes.
- Existing installed-IDE 2026.3.1 paired Rune JCEF and dedicated Rune rerun logs (`ocwp-jcef-1797776746304.log` and `ocwp-jcef-1797776298475.log`) end in `BUILD SUCCESSFUL`; the older compilation-failure note was superseded. Those runs predate the latest parser and Rune selector edits, so fresh installed-IDE verification is still required rather than claimed here.
- The cited Rune 2.6.4 clean real-page gate passed, including keyup-settled canonical canvas-proxy Enter for Review, files, directories, and external links; modifier/repeat transitions; pending-click expiry; [REDACTED:known:c50f418d5b3c]/detail-zero ownership; native external `window.open`; pointer cancellation; non-primary buttons; and hidden or overlapping controls. This was a point-in-time result, not coverage of later Rune releases.
- The cited `OpenCodeRuneSettingsLiveTest` unattended run passed on IU-2025.3.5 with CLI 2.6.4, covering exact file editors, plain directory non-expansion versus modified native expansion, pointer motion, Markdown links, and the native diff editor. One earlier run hit a 60-second console-eval timeout during same-URL frame replacement; the identical revision passed on rerun. Direct session loads now await the normalized main-frame route before evaluation or clicking. Two final executed barrier runs pass (cached Gradle results excluded); the cited XML records one selected test with zero skipped, failures, or errors. No manual window input was used. The cited run's full Gradle `check` passed; the `2.16.2` release-candidate check also passed.
- The supplemental fast real-browser harness (not the full production gate) passed all eight suites (`rune`, modifiers, keyboard, navigation, references, rows, timeline and open) on Rune 2.6.0, 2.6.4 and 2.6.6, including Auto-Accept and the non-`section` scroll-owner regression. Logs: `rune-fixed-260-all.log`, `rune-fixed-264-all.log` and `rune-fixed-266-all.log`. The parser commit `ae5f439` also passes its five focused JVM classes: 259 tests, one skipped, zero failures. Full Gradle `check` passes.
- The production runner passed the full gates on 2.6.0 and 2.6.4. On 2.6.6, wire passed in both production runs and all eight suites passed across two runs: `rune`, modifiers, keyboard, navigation and references completed before the first run was intentionally stopped for memory/EDT pressure; `rune-rows`, `rune-timeline` and `rune-open` then passed in the follow-up production run. Logs: `rune-production-matrix.log` and `rune-production-missing.log`. This is two-run evidence, not one uninterrupted final matrix: the first five suites predate `ac5a26d` and the `2.16.2` release, while the follow-up ran against the `2.16.2` release tree. Live JCEF coverage remains limited as described below.
- The earlier broad navigation failure was reproduced with a stale installed `2.16.2` JAR while the source version was `2.16.1`. Installing `2.16.1` restored most navigation; stale-artifact results are not evidence against the current source. The remaining diff failure is covered by the fallback below.
- Diff-failure fallback (`ac5a26d`) has 19 passing focused tests, including `OpenCodeDiffNavigationFallbackTest`: a real IDE project and local HTTP fixture prove that an unrenderable header-only patch opens `docs/validation-limitations.md` at line 10. Separate regressions cover approximate-line planning, snapshot failure versus ambiguous aliases, and rejection of ambiguous fallback targets. Full Gradle `check` passes. Installation was left unchanged as requested.
- `verifyPlugin` completed successfully for `2.16.2`: IU-263.9005.84, IU-262.13339.17, IU-261.27258.209 and IU-253.33813.136 all report Compatible, with no deprecated-API entries in their reports. This is verifier evidence, not a claim of fresh interactive JCEF coverage. Installation remains unchanged.
- Native Project View window focus remains unproven: headless tests cover initialization and selection, while the standalone JCEF project has no Project View tool window. The `2.16.2` release leaves the installation unchanged; platform and live-coverage limitations remain explicit above.
