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

The [OpenCode compatibility workflow](../.github/workflows/jcef.yml) runs every Monday and on manual dispatch. After browser and wire checks, each lane exercises selection and console explanations, unsent drafts, navigation diagnostics, turn notifications, permission review, Auto-Accept and recovery of a crashed turn in JCEF with a local fixture model.

| OpenCode | IntelliJ IDEA | Additional coverage |
|---|---|---|
| Latest 1.x | 2025.3.5 | Runtime switching, IntelliJ MCP over SSE with Dedicated Server |
| Solid 2.5.1 | 2025.3.5 | Runtime switching, Shared Service, approved commands, file and diff navigation |
| Latest 2.x (Rune) | 2026.1.5.3 | Shared Service, approved commands, settings, click navigation, late event subscription, IntelliJ MCP over Streamable HTTP with Dedicated Server and Shared Service |

Both 2.x lanes verify that the first directory click selects the directory and moves keyboard focus from the panel to Project View. Establish foreground focus before the click and let the IDE handle the transfer. The MCP lanes check the IDE handshake and runtime restoration. An isolated OpenCode client must also call `list_directory_tree` once with an explicit IDE `projectPath`, report a random filename that exists only in that project, and render an explanation. Early 2.x can report a connection before Code Mode lists the tools. Only catalog discovery may retry. The XML validator rejects skipped, missing or failed tests in each expected suite.

This workflow is manual/scheduled only; push and pull-request builds do not run these live lanes. Ordinary `check` stays headless; run `./gradlew test -Pjcef` locally with a display, Node.js and OpenCode installed. Put `rg` (ripgrep) on `PATH` for offline 1.x navigation diagnostics. Use `-PlocalIdePath="/path/to/IntelliJ IDEA"` to test an installed IDE/JCEF version.

