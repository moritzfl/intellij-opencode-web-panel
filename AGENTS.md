# AGENTS.md

Project-specific guidance for future implementation work. Keep this file short: detailed implementation contracts live in [docs/development.md](docs/development.md); concise validation results and retest steps live in [docs/validation-limitations.md](docs/validation-limitations.md).

## Project and source layout

- Product: **OpenCode Web Panel**. Plugin ID/package root: `de.moritzf.opencodewebpanel`.
- Repository: `https://github.com/moritzfl/intellij-opencode-web-panel`.
- Keep public labels, docs, and Marketplace metadata aligned with the product name. Never reintroduce old fork identifiers (`opencode-web-ui`, public `OpenCodeWeb`, `com.github.xausky.opencodewebui`, or the old fork URL).
- Main sources: `src/main/kotlin/de/moritzf/opencodewebpanel`; tests mirror them under `src/test/kotlin`.
- Package dependency order is enforced by `OpenCodeArchitectureTest`: `configuration` → `server` → `browser` → `features`; `ui` depends only on `configuration`/`server`; `settings` on `configuration`/`server`/`ui`; `toolWindow` composes the lower layers. Do not add unclassified packages or optional layer exclusions.
- Metadata: `src/main/resources/META-INF/plugin.xml`; icons: `src/main/resources/icons`.

## Runtime and server rules

- Host CLI versus Docker Sandbox (`sbx`) is **per project**, resolved with `OpenCodeServerBackendRegistry.backendFor(project)`. Project YAML (`opencode-sbx.yaml`) is the source of truth for sandbox options and `hostPort`; a missing spec means Host CLI. Apply must preserve valid existing YAML where possible and fail closed on invalid specs.
- Host `useSharedService` is application-wide: missing/null = Automatic, true = Shared Service, false = Dedicated Server. Resolve Automatic off the EDT. Prefer Shared Service only on supported CLI 2.x installations; never change an explicit choice because pairing or connection failed.
- Shared Service requires CLI 2.x ≥ 2.0.17. Its connection owns one JVM event reader, not the service. Probes/health checks/reconnects are read-only: never use bare `opencode api` or `service start`, stop/restart the service, or reload all Locations. Verify registration through authenticated `/api/info`, pair, and keep only the client token in memory.
- Use `getConnection()` for a consistent URL/credential/protocol/generation snapshot. JVM requests use physical loopback `url`; JCEF auth/navigation/scripts use `browserUrl`. Shared panels use `ocwp-<directory hash>.localhost`; bypass service workers so returning origins authenticate. Disconnect must unload the shared web client. `ownsProcess` gates restart/upgrade/log/port/recovery operations.
- Shared Location routes use `location[directory]` and JSON `location.directory`; `/api/session/active` and `/api/event` are global, so route events by exact Location and resolve unlocated session events before publishing. Detach project bindings on close.
- Minimum supported OpenCode is **1.18.0**; CLI 2.x is also supported. Do not raise the floor or invent pre-1.18 shims. One-x compatibility is best-effort: gate 2.x-only commands/DOM/storage features instead of emulating them with divergent state.
- Protocol detection is JSON-only, in this order: `/global/health` healthy → `V1_18`; `/api/info` numeric `pid` + string `version` → `V2_CLI`; `/api/status` same shape → `V2_CLI`; `/api/health` healthy → `V1_18`; numeric `pid` without `healthy` → `V1_18_EMBEDDED_V2`; otherwise `UNKNOWN`. HTML 200 is not protocol evidence.
- Owned launch is `opencode serve --hostname 127.0.0.1 --port <port> --print-logs`; basic-auth username is `opencode`. Accept both known listen banners, but never treat an in-VM `0.0.0.0` bind as the browser URL. Child proxy settings follow the Server tab; loopback belongs in `NO_PROXY` when a proxy is set.
- Process-affecting settings changes stop the owned server so the next panel load restarts it. Owned ports are per project: Auto or Fixed; sandbox serve stays on `0.0.0.0:4096`, with the host loopback mapping published only after health.
- SBX lifecycle operations share a per-backend serial worker and never block the EDT. Start never removes/recreates a VM: incompatible kits, mounts, config sharing, version/image, or other create-time changes require `RECREATE_REQUIRED`/explicit Reset. Cleanup must finish before a subsequent Start. Use foreground `sbx exec` for owned serve; never `sbx run` TUI/serve or detached serve.
- Creating/extending a VM requires a trusted project and acknowledged exposure fingerprint. Store secrets only in IntelliJ `PasswordSafe`, never XML/YAML/logs. Ownership is sandbox-id-based; never adopt by name/workspace alone. Shared host config is read-only; never read/copy/modify host `auth.json` or the host credential database, and never seed host OAuth into a sandbox.
- The standalone launcher must provision like `SbxCli`, preserve piped stdin/stdout and ACP behavior, reject foreign existing VMs, and keep credentials out of curl argv. See `docs/development.md` for the detailed sandbox and launcher contracts.

