# OpenCode Web Panel development guide

Contributor reference for architecture, formatting, compatibility gates, CI, and validation. For a short onboarding path, see the [README](../README.md#developer-onboarding).

## Project layout

- Main sources: `src/main/kotlin/de/moritzf/opencodewebpanel`.
- Tests mirror the main packages under `src/test/kotlin`.
- Plugin metadata: `src/main/resources/META-INF/plugin.xml`.
- Icons: `src/main/resources/icons`; README screenshot: `docs/opencode-web-panel.png`.
- Package layers and their allowed dependencies are enforced by `OpenCodeArchitectureTest`; read [AGENTS.md](../AGENTS.md) before changing package structure or lifecycle code.

## Build and test

The project uses JDK 21 and the included Gradle wrapper.

```bash
./gradlew ktfmtFormat
./gradlew check
./gradlew test
./gradlew runIde
./gradlew runIdeForUiTests
```

- `ktfmtFormat` formats Kotlin sources, tests, and root Gradle Kotlin scripts with [ktfmt](https://github.com/Kotlin/ktfmt), using KotlinLang style (four spaces, 100-column width). Run it before committing Kotlin changes. Use `./gradlew ktfmtCheck` for formatting only.
- `check` runs Kotlin formatting checks, JVM and IntelliJ Platform tests, and the other build checks. CI uses the same task and rejects unformatted Kotlin.
- `test` runs JVM and IntelliJ Platform tests.
- `runIde` launches a sandbox IDE with the plugin installed.
- `runIdeForUiTests` launches the sandbox IDE with the JetBrains Robot Server enabled.

For IDE formatting, install the [ktfmt IntelliJ plugin](https://plugins.jetbrains.com/plugin/14912-ktfmt) and select KotlinLang style. The Gradle formatter is authoritative; `.editorconfig` aligns basic editor indentation and line width.

Before a release, run `./gradlew verifyPlugin` against the recommended IDEs. Use an isolated verifier home when needed and rerun verification if files change during the run.

## Frontend compatibility

Solid (through **2.5.1**) and Rune (**2.6+**) are both supported. This is maintainer/validation detail, not required reading for panel users.

- Rune includes query-based navigation, timeline and Review diffs (working tree, branch, and last turn), file/code/external links, paste and file drops, persisted keybind remapping with Rune's chord grammar (IDE-dispatched shortcuts pause after Settings until panel reload), namespaced settings and Auto-Accept, native session-tab previews, promotional-tip suppression, cursor mirroring, and chunk recovery.
- Solid-only stylesheet/DOM safeguards (the compact-layout patch, floating website button, and project-switch toast suppression) are not injected on Rune; its native canvas layout and permission UI stay intact.
- Home-row hover previews are not currently targeted. Review scope tracking follows selections in the current page. Reload restores only the verified session/Location-scoped persisted mode; it never guesses a scope from the active panel or an unverified session.
- Real-browser gates cover both frontends; the headful JCEF integration workflow covers all three classic, Solid and Rune matrix lanes.

## Compatibility CI

The **OpenCode compatibility** GitHub Actions workflow runs every Monday and supports manual runs. It installs the latest stable OpenCode 1.x, Solid 2.5.1, and the latest Rune 2.x release. Each lane runs the applicable browser and wire checks, then tests selection, stack trace, and inline console explanations in JCEF with a local fixture model. Both 2.x lanes also cover Shared Service and approved command execution. Classic and Solid exercise runtime switching. Rune checks settings, click navigation, Project View focus, and delivery when the event stream starts late. The XML validator rejects skipped, missing, or failed tests in each expected suite.

This workflow is manual/scheduled only; push and pull-request builds do not run these live lanes. Ordinary `check` stays headless; run `./gradlew test -Pjcef` locally with a display and OpenCode installed. Use `-PlocalIdePath="/path/to/IntelliJ IDEA"` to test an installed IDE/JCEF version.

The **Docker Sandboxes compatibility** workflow checks sbx 0.51.0 (the minimum, the first release with Docker's v3 OpenCode kits) and the latest stable Docker release on pushes, pull requests, Mondays, and manual runs. It verifies the version gate and 12 consumed CLI command surfaces against the plugin's actual command builders, runs JSON-parser regressions (legacy envelopes and current arrays), and tests the standalone launcher. Release versions and CLI output are retained in the run artifacts.

```bash
./gradlew checkSbxContract                         # commands/flags, no Docker login needed
./gradlew checkSbxContract -PsbxLive=true          # also validate real JSON using production parsers
./gradlew checkSbxContract -PsbxExecutable=/path/to/sbx
bash scripts/check-sbx-launcher.sh
```

The live gate needs an existing Docker sign-in. It reads sandbox inventory, each sandbox's ports, policy, and diagnostics; sbx may start its daemon, but the gate does not create/start/remove VMs or change policy. Reports go to `build/sbx-contract`. Hosted CI checks CLI surface and recorded JSON fixtures, not authenticated runtime behavior. Empty inventories cannot verify populated row fields; repeat the live check with existing sandboxes after sbx updates. Last live JSON validation: **sbx 0.53.0** with Docker's OpenCode kits (1.18.31 and 2.3.0), macOS, 2026-11-13.

## Validation scope

See [Validation summary and retest steps](validation-limitations.md) for the compact tested/retest matrix and current boundaries. Presence checks and unit tests do not prove real DOM behavior; injection and wire-contract changes require the appropriate live gates.

## Implementation contracts

This is the detailed reference linked from `AGENTS.md`. The production builders, parsers, and tests remain authoritative; update this section when their contract changes.

### Shared Service recovery

- One worker verifies the registered loopback service for all attached projects. Only panel open (when enabled) or explicit Start can authorize a cold launch. Health checks, Reconnect and retries are passive. Recheck registration, owner and service policy each time.
- For the same service, `/api/info` timeouts, I/O failures and HTTP 408, 429 or 5xx keep the verified client token, reader, generation and document for about a minute. Retry after 2 seconds, 4 seconds and then every 8 seconds. Two misses show a status strip. A pending page recovery requires a successful probe and a still-current page.
- Expiry unloads the shared client and keeps checking until Disconnect or project disposal. A changed owner, invalid configuration or failed authentication invalidates the old connection immediately. Re-pair an unchanged service only on HTTP 401/403. No retry may restart the service or reload other Locations.

### Custom commands

- `OpenCodeProjectRuntime.commands` reads `/api/command` for the connected 2.x Location and resolves registered names against `/api/config` in reverse source order. The registry supplies names and descriptions, without a revision or path. Read only the selected JSON definition or a bounded Markdown file under a known host root. Unknown higher-priority sources, symlinks, mismatched descriptions and shadowed mounts prevent approval. Only offline settings list local project files.
- The project catalog caches menu metadata, never command text, complete config or credentials. Refresh approved names asynchronously on connection and registry changes, with bounded startup retries. Settings, confirmation and dispatch read live definitions. Bind approvals to the working directory, name, scope, path and definition. Recheck menu placement, approval, project trust and the displayed session before a single non-replayed POST. OpenCode executes by name; the checks cannot pin a server-side revision.

### Sandbox and launcher

- `SbxLaunchSpec` / `SbxCli` and the launcher's `parse_spec` must agree on strict YAML, sandbox names, mounts, environment expansion, kits, and image/version selection. Invalid YAML fails closed as a sandbox error; it never silently falls back to Host CLI. Apply merges into an existing spec so comments, key order, unknown keys, and unchanged values survive when the parse remains equivalent.
- `workingDirectory` selects the guest cwd inside the mounted canonical directory. Backend identity, workspace, kits, and persisted sessions stay keyed to the mount root. Guest paths are used for browser/REST consumers; host paths are used for IDE navigation. Reject escapes and outside symlinks.
- Extra-mount host variables support only a leading `${NAME}` or `${NAME:-fallback}` plus an optional suffix. Expansion is literal and non-recursive; never `eval`. Guest paths and kit references are not host-variable templates. Missing host mount paths are skipped, not recreate reasons.
- Start never recreates a VM. `SbxCli.recreateReasons` and the Apply plan distinguish live port/kit changes from restart/recreate changes. Kit additions use the serial worker and checkpoint each success; adopted VMs are not modified or auto-removed. Reset is the explicit destructive operation.
- Docker OpenCode 1.x and 2.x are separate v3 kits/images. `openCodeVersion` selects the kit; optional 2.x `openCodeImage` pins the base image, not the OpenCode release. The minimum sbx is 0.51.0. Upgrade uses OpenCode's own upgrade command and keeps the VM; Reset drops the in-guest upgrade and re-resolves the kit.
- Share-host-config is a read-only mount with an overlay for loopback MCP URLs. Never symlink over the kit's OpenCode config directory, read host `auth.json`/credential storage, or inject provider/model/transport overrides. Preserve the document's flat legacy versus nested native MCP schema.
- `protectSandboxFiles` and `persistSandboxSessions` are create-time overlays/mounts, not identity fields. Persist uses the plugin-owned host store, never Host CLI `opencode.db`; never recursively delete guest data unless the persist host path is already a workspace. Local-kit consent hashes the complete bounded tree and fails closed on unreadable/cyclic/oversized input.
- The launcher reserves stdout for OpenCode, saves piped stdin before setup, restores streams only for final exec, and never allocates a TTY for ACP. Provisioning uses `/dev/null` for pipes. `bash scripts/check-sbx-launcher.sh` covers argv, pipes, stdout, and POSIX PTYs with a fake sbx; failed inventory never triggers creation.

### Solid navigation and injection

- `OpenCodeNavigationScripts` contains the Solid file/diff/code/external handlers; `OpenCodeBrowserSnippets` is their facade. Diff delivery resolves structural targets on window-capture `click`. Physical clicks require matching live pointer, route, node, and resolved-destination evidence; canceled pointers reject physical clicks but not fresh keyboard activation. Modifier intent is latched across the gesture, and only actual window blur cancels it—element focus changes do not. File-tree rows are isolated separately and delivered on `click`; other controls keep native pointer behavior.
- Diff targets use the nearest user `[data-message-id]`, structural tool part IDs (`data-timeline-part-id` or ordered `data-timeline-part-ids`), `[data-file]`, turn-diff slots, edit/write/apply-patch rows, Review rows, and `[data-component="diff-changes"]`. Grouped IDs retain order. TurnDiff containers force an empty part ID so they use the turn snapshot rather than a tool lookup. Anchors, code, generic prose, and file-tree rows are excluded.
- Solid Review has classic/compact and v2 layouts. The v2 preview header (`session-review-v2-file-title` / `session-review-v2-file-name`) is the open-in-IDE surface; do not hijack sidebar preview rows. Changes mode comes from the structural `select-v2` key: `git` = working tree, `branch` = branch, `turn` = last-turn snapshot. An empty working-tree patch may fall back to opening the workspace file. Virtualized rows without addressable paths stay native.
- Files-tab rows use `file-tree-v2-row` without the Changes select. Plain file clicks open the IDE; plain directory clicks reveal Project View with an explicit trailing `/`; modified clicks retain native preview/expansion. Compact Changes requires matching accordion `data-file` and trigger `data-key`: only triggers open diffs, source buttons open editors, and expanded content stays native. Generic compact rows are not navigation targets.
- Markdown/local links and code references have their own handlers. Preserve `data-local-link` provenance, keyboard Enter activation, adjacent locators, raw and decoded path spellings, opaque `file:` URIs, Windows environment expansion before percent-decoding, and guarded `Path.of` calls. SPA routes are not files; keep JS and JVM route exclusions in sync. Incomplete-reference fallback is bounded, pooled, distinct-match-only, and invalidated by newer clicks.
- Conversation diffs reconstruct both sides with `OpenCodeUnifiedDiff`; `OpenCodeDiffContent` uses `OpenFileDescriptor.navigateInEditor` and selects the text editor for F4/Jump to Source. Translate preview carets with `Diff.translateLine`, use `guessIncomplete = false`, and route sandbox paths through `OpenCodeHostPaths`. If loading or rendering fails, fall back only to the independently resolved clicked file, at the matching patch's first changed line when available and the file start otherwise. Ambiguous aliases and stale requests never use this fallback.
- Early injection order is centralized in `EarlyInjectedFeature`; post-load work uses `InjectedFeature`/`scheduleFeatureScript`. Theme sync uses Chromium `Emulation.setEmulatedMedia`. The 1.x event-stream watchdog wraps fetch and aborts a byte-idle stream so OpenCode's own reconnect runs; CLI 2.x uses its native watchdog. Chunk recovery signals the JVM once and never reloads from page JS itself.

### Rune navigation and settings

- Rune is selected by `OpenCodeServerProtocol.isRuneWebUi` at 2.6.0+, not by `V2_CLI` alone. It uses `canvas[data-rune-canvas]`, the click-through `[data-rune-a11y]` mirror, and query routes. Hit-test visible mirror geometry on window-capture `pointerdown`, hold the claimed gesture through `click`, then recheck route, node, geometry, modifier intent, and destination before asynchronous delivery. Keyboard Enter resolves canonical `aria-activedescendant` proxies through a shared focus cache to one real structural row. Plain Enter is held until an unmodified `keyup`; modified repeats, modified clicks, and physical-click transitions cancel IDE delivery and remain native. Only the resulting duplicate click is suppressed, with retained click state expiring after the gesture.
- File rows come from `#files-tree-rows button[role="treeitem"]` and structural `_a11yPath` `ft:` markers. Require a unique visible geometry match for canvas targets. Plain files open IDE editors; plain directories reveal Project View; modified clicks stay native. Directory Enter uses the same Project View callback as plain click and settles on plain keyup. File-browser gestures latch modifier intent through early release; ordinary external links retain click-time ownership. Unknown, ambiguous, stale, and virtualized rows fail closed. Literal payloads retain their exact spelling and explicit directory intent.
- Rune diff/Review resolution uses structural ownership and bounded REST reads. Resolve the latest matching tool part within the clicked user turn; canonical aliases of one file may preserve the newest equivalent call, but distinct equal-best files, ambiguous counted groups, incomplete virtualized ancestors, and unknown ownership fail closed or use the owned turn snapshot as specified by the adapter. Review header paths come from the selected structural tree row.
- Rune transcript ownership uses the exact `scroll-<session>` ID, independent of the element tag. Rune 2.6.6 changed that owner from `section` to `div`; adapters and browser contracts must not reintroduce tag-specific scroll selectors. The canonical `_a11yPath` and active route still have to agree.
- Rune has dedicated adapters for diff/Review, file/external/code links, paste/drop, shortcuts, namespaced settings/Auto-Accept, promotional queue/provider-state suppression (including boot-time `key()`/`length` enumeration), cursor mirroring, and chunk recovery. Rune gets no response-model label: it omits the model below 768 px and its web build loads only built-in plugins, so there is no native footer entry point. Solid-only seed/compact/website/toast injections stay off. Do not enable automation mode or treat the accessibility mirror as Solid DOM. Promotion regressions use `OPENCODE_RUNE_PROMO_CONTRACT=1` with `OPENCODE_PROMO_TIP=browse` or `hex`.
- Rune shortcuts use the 2.x binding list and namespaced-first settings (`opencode.global.dat:settings.v3`, then legacy `settings.v3` only when absent), including Rune's chord grammar and deferred writes. Synthetic dispatch pauses while Settings is open and after SPA close until a full load. `TOGGLE_HOME` is disabled because Rune's command has different semantics.
- For chords that could type a character, Rune can match the physical code with `U+0080` as the key. Its editor ignores that control character. Skip unsafe paste and unmappable printable bindings. When the editor would consume the command or change the selection, transfer focus from a verified composer to the canvas. Restore focus through the original prompt mirror only while the same route, form and canvas remain active, without intervening input. Keep Review's native focus. Narrow Review switches between the native Session and Changes tabs when both are available.

### Wire and REST reference

- Consume events JVM-side through `OpenCodeGlobalEventStream` (one reader per physical server), with Shared Service routing through `OpenCodeServiceEventRouter`. Every reconnect publishes `connected(backendId)`; reduced-state consumers key state by `backendId`. Parsers and contract tests live beside `OpenCodeServerProtocol` / `OpenCodeSessionApi`.
- OpenAPI is `/doc` on 1.18 and `/openapi.json` on CLI 2.x. CLI 2.x events are `{id, created?, type, location?: {directory}, data}`; 1.18 SSE wraps `{directory, payload:{id,type,properties}}`. Do not drop CLI 2.x `server.connected` merely because `data` is empty. Execution events map to busy/idle status; permission and form event names/bodies follow `OpenCodeApiContract`.
- Permission v1 and v2 are disjoint stores. The embedded 1.18 panel uses v1 `/permission/{requestID}/reply` with `{reply}`; CLI 2.x uses the contract's `{decision}` form. Do not substitute stale legacy SDK shapes. Session diffs are keyed by the turn's **user** message ID. CLI 2.x `FileDiff.Info` requires `file`, `patch`, `additions`, `deletions`, and `status`; classic 1.x requires file/counts but can omit patch/status. Preserve those distinctions and never turn a malformed response into an empty-diff fallback.
- Session/message list endpoints may be bare arrays or `{data, cursor}` envelopes depending on stack. Preserve cursor pagination, creation-versus-updated ordering, `location.directory` before legacy `directory`, and the distinction between failed/malformed message reads and successful empty history. Tool parts live on assistant messages; there is no GET-by-part route.
- Basic auth covers static assets and API routes. Browser gates must send `Authorization` on every request before the first navigation; do not use the `?auth_token=` query parameter. Use structural/locale-independent assertions because the served UI is localized.

Repository: https://github.com/moritzfl/intellij-opencode-web-panel