On Linux, run `unshare --user --map-root-user echo` as the IDE user in the test environment. If it fails, [JCEF can show a warning panel](https://youtrack.jetbrains.com/articles/JBR-A-11) even while page requests succeed. Check the container policy or AppArmor profile and keep Chromium sandboxing enabled. For Xvfb tests, verify that the browser component is showing and has a nonzero viewport.

The **Docker Sandboxes compatibility** workflow checks the minimum supported sbx (`SbxCli.MINIMUM_SBX_VERSION`, mirrored in the workflow matrix) and the latest stable Docker release on pushes, pull requests, Mondays, and manual runs. It verifies the version gate and 13 CLI command surfaces against the plugin's command builders, runs JSON-parser regressions (legacy envelopes and current arrays), and tests the standalone launcher. Release versions and CLI output are retained in the run artifacts. `.github/sbx-known-version` records the newest upstream release verified against this gate; the scheduled tracker job opens an issue when Docker publishes a newer sbx — bump the pin (and close the issue) only after that version passes here.

```bash
./gradlew checkSbxContract                         # commands/flags, no Docker login needed
./gradlew checkSbxContract -PsbxLive=true          # also validate real JSON using production parsers
./gradlew checkSbxContract -PsbxExecutable=/path/to/sbx
bash scripts/check-sbx-launcher.sh
```

The live gate needs an existing Docker sign-in. It reads sandbox inventory, each sandbox's ports, policy and diagnostics. `sbx` may start its daemon. The gate leaves VMs and policy unchanged. Reports go to `build/sbx-contract`. Hosted CI checks the CLI and recorded JSON fixtures. Repeat the live check with a populated inventory after sbx updates.

## Validation scope

See [Validation summary and retest steps](validation-limitations.md) for the compact tested/retest matrix and current boundaries. Presence checks and unit tests do not prove real DOM behavior; injection and wire-contract changes require the appropriate live gates.

## Implementation contracts

This is the detailed reference linked from `AGENTS.md`. The production builders, parsers, and tests remain authoritative; update this section when their contract changes.

### JetBrains Remote Development

- The split JCEF backend (253–263) calls `getResourceHandler` with a read-only request and skips header injection, auth challenges and response callbacks. Keep the workaround scoped to `BackendCefBrowser`. Match the browser origin, then send through the current physical loopback connection with backend-only credentials, no proxy and no redirect following.
- The bridge waits for a full packet and interprets a short packet as EOF. For uncompressed event streams, flush complete events with SSE comments and retain partial frames. Keep idle reads cancellable and report the main document's Rune subscription through the same page lifecycle as local JCEF.
- Split JCEF omits `onAddressChange` and remembers only the last backend navigation. For session actions, take the current main-frame URL from the JCEF query callback. The page reports only a document revision and sequence. Reject stale reports and wait for a fresh address after each load.

### Shared Service recovery

- One worker verifies the registered loopback service for all attached projects. Only panel open (when enabled) or explicit Start can authorize a cold launch. Health checks, Reconnect and retries are passive. Recheck registration, owner and service policy each time.
- Pin each IDE project's selected directory separately, even for one shared Location. Revalidate it off the EDT before reusing a connection, resolving a Location or delivering a launch callback. A sibling's Start or healthy binding cannot authorize this project.
- For the same service, `/api/info` timeouts, I/O failures and HTTP 408, 429 or 5xx keep the verified client token, reader, generation and document for about a minute. Retry after 2 seconds, 4 seconds and then every 8 seconds. Two misses show a status strip. A pending page recovery requires a successful probe and a still-current page.
- Expiry unloads the shared client and keeps checking until Disconnect or project disposal. A changed owner, invalid configuration or failed authentication invalidates the old connection immediately. Re-pair an unchanged service only on HTTP 401/403. No retry may restart the service or reload other Locations.
- Each project uses its own `ocwp-*.localhost` browser origin. Rune treats these subdomains as remote and pauses events when Chromium reports offline. After first paint or an offline lifecycle transition, defer one `online` event to the top-level document. Recheck the exact origin, root path, absence of a `server` override and native offline status. Leave `navigator.onLine` and `fetch` unchanged.
- Rune can attach its listeners after first paint. Retry the wake on the bounded post-load schedule until this document starts its first `/api/event` request. Further wakes can interrupt a healthy stream. Rune owns the handshake and reconnects. Direct prompts and commands require a current HTTP 200 `text/event-stream` response for this document and server generation.

### IntelliJ MCP

- Check the MCP Server plugin and its enabled state before looking up its service. New setups prefer the advertised loopback `/stream` endpoint. Only a supported 1.x executable may use an advertised `/sse` endpoint. For existing host entries, prefer enabled matches, then `/stream`. Never derive an SSE URL from the stream port or grant sandbox access from a host match. Opening MCP Server settings leaves the server disabled until the user applies a change.
- Host inspection compares literal URLs in global configuration. It never writes files or connects a client. Re-evaluate the result when the executable probe finishes, and refresh it when the Settings page becomes visible again without resetting edits. Project configuration can override the global entry.
- Test tool delivery separately from root discovery. On IDEA 2026.1 and 2026.2 a client that opens the HTTP GET stream after `notifications/initialized` can miss the IDE's immediate `roots/list` request. Closing that session can log `Connection closed` even after a successful tool call. Use an explicit IDE `projectPath` and check the returned file. To isolate ordering, compare clients that subscribe before and after the notification.
- IDEA 2026.1 [builds unescaped file URIs](https://github.com/JetBrains/intellij-community/blob/idea/261.27258.209/plugins/mcp-server/src/com/intellij/mcpserver/util/fs.util.kt#L60-L85) from `projectPath` and every open project’s base path. Use a temporary IDE project path without spaces on 261. Keep the OpenCode workspace separate and exercise spaces in both paths on the other builds.

### Conversation ownership and recovery

- Keep the ten-second browser recovery limit on the project controller across browser replacements. A second renderer exit within that window offers **Retry**. Invalidate the document and prompt revisions on termination; ignore late load completions even for the same URL. Keep a working browser until Chromium acknowledges its successor. The renderer watchdog also limits recreations across projects.
- Create callback channels through `OpenCodeJsQuery` before native browser creation. Register each query with the browser so its message router detaches before the native frame closes. The default JCEF client releases queries after closing the frame, which can crash the shared CEF process on rapid replacements.
- `OpenCodeSessionAccess` gates draft and prompt delivery. Require a live 2.x `projectID` and match the Location's project ID when available. Only the literal `global` allows drafts alone in a verified directory. Git and non-Git directories can both have project IDs. Archived or foreign sessions reject both actions. Capture the displayed session, panel, connection and revision before preparing context. Verify trust, workspace, live session ownership and source again before sending.
- Keep saved navigation misses readable when disconnected or in Safe Mode. Before creating a diagnostics conversation, recheck the selected log entry, trust, panel revision, connection and physical workspace. Verify the new session's ownership, search permissions and private root status before sending the prompt.
- Trust revocation invalidates captured actions and pending navigation, discards cold drafts, clears legacy approvals and cancels recovery. A grant rechecks the displayed session. Trust events must never create a panel or service. Check navigation logging consent at click time and again before writing.
- Draft preparation is serial. A cold panel can hold unsent context for two minutes. Each attempt has three seconds to edit the draft or click New Session and ten seconds to report the result. Match the acknowledgement to its attempt. Retry only after confirmed non-delivery, after 1.5 seconds, up to 12 submitted attempts per item. Recheck the destination before retrying. Never replay a missing acknowledgement or queue a direct prompt for the next conversation.
- On an empty Solid 2.x Home page, preload `/new-session` through Solid Router's `focusin` handler. A slow first import can otherwise let the tab save timer write the previous state. Wait for the new module and stylesheet links to load, then recheck activity and tabs before one native click. Require the matching persisted tab, server and checkout before insertion. Classic 1.x saves the tab immediately; Rune has its own draft route.
- Only offer stack analysis for JVM frames in consoles and diagnostic files. Check the source name even when a frame supplies a line number. Exclude README variants, scripts, Markdown and source examples. After-line-end inlays keep console text and frame links intact. A selected range takes precedence over caret-based analysis, including when that range is invalid.
- Automatic continuation defaults off. Each owned server publishes its own generation and suspend gap. Verify the idle root conversation, last message revision, age, directory, trust and connection before consuming its recovery claim. Retry unavailable reads only. Use `/session/{id}/message` and `/session/{id}/prompt_async` on 1.x, `/api/session/{id}/message` and `/api/session/{id}/prompt` on 2.x. The embedded 1.x `/api/session` history is independent.

### Notifications and permissions

- Process events and pending requests in order on one worker. Scope them by backend, generation, protocol, directory and notification epoch. Losing the last trusted panel invalidates queued events. Verify the project and workspace off the EDT; recheck the panel and connection on delivery. Moving, archiving, restoring or deleting a session invalidates its notifications.
- Keep one review per request and Location. On panel disposal or trust loss, expire its actions and reconcile pending requests for remaining trusted panels, even if IntelliJ expired the notifications first. Never transfer actions or replay turn alerts.
- A terminal event clears the busy badge. Suppress cancellations and paired idle events after failure. Verify live requests against their Location. Restored requests stay silent.
- On 2.2.1+, compare the global `/api/session/active` snapshot with `GET /api/session?directory=…&parentID=…&limit=50`. Only a running direct child in the same directory and project suppresses **Response ready**. Keep the filters on cursor requests. Stop at a match, a short page, an invalid or repeated cursor, a server change, ten pages or the shared three-second read budget. A failed or incomplete lookup cannot establish that a child is running.
- The current document reports its mute list, server visibility, tab IDs and sound settings separately from the settings mirror. Never use these hints for authorization. Rune plays WAV natively. Solid gets a JVM fallback only without AAC support; 2.x requires an open session or root tab and gains request sounds in 2.2.3.
- Keep permission details out of notification payloads. Fetch the live session and request for review and again before a single reply. Require `PROMPT` access, the same owner, action, resources and saved patterns. Missing or ambiguous details allow navigation only. Offer `always` only for a known project and nonempty save patterns.
- On 1.x verify the conversation, child lineage and pending owner before Auto-Accept. On 2.x wait for the current page’s saved setting and verify the native command’s scope. Shared Service requires project scope (2.0.28+); only owned servers can change the global default.

### Custom commands

- `OpenCodeProjectRuntime.commands` reads `/api/command` for the connected 2.x Location and resolves registered names against `/api/config` in reverse source order. The registry supplies names and descriptions, without a revision or path. Read only the selected JSON definition or a bounded Markdown file under a known host root. Unknown higher-priority sources, symlinks, mismatched descriptions and shadowed mounts prevent approval. Only offline settings list local project files.
- The project catalog caches menu metadata, never command text, complete config or credentials. Refresh approved names asynchronously on connection and registry changes, with bounded startup retries. Settings, confirmation and dispatch read live definitions. Bind approvals to the working directory, name, scope, path and definition. Recheck menu placement, approval, project trust and the displayed session before a single non-replayed POST. OpenCode executes by name; the checks cannot pin a server-side revision.
- Share the physical workspace and shortcut list only within an IDE `UpdateSession`. Resolve the workspace before entering the shortcut supplier: IntelliJ can suspend and restart a nested computation. Check placement before reading an inapplicable prompt. Keep invocation and dispatch independent of this snapshot.
- Use `OpenCodeCommandMarkdown` for both source verification and shell classification. Reject ambiguous frontmatter that could make the CLI fall back to another source. Require fresh shell consent for the exact command and arguments when expansion can form a shell block. Adjacent `.ocwp.json` changes menu placement only.

### Sandbox and launcher

- `SbxLaunchSpec` / `SbxCli` and the launcher's `parse_spec` must agree on one bounded UTF-8 YAML snapshot (1 MiB), names, mounts, environment expansion, kits and image selection. Invalid YAML stops sandbox startup. Validate the merged edit before confirmation and persistence; preserve comments, key order and unknown keys when the parse remains equivalent. Relative specs derive the name from the resolved checkout. Keep absolute specs with custom names absolute during migration.
- `workingDirectory` selects the guest cwd inside the mounted canonical directory. Backend identity, workspace, kits, and persisted sessions stay keyed to the mount root. Guest paths are used for browser/REST consumers; host paths are used for IDE navigation. Reject escapes and outside symlinks.
- Extra-mount host variables support only a leading `${NAME}` or `${NAME:-fallback}` plus an optional suffix. Expansion is literal and non-recursive; never `eval`. Guest paths and kit references are not host-variable templates. Missing host mount paths are skipped, not recreate reasons.
- `SbxMountedPaths` pins physical bind sources, guest links, hidden host trees and the working directory to the verified launch. Preserve them across draft parking and port changes. A more specific guest mapping wins. Reject conflicting modes, unverified aliases and mounts or links that would hide the working directory or storage.
- `OpenCodeSettingsWorkspace` binds file choosers, kit edits and command discovery to the loaded physical root. Resolve paths and refresh the VFS off the EDT. Ignore results after a reset or edit. `SbxKitSpecFile` rechecks the physical descriptor, disk contents and unsaved IDE document before writing up to 1 MiB of UTF-8. Save writes immediately; Apply changes the kit list.
- Start never recreates a VM. `SbxCli.recreateReasons` and the Apply plan distinguish live port/kit changes from restart/recreate changes. Kit additions use the serial worker and checkpoint each success; adopted VMs are not modified or auto-removed. Reset is the explicit destructive operation.
- Docker OpenCode 1.x and 2.x are separate v3 kits/images. `openCodeVersion` selects the kit; optional 2.x `openCodeImage` pins the base image, not the OpenCode release. The minimum sbx version is `SbxCli.MINIMUM_SBX_VERSION`. Upgrade uses OpenCode's own upgrade command and keeps the VM; Reset drops the in-guest upgrade and re-resolves the kit.
- `OpenCodeMcpConfig` inspects up to 4 MiB per JSON/JSONC document, using the CLI's source order and MCP schema. Require a verified read-only host config bind before sharing. Deliver translated defaults through an anonymous guest tmpfs file via `OPENCODE_CONFIG`, respecting Linux's 128 KiB environment string limit. Keep Docker's `OPENCODE_CONFIG_CONTENT`, relative references, project overrides and permission settings intact. Never read or copy host authentication storage.
- IntelliJ MCP access requires a separate opt-in and approval for the actual IDE port. Use `/stream` for 2.x; a verified supported 1.x executable may use `/sse` when needed. Recheck the endpoint, spec, trust and VM before granting access. Remove only rules with a matching creation receipt, unchanged policy and verified identity. Retry incomplete cleanup before reuse.
- `SbxSessionStore` distinguishes the installed bind from the next VM's requested folder. Only the generated writable store can replace a guest data directory. Verify the VM ID, name, OpenCode agent, workspace and mount before linking. Never relink adopted storage. The packaged launcher supplies the guest scripts; they preserve the original folder and mark incomplete copies. Record `sessionStoreLinked` only after a healthy launch. Recheck storage before Reset.
- Local-kit consent covers the bounded tree and any external protected folder. Reject unreadable, cyclic or oversized inputs and option-like references. Pass each `sbx create --kit` value as one CSV field, including commas and quotes. A descriptor or ZIP check cannot guarantee that Docker will build the kit.
- Changing protection, persistence, memory or CPU count takes effect at Reset. Check for overlaps with the installed, requested and inventory-reported stores before changing access. A live port change keeps the original connection until the candidate mapping is healthy and still belongs to the same VM and server.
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

- On Linux, register `OpenCodeRuneFrontend.buildBootScript` at document start. Rune’s optional Wasm warm-up can [crash JCEF before first paint](https://github.com/anomalyco/opencode/issues/72150). Only the top-level panel document at `/` skips the same-origin `/warm.js` worker named `warm` during startup. Restore `Worker` on load unless another script replaced it. Keep service workers and session URLs intact. `check-browser-contract.mjs` checks the boot document and constructor before the wire and browser tests.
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
- Session creation and lookup require a bare record with `directory` on 1.x and an envelope with `data.location.directory` on 2.x. Reject competing identities on the envelope. Use the same protocol-specific record parser for children and legacy creation events. A missing or malformed Location cannot fall back to a legacy directory.
- Session/message list endpoints may be bare arrays or `{data, cursor}` envelopes depending on stack. Preserve cursor pagination, creation-versus-updated ordering and the distinction between failed reads and successful empty history. Tool parts live on assistant messages; there is no GET-by-part route.
- Browser tests use `openContext` with origin-scoped Basic auth and a protected JSON navigation before loading the UI. Use a separate context per origin. Only the 2.6.0–1 fixture adjusts credential omission on local `/api/` fetches. Keep secrets out of page scripts, URL parameters and command arguments. `contract-get.mjs` reads credentials from the environment and rejects redirects.

Repository: https://github.com/moritzfl/intellij-opencode-web-panel