## Browser, navigation, and UI rules

- UI-behavior settings are **injection safeguards**, not cosmetics. Disabled builders return `null` and schedule nothing; toggling off reloads to remove listeners/patches/styles; toggling on injects/reloads as needed. Never inject a “disable” script.
- Register every `OpenCodeJsQuery` before native browser creation/display. Early scripts use Chromium document-start registration plus `onLoadStart` fallback; post-load features use the centralized injection lists. Builders must be idempotent. Consume event streams JVM-side, not from injected JS.
- Prefer locale/design-independent structural DOM signals (`data-slot`, `data-component`, hrefs, sprite icons), never translated labels or Tailwind classes. Keep observers bounded and cheap. Validate injected JS against a real page; script-text/unit tests alone prove nothing about DOM behavior.
- **Navigation gesture contract:** an unmodified primary click uses IDE navigation for addressable files, code references, diffs/Review, and directories; Alt/Ctrl/Cmd+Click stays with native OpenCode. Right/middle/non-primary clicks also stay native. Plain directory click activates/reveals Project View and suppresses native expansion; modified directory click expands natively.
- Prevent duplicate IDE/native delivery. Solid diff delivery is resolved on window-capture `click`; passive pointer tracking latches modifier intent without claiming native controls, and detail-zero keyboard activation remains supported. Solid file-tree pointer isolation is limited to addressable rows, with file/directory delivery on `click`. Selects, prose, Markdown links, code references, and unrelated controls keep native pointer behavior.
- Diff resolution is limited to structural edit/Review/diff rows. Ordinary prose, anchors, and code are not diff targets. Unknown, ambiguous, stale, virtualized/unaddressable, or changed destinations fail closed; never guess a path or turn. Preserve literal path payloads and exact resolver behavior, including `%`, `#`, `?`, whitespace, locators, and explicit directory `/` intent.
- Rune (2.6+) uses its canvas/accessibility-mirror adapters and query routes; Solid/1.x uses the Solid DOM adapters. Do not apply Solid selectors to Rune or enable Rune automation mode. Modified clicks always remain native. See `docs/development.md` for the current DOM, path, Review, and shortcut contracts.
- JCEF replacement builds the successor before disposing the predecessor and keeps the old panel on failure. Never disconnect the JVM event reader on the EDT. Stop→Start on owned servers keeps the existing document; Shared Service Disconnect unloads it. Renderer watchdog/recreate budgets and recovery throttles must remain intact.
- Tool-window id is `OpenCodeWebPanel`; never change it to generic `OpenCode`. `OpenCodePanelController` owns one browser/stable container per project, including editor transfers. Title actions stay few/icon-only and the gear menu duplicates them.
- Settings path is `Settings > Tools > OpenCode Web Panel`, with child page `This Project`. Application tabs are **Server**, **Panel**, **Docker Sandboxes**; restart/status/port belong to the project page. Apply uses an immutable plan and typed effects, asks only for recreate/restart/start/new exposure, and keeps secrets in `configuration`/PasswordSafe. Disk/probe work stays off the EDT.

## Validation and release

- Format and test with `rtk ./gradlew ktfmtFormat` then `rtk ./gradlew check` in this environment. Run `check` after Kotlin, Gradle, descriptor, settings, protocol, or lifecycle changes.
- After OpenCode updates or injection/wire changes, run gates in order: **DOM → wire → feature-specific real-browser**. `node scripts/check-browser-contract.mjs [/path/to/opencode]` selects the Solid or Rune harness. Update marker/Persist classifications and operation inventories in the same commit as the integration.
- Headful JCEF tests are opt-in: `rtk ./gradlew test -Pjcef`; use `-PlocalIdePath=/path/to/IDE` for an installed IDE. `-Pjcef` does not replace full `check`. Presence checks do not prove selector meaning, storage semantics, or synthetic-event acceptance.
- Before release, run `./gradlew verifyPlugin` against recommended IDEs and require Compatible targets with zero deprecated API usages. Record evidence and remaining limitations in `docs/validation-limitations.md`; do not claim unrun platform/live coverage.
- Keep `docs/validation-limitations.md` compact (about 30 lines): what was tested, target/date, and how to retest. No run narratives, stopped attempts, superseded diagnostics, or internal log timelines; detailed logs belong in CI or temporary artifacts.

## Git and privacy

- Do not commit unless explicitly asked. Before committing, inspect `git status`, `git diff`, and recent commits; stage only intended files and never revert unrelated local changes. Keep commits concern-focused; no push/tag/publish without separate approval.
- Rewrite real customer/project/transcript examples into neutral fixtures before committing. Never commit proprietary names, customer paths, internal hosts, tokens, or credentials.
