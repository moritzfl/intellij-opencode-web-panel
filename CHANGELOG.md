<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# OpenCode Web Panel Changelog

## [Unreleased]

## [2.17.1] - 2027-01-02

### Fixed

- In JetBrains Remote Development, the panel now authenticates on the IDE backend. Previously, it could show **No OpenCode server found** or **Connect to a server** even when the server was running ([#26](https://github.com/moritzfl/intellij-opencode-web-panel/issues/26)).
- Remote Development panels now receive live updates and reload after a fixed-port restart. IDE actions follow conversation switches.
- On OpenCode 2.7, clicking the file header in Review opens the selected diff in the IDE again.
- **Add Selection to OpenCode Chat** keeps large snippets inline in the draft on OpenCode 2.7, including selections over 16 KiB or with 200 or more line breaks.

## [2.17.0] - 2026-12-28

### Added

- **Explain Selection with OpenCode** sends selected code or documentation, the project-relative path and line numbers to the verified project conversation.
- **Explain with OpenCode** appears beside JVM exceptions in consoles. Select specific frames in a console, log or plain-text trace to use **Explain Stack Trace with OpenCode**. The panel strips absolute frame paths and redacts common credential assignments.
- **Run OpenCode Custom Command…** runs approved OpenCode 2.x commands from Tools, the editor or the VCS Log. Review project and global definitions under **This Project → Custom Commands**. Possible shell execution requires confirmation each time.
- **Server → IntelliJ MCP** checks your global OpenCode configuration, links to MCP Server settings when disabled and offers compatible URLs to copy. OpenCode 2.x requires `/stream` (IDE 2026.1+). The optional LLM Subscription Usage plugin can keep existing URLs in sync.
- Docker Sandbox settings add choosers for mounts, kits and the working directory. **Edit Kit Descriptor…** includes unsaved IDE edits and detects conflicts.

### Changed

- **Add Selection to OpenCode Chat** appends one fenced snippet with its file name and line numbers. Adding context preserves existing draft text and `@` references. If the panel is slow to start, it retries only after confirming that nothing was inserted.
- **Review permission…** shows the requested access and any proposed project rule before you answer. **Auto-Accept** identifies its scope: conversation, OpenCode project or global default.
- **Resume interrupted conversations automatically** now defaults to off. Enabling it lets Dedicated Server and Docker Sandbox send “Continue” after a restart or wake. This can run tools.
- Sandbox access to IntelliJ MCP defaults to off. Existing YAML choices are preserved. The panel asks you to review new IDE ports and warns if network access may remain after shutdown.

### Fixed

- Revoking project trust clears pending drafts, links and notifications and cancels recovery and navigation analysis. Moved or archived conversations lose their actions.
- Shared Service rechecks each project’s directory on reconnect and retries slow registration without restarting OpenCode. On OpenCode 2.6+, local conversations keep receiving updates when the IDE browser reports that the machine is offline.
- Failed or stopped turns no longer trigger **Response ready**. On OpenCode 2.2.1+, the panel also checks for running subagents before announcing completion. Alerts respect conversation mute and server visibility on supported versions.
- Rapid runtime switches could leave all panels blank after a browser crash. On Linux, the panel also skips an optional OpenCode 2.6+ startup step that can crash the browser. If the browser crashes again within ten seconds of automatic recovery, **Retry** reopens it while keeping the server running.
- Dropping an inaccessible project file no longer risks attaching a copy. The panel warns if it could only insert a path as text.
- Manual Start honors **Automatic** host selection. **Use Automatic Port** retries a failed fixed-port bind even with logging off.
- Sandbox port changes keep the old connection until the new one works, then reopen the verified conversation. Copy unsent text first.
- **This Project** protects external YAML edits. **Reset Sandbox** explains which conversations survive. The panel and launcher check VM identity, mounts and storage before replacement.
- Sandbox file links follow verified mounts. Shared MCP defaults preserve project overrides, relative references and Docker tool permissions.
- OpenCode 2.6.7: clicking an inline file path such as `CHANGELOG.md` in a reply opens it again, and clicking an activity summary opens the diff for every file it lists, including edits separated by a `wait` call.
- OpenCode 2.6+: IDE actions mapped to Option plus a letter on macOS or Ctrl+Alt plus a letter on Windows and Linux now work from chat without replacing selected draft text. **Toggle Review Panel** switches between **Session** and **Changes** in narrow panels.

### Removed

- The plugin no longer adds a response-model label in narrow panels on OpenCode 2.6+ (Rune). It could only attach to unformatted replies, and Rune has no native place for it yet. Narrow panels on OpenCode 2.0–2.5 keep the label.

## [2.16.3] - 2026-12-21

### Fixed

- Rune promotional-tip suppression now covers Browse, Hex, and provider upsells, including absent
  provider state, without changing saved history or breaking toggle-off and Reset Web State.

## [2.16.2] - 2026-12-20

### Changed

- **Click** a file or code reference to open the IDE editor, a change to open the IDE diff viewer,
  or a directory to reveal it in Project View. **Alt/Ctrl/Cmd+Click** and non-primary clicks keep
  OpenCode's native behavior, including folder expansion. This applies to Rune, Solid, and OpenCode
  1.x. Enter on a focused Rune file or change follows the same convention.
- The panel hides Chromium's right-click menu, including its Paste entry. OpenCode's own
  menus and the IDE Paste shortcut remain available.

### Fixed

- Shared Service waits for a new service to finish starting and reconnects automatically when it
  gets busy. Brief stalls keep your current page and draft open.
- CLI 2.x form notifications and reconnect reconciliation now use the correct form route for
  each OpenCode version, while ignoring only the global MCP elicitation sentinel.
- Rune compact footers match native wide hover behavior: model and variant beside Copy response
  with native duration/TPS values, clicked-turn boundaries, duplicate-label handling, and locale
  catalogs. Model and variant come only from the answering message, never an earlier step.
- Rune navigation keeps changes tied to the clicked turn, preserves literal filenames and avoids
  duplicate opens. Typing Enter in the composer no longer triggers unrelated links. Rune 2.6.6's
  non-`section` scroll containers remain supported without weakening session ownership checks.
- Source navigation and the empty-diff workspace-file fallback reselect the text editor after a
  preview provider and preserve diff highlight metadata, including Jump to Source from conversation
  diffs. Tool diff reads now reject stale or malformed assistant records instead of opening a
  partial or wrong-file diff, while retaining classic 1.x patchless-response compatibility. If a
  diff cannot be loaded or rendered, the verified file opens at its first changed line when known,
  or at the file start; ambiguous destinations still fail closed.
- Async chat delivery is pinned to its originating page, file-only paste retains native fallback,
  split and double-encoded settings restore without leaking permissions, and Rune boot failures
  can trigger chunk recovery.
- Rune shortcut dispatch no longer risks firing a stale remapped chord after Settings; reload
  the panel after changing Settings before using IDE-dispatched shortcuts again.

## [2.16.1] - 2026-12-17

### Added

- OpenCode 2.6 Rune support: query-based navigation, timeline and Review diffs
  (working tree, branch, and last turn), file/code/external links, paste and file
  drops, and live keybind remapping with Rune's literal, named, aliased, unbound,
  and multi-stroke chord forms.
- Rune also gains namespaced settings and Auto-Accept, session-tab path previews,
  response-model labels for unique plain-text responses, promotional-tip
  suppression, cursor mirroring, and chunk recovery, with a dedicated
  real-browser compatibility lane.

### Fixed

- The IDE regains keyboard focus after you drag a macOS screenshot thumbnail
  into chat, including in full screen.
- Shared Service recognizes equivalent Windows directory paths for Auto-Accept
  and retries missing project checks when the conversation becomes active or
  you open the gear menu. The menu explains when the toggle is unavailable.
- The password button keeps its width when switching between **Show** and
  **Hide**. A crossed-out eye now marks **Hide**.
- Grouped diff/edit navigation works again in OpenCode's classic and New Solid
  timelines (through 2.5.1), including collapsed file-tool groups and turn-level
  changed-file rows. Repeated file changes open as an ordered diff chain.
- Rune shortcuts preserve composer focus and Stop behavior, honor namespaced
  settings precedence, and reject malformed remaps instead of firing the wrong
  command. Response and path overlays now survive early installation, new turns,
  and session navigation without stale or ambiguous labels.

## [2.16.0] - 2026-12-16

### Added

- **Keymap → OpenCode** offers 17 more assignable OpenCode 2 actions, including
  the command palette, chat focus and search, message and session navigation,
  shell mode, and project, worktree and branch selection. **Keyboard Shortcuts…**
  opens the IDE keymap filtered to OpenCode actions.

### Changed

- Startup and error views wrap long messages and scroll in narrow panels.
  **Cancel** and **View Log** stay at the top during startup. After a failure,
  the panel puts the relevant recovery action and settings link first.
- The toolbar, gear menu and project settings show **Start** or **Restart**
  for owned servers and **Connect** or **Reconnect** for Shared Service.
  Project settings explain when you need to apply edits before using an action.
- Settings show copy feedback, mask the password when you leave the tab and
  take you to the correct tab if an executable path is invalid.
- Sandbox conflicts offer **Adopt Sandbox** when possible. **Delete and Replace…**
  names the VM and explains what will be lost. Both replacement and reset check
  sandbox access and local kits before deleting the VM. Project settings show
  where conversations are stored and which changes take effect at the next reset.

### Fixed

- **View Server Log** and startup diagnostics no longer fall back to another
  project's log or the previous start attempt. Retrying a cancelled sandbox
  start restores the progress display and **Cancel** button.
- A failed sandbox network policy check can be retried without offering to
  set up a new policy until the check confirms that none exists.
- Opening another conversation no longer leaves the panel waiting for a page
  that has already loaded.
- The Auto-Accept check mark updates immediately from the menu or keyboard
  shortcut and follows the current OpenCode 2 project's saved setting.
- The optional workspace warning and red border now follow newly created
  conversations, moves between projects and reconnects. Switching quickly
  between conversations no longer lets a late result mark the wrong one.

## [2.15.0] - 2026-12-15

### Added

- Host CLI projects now share the background service with Desktop and the
  TUI by default on OpenCode 2.0.17 and later 2.x versions. Opening the panel
  starts the service if needed. Each workspace keeps its own tabs, drafts and IDE
  notifications. Disconnecting or closing the IDE leaves the service running.
- Under **Server → Host CLI**, you can turn off automatic startup or choose
  **Dedicated Server** to keep IDE control of the port, password and proxy.
  **Automatic** uses Dedicated Server on older installations or when the
  service is disabled. Docker Sandbox projects keep their own server.
- With **Shared Service**, the IDE's Auto-Accept toggle requires OpenCode
  2.0.28+ and a conversation in the panel's directory with a non-global
  project ID. It applies to all worktrees with that ID.

### Fixed

- OpenCode 2 uses the configured working directory for Changes and pending
  permissions. Switching conversations refreshes the IDE's Auto-Accept
  indicator without blocking the UI.

## [2.14.1] - 2026-12-12

### Fixed

- Chat navigation keeps line and column numbers in compiler output, formatted
  paths and Markdown links, including positions OpenCode 2 drops while rendering.
  Clicking nearby prose or a web URL in a stack trace no longer opens a local file.

## [2.14.0] - 2026-12-12

### Changed

- On OpenCode 2, the compact layout setting now expands chat, composer and Home
  to the available panel width. Desktop tabs, project navigation and review
  remain available on wide panels. OpenCode 1 keeps its compact layout behavior.

### Fixed

- Host CLI and Docker Sandbox starts use the password configured in the IDE
  even when `OPENCODE_PASSWORD` is already set in the environment. The
  standalone sandbox launcher now prints a working URL and temporary password
  for OpenCode 2 when no password is supplied.

## [2.13.0] - 2026-12-05

### Changed

- Theme sync follows the IDE's light or dark theme through Chromium's **System**
  color scheme. Turning sync off restores the OS color scheme without reloading
  the chat.
- **Auto-Accept Permissions** has a shortcut
  (<kbd>Cmd+Option+Shift+S</kbd> / <kbd>Ctrl+Alt+Shift+S</kbd>). On OpenCode 2
  it runs OpenCode's own auto-accept command for the conversation's project,
  and the checkbox follows OpenCode's current setting. On OpenCode 1.x it
  toggles the existing conversation-scoped auto-accept.
- OpenCode 2's review panel, jump-to-message, session search, open-file and
  settings commands are available as IDE actions (Keymap → OpenCode), with
  defaults chosen not to collide with IntelliJ's own shortcuts. They stay
  hidden on OpenCode 1.x, which does not have those commands.

### Fixed

- A file or code reference that names a line range (`Foo.java:99–109`,
  `Foo.java#L99-L109`) opens the file with that range selected. Hyphen, en
  dash and em dash separators are accepted, including references in review
  text that point at existing files rather than a diff.
- Host CLI auto-detect finds OpenCode Desktop sidecars in older and custom
  Windows installer locations and in Beta bundles and caches on Windows,
  macOS and Linux ([#24](https://github.com/moritzfl/intellij-opencode-web-panel/issues/24)).

## [2.12.0] - 2026-11-21

### Added

- Opt in under **Server → Startup and Logs** to saving missed file links and
  code references to a per-project log, with both absolute paths, IDE OS,
  runtime, and OpenCode version. **Navigation Misses…** in the panel gear menu
  can add the affected project's public GitHub or GitLab repository to help
  reproduce the miss, analyze a selected entry from disk on demand, and open
  the private email contact or public GitHub issue form.

### Changed

- Copy server and navigation log paths or reveal them in the system file
  manager from Settings. The project Settings page uses the same actions for
  its server log instead of **View Server Log**.
- Add **Mounts** from a file or folder picker, or type the path. Add **Kits**
  by picking a kit folder, its `spec.yaml` or `spec.yml`, or a ZIP file. You
  can still enter a registry or Git reference. Picked paths are saved relative
  to the project or with `~` under your home folder when possible, so the
  shared `opencode-sbx.yaml` can work on a colleague's computer.
- **Extra-Network Kit for This Project…** replaces **Create Extra-Network Kit
  Template**. Set the hosts in an editor inside Settings, then **Save and Add**
  to write the file and add it to the form. Cancel does neither.
  **Edit spec.yaml** opens a local kit's descriptor without leaving Settings.
  An existing network kit opens as-is; **Restore Template** brings the
  template back.
- Mount and kit tables flag missing paths and kit folders without a descriptor.
  Long paths keep both ends, and the tables stay readable in narrower Settings
  windows. Click to select a row or double-click to edit it.
- The sandbox **Working directory** has a folder chooser limited to the
  project.
- The choosers for the OpenCode directory and the OpenCode and `sbx`
  executables show hidden folders such as `~/.opencode/bin`. Cancel keeps the
  current Auto or Custom mode.

### Fixed

- Files written to `opencode-sbx/` by Apply, a sandbox start or the
  extra-network kit appear in the Project view and the IDE's file chooser
  right away, not only after the IDE refreshed its files.
- **Docker kit docs** opens Docker's page for the current kit format.

## [2.11.0] - 2026-11-17

### Added

- Host runtime auto-detect supports OpenCode Desktop installations on Windows,
  macOS and Linux, including versioned Desktop CLI caches. For a Desktop-only
  setup, use **[Desktop 2.2.0+](https://github.com/anomalyco/opencode/releases/tag/v2.2.0)**,
  which bundles the CLI on all three platforms. Production Desktop 1.18/1.19
  embeds the server without a standalone CLI; install the CLI separately or
  upgrade Desktop. A standalone CLI takes precedence when both are installed.
  Custom macOS app and Desktop launcher paths resolve to the bundled CLI
  without opening the Desktop window.
  Thanks to [@makerwitawat](https://github.com/makerwitawat) for reporting
  [#24](https://github.com/moritzfl/intellij-opencode-web-panel/issues/24).
- **Hide promotional tips for Browse, Voice, and other tools** in the Panel
  settings, enabled by default. Suppresses OpenCode 2's tool-install cards
  without changing saved tip history or hiding normal notifications.

## [2.10.0] - 2026-11-14

### Changed

- Applying the application settings asks before it restarts OpenCode servers
  that are running or starting, which happens when the password, the OpenCode
  or `sbx` executable, or the HTTP proxy changes. Declining leaves every
  setting unchanged. A server you stopped now stays stopped and uses the new
  settings at its next start.
- Project settings ask before Apply only when it recreates the sandbox,
  restarts OpenCode, starts a stopped server, or gives the sandbox new access.
  Retrying a failed server and changes that apply live or wait for the next
  Reset no longer prompt, and the confirmation says what each change does:
  applies now, restarts OpenCode, or recreates the sandbox.
- The project page's server button reads **Start Server** while the server is
  stopped.
- **Docker Sandboxes** checks the network policy when the settings open. A
  policy set up in a terminal or by your organization shows as present, and a
  removed one is noticed before the next sandbox start.
- The OpenCode and `sbx` executable settings show which executable a start
  would use and its version, or what is wrong, while you edit them. **Detect**
  is gone: choosing **Custom path** starts from the detected executable, and
  Apply rejects a new custom path that is not an executable file.
- The project page offers **Reset Sandbox…** next to the other server actions,
  with the create-time settings that wait for it right below.
- The project page says when its server actions need Apply first, and why a
  sandbox action is unavailable.
- Choosing **Docker Sandbox** shows right away whether this computer has a
  recent enough `sbx` and a network policy, with a link that opens the
  **Docker Sandboxes** settings tab. The application page links back to the
  project's runtime choice.
- The application settings have three tabs: **Server**, **Panel** and
  **Docker Sandboxes**, so Host CLI users never scroll past sandbox setup. The
  Panel options are grouped into Appearance, Navigation and Input,
  Notifications and Status, and Recovery, with shorter descriptions and labels
  that say what each option does and are found by the settings search. The
  Panel tab has **Restore defaults**.
- The project settings list the directory, the runtime, the Docker Sandbox
  options and then the server. Memory, CPUs, mounts and kits sit in a
  collapsible **Resources, Mounts and Kits** section that opens when any of
  them is set. Each description says when a change takes effect, and the
  sandbox checkboxes say what they do. **Detect** next to the directory is
  gone: **Custom directory** starts from the project root. The port
  description follows the runtime and an invalid port is marked while typing.
  Empty mount and kit tables offer an add link, and the mount table's tooltip
  explains `${NAME}` host paths.
- The project settings moved from **Tools | OpenCode Web Panel (Project)** to
  **Tools | OpenCode Web Panel | This Project**, next to the settings they
  depend on.
- Each runtime has one name everywhere: **Host CLI** and **Docker Sandbox**,
  in the settings, the server status, the Apply confirmation and the tool
  window stripe, which reads **OpenCode (Host CLI)** or **OpenCode (Sandbox)**.
  Dialog titles and buttons use title case, and the Recreate Sandbox
  confirmation says that it does what Reset Sandbox does.
- The startup error card wraps its actions instead of cutting them off in a
  narrow tool window, and lists first the settings page that can fix the
  failure: **OpenCode Settings** for a missing executable, `sbx`, Docker
  sign-in or network policy, **Project Settings** otherwise. For `sbx`
  problems it opens the **Docker Sandboxes** tab, which the message names.
- **View Server Log** on the project page shows the end of this project's
  server log inside Settings, or the output of the current start when logs are
  off, instead of opening another application. It stays available while
  OpenCode starts and is disabled, with the reason, while there is nothing to
  show. The sandbox details under the server status show one item
  per line and can be copied.
- **CPUs** is a number field from 1 to 32, an invalid **Memory** value is
  marked while typing, mount host paths that do not exist on this computer
  show a warning, and the Docker image field is wide enough for a digest.
- **Check Sandbox Setup** marks checks that could not run yet, such as the
  guest network of a stopped sandbox, with ○ instead of reporting them as
  failures. Its description says what it tests: that the running sandbox
  reaches `models.opencode.ai`, not provider sign-in.

### Fixed

- The OpenCode tool window button returns to the place you gave it before
  2.9.0. The new internal tool window id in 2.9.0 put the button at the end of
  its sidebar in every project that had placed it elsewhere; each project now
  moves it back once, while the button is still at the end of the right
  sidebar. A place you chose since then, and later moves, are kept.
- Applying right after typing a new OpenCode directory no longer stops with
  "Loaded the sandbox settings of the new OpenCode directory"; the directory's
  own sandbox settings load and apply in one step. A folder chosen with the
  browse button loads its settings immediately.
- While **Docker Sandbox** is selected but not yet applied, the project page
  no longer reports the Host CLI server as the sandbox's running OpenCode.
- The settings search no longer finds live status texts such as "OpenCode
  server: Stopped".
- Declining a settings confirmation reports "Apply cancelled: Nothing was
  changed" instead of a generic save error.
- Changing only the spelling of the OpenCode directory (a trailing slash or a
  symlink) no longer reloads its settings or restarts OpenCode. A directory
  whose sandbox spec is invalid still stops Apply so the values that would
  replace it can be reviewed first.

## [2.9.1] - 2026-11-14

### Added

- A 2.x sandbox can pin Docker's OpenCode image instead of following `latest`,
  as a way out when Docker publishes a broken image. Project settings show the
  current 2.x tags under **OpenCode version → Docker image** (default
  `latest`); `opencode-sbx.yaml` takes `openCodeImage: 2.2.7` or a `sha256:`
  digest, and the standalone launcher honors it. Changing the image recreates
  the sandbox; OpenCode itself can still be upgraded inside it.

### Fixed

- **Upgrade OpenCode in Sandbox** works for 2.x sandboxes again. Since 2.9.0 a
  2.x sandbox could only get a newer OpenCode from **Reset Sandbox**, after
  Docker's OpenCode image had caught up with the release. The upgrade installs
  the newest release inside the VM with OpenCode's own installer; the plugin,
  the TUI, ACP, and `--web` of the standalone launcher then run it. It survives
  Stop/Start; **Reset Sandbox** returns to Docker's image.
- The OpenCode update indicator covers 2.x sandboxes again. It also checks
  Docker's OpenCode image and offers **Reset Sandbox** next to **Upgrade in
  Sandbox** when that image is newer than the running version.

## [2.9.0] - 2026-11-14

### Changed

- Docker Sandboxes create OpenCode from Docker's published kits
  ([`docker.io/sbx/opencode`](https://hub.docker.com/r/sbx/opencode)) for both
  versions. **OpenCode 2.x** uses Docker's latest OpenCode 2 kit instead of a
  binary installed by this plugin; **Reset Sandbox** (or the launcher's
  `--recreate`) picks up its latest release. **OpenCode 1.x** uses Docker's
  1.18.31 kit, and **Upgrade OpenCode in Sandbox** still updates it inside the
  VM. Both need **sbx 0.51.0 or later**; an older `sbx` stops with an update
  message.
- Switching the sandbox **OpenCode version** now recreates the VM, because each
  version is a separate image. A start that finds the other version stops with
  **Recreate Sandbox**; the launcher asks for `--recreate`.
- The plugin keeps each kit's own OpenCode configuration and merges its MCP
  entries over it. Docker's 2.x kit runs tools without approval prompts, because
  the sandbox is the isolation boundary.
- **Create extra-network kit template** writes a kit with `schemaVersion: "3"`.
  `sbx` refuses to combine Docker's v3 OpenCode kits with v1/v2 kits; regenerate
  a template created by an earlier release.
- A newly added kit that requests new permissions, such as network hosts, offers
  **Recreate Sandbox** instead of failing on an approval prompt that `sbx` only
  shows in a terminal.
- The OpenCode update indicator covers the Host CLI and 1.x sandboxes; a 2.x
  sandbox follows Docker's kit.

### Fixed

- The OpenCode tool window no longer fails to open with `window with id="OpenCode"
  is already registered` when another OpenCode plugin is installed. The tool
  window now uses its own id and still shows as **OpenCode**. Its saved position
  resets to the right sidebar once, and a keyboard shortcut assigned to the old
  **OpenCode** tool window action needs to be assigned again.
- On Windows, the Host CLI no longer gives up when the `opencode` launcher exits
  before the server it started has printed its address; the plugin now waits for
  that server's output.
- When the Host CLI cannot start, the panel says why: OpenCode exited with a
  given code before reporting its address, did not report it within 60 seconds,
  or could not be run at all. The recent server output from that attempt is shown
  even with server logs turned off. These failures are no longer reported as
  internal IDE errors.

### Removed

- The in-sandbox OpenCode 2 installer and the **Update OpenCode Sandbox Image**
  action.

### Migration

- A 2.x sandbox that still runs the plugin-installed OpenCode 2 stops with a
  **Recreate Sandbox** action (the launcher asks for `--recreate`). Recreating
  deletes that copy; with **Persist sandbox sessions across Reset** enabled,
  conversations and sandbox logins are kept.
- Existing 1.x sandboxes keep running their current OpenCode until Reset
  Sandbox.

## [2.8.3] - 2026-11-02

### Fixed

- **OpenCode: New Session** starts a new session on CLI 2.2 even while the
  side pane has focus. CLI 2.2 binds `mod+t` to a new side-pane tab there, so
  the action now sends OpenCode's other default `tab.new` chord, `mod+n`, first.

## [2.8.2] - 2026-10-31

### Fixed

- The compact panel's response model label no longer repeats the model on wide
  layouts with CLI 2.2.5. That version renders the response line as separate
  `text-part-meta-item` spans (no ` · ` gaps in the joined text) and omits the
  agent even at wide width.

## [2.8.1] - 2026-10-31

### Fixed

- Chat file links and code references that spell a Windows environment
  placeholder literally (`%LOCALAPPDATA%\Temp\report.md`) open the expanded
  file, and a placeholder can share one path with a percent-encoded segment
  such as `My%20File.md`.

## [2.8.0] - 2026-10-27

### Added

- Opted in to the JetBrains Marketplace error handler: exception and freeze
  reports attributed to this plugin now reach the plugin page's Exceptions and
  Freezes tabs, subject to the IDE's error-reporting consent setting.

## [2.7.6] - 2026-10-25

### Added

- In the compact view, a response's info line shows its agent and model again,
  as in the wide layout, so the model that actually answered stays visible
  (for example, the one an automatic model router picked). OpenCode 2.x omits
  them below 768px. Toggle under **Browser Appearance**.

## [2.7.5] - 2026-10-23

### Fixed

- Clicking the OpenCode tool window icon while the panel is open in an editor now
  returns to that editor instead of opening an empty side panel. Use
  **Move to Tool Window** in the editor toolbar to bring the panel back.

## [2.7.4] - 2026-10-23

### Fixed

- Keep the shared toolbar on the right when the panel is moved into an editor tab,
  matching the tool window title actions.

## [2.7.3] - 2026-10-20

### Fixed

- Support Docker Sandboxes 0.48+ sandbox/template list arrays, updated create and
  diagnostic flags, and non-interactive template removal while retaining older CLI support.
  Fixes [#20](https://github.com/moritzfl/intellij-opencode-web-panel/issues/20).
- Keep standalone launcher inventory parsing compatible with both list shapes,
  extra fields, and pretty printing; reject malformed inventory before creation or removal.

### Added

- Docker Sandboxes compatibility checks against a pinned baseline and the latest
  stable CLI, plus an opt-in live JSON contract check using the plugin's parsers.

## [2.7.2] - 2026-10-08

### Changed

- Refactor configuration, settings, server, and browser internals into explicit,
  acyclic layers enforced by ArchUnit tests.
- Expand live browser and JCEF regression coverage for OpenCode 1.18 and 2.x,
  including OpenCode 2.0.25.
- Replace Python with Node.js for persisted-storage contract checks and enforce
  consistent Kotlin formatting with ktfmt.

### Fixed

- Compatibility checks follow statically imported OpenCode assets and classify
  new origin-owned storage keys, avoiding false failures with OpenCode 2.0.25.

## [2.7.1] - 2026-09-28

### Fixed

- Recover IDE-wide typing when dragging a macOS screenshot thumbnail into chat
  in full screen leaves Swing without window focus.

## [2.7.0] - 2026-09-28

### Added

- Hovering a Home session or search result previews its owning project, session
  title, and full directory path. OpenCode 2's compact titlebar and tabs drawer
  also show the current session path; ambiguous sessions show no preview.

## [2.6.3] - 2026-09-27

### Fixed

- On Linux/Wayland, keyboard and context-menu Paste can read current plain text
  directly through `wl-paste` when installed, avoiding a stale XWayland clipboard.
  Reads run off the UI thread with time and size limits, preserve the original
  destination, and keep images/files on the attachment path. Adapted from
  [@nvandamme](https://github.com/nvandamme)'s [PR #16](https://github.com/moritzfl/intellij-opencode-web-panel/pull/16).
- The Wayland workaround is Linux-only, and disabling clipboard/file-drop
  integration restores native paste. Whitespace-only pastes retain their content
  and undo behavior.

## [2.6.2] - 2026-09-27

### Fixed

- Alt/Ctrl/Cmd-click on an untracked file in Git changes opens that file in the IDE.
- Jump to Source (F4) from either side of a conversation diff selects the source text editor and preserves caret translation to the current file.
- Agent status and automatic permission responses ignore events from other server backends, including session-parent relationships.
- Sandbox consent checks include deep local-kit files and symlink targets. Missing, unreadable, or oversized inputs fail verification instead of producing a partial fingerprint.
- Settings Apply verifies kit contents with cancellable background progress. Allow and Start acknowledges the displayed grants, so changes made while the dialog is open require another confirmation.

### Changed

- Weekly and manually triggered JCEF integration checks cover the latest stable OpenCode 1.x and 2.x releases.

## [2.6.1] - 2026-09-27

### Changed

- OpenCode 2 uses its native stalled-connection recovery instead of a plugin
  patch to the browser's network API. OpenCode 1.18 retains the safeguard.
- File icons and chunk-error detection inspect changed page elements instead of
  repeatedly scanning the whole document. Diff-mode tracking follows its own dropdown.

### Fixed

- File-tree clicks keep native preview and folder expansion. Alt/Ctrl/Cmd-click
  on files still opens them in the IDE.
- OpenCode 2 Markdown file links open in the IDE, including keyboard activation.
  Slash-prefixed file links are recognized correctly.
- Alt/Ctrl/Cmd-click on the Changes preview header opens the selected IDE diff.

## [2.6.0] - 2026-09-26

### Added

- Monorepos can set **OpenCode working directory** to a folder inside the
  mounted repository. OpenCode starts there; the sandbox, kits, and persisted
  sessions stay on the repository root. Changing it restarts OpenCode without
  recreating the VM or deleting conversations.
- Extra-mount host paths accept a leading `${NAME}` or `${NAME:-fallback}`
  from the host environment, expanded literally. For example,
  `${GRADLE_USER_HOME:-~/.gradle}` can share each developer's Gradle
  configuration read-only. The mounted directory is readable in the sandbox;
  keep writable guest caches separate.
- During startup and restart, the waiting view names the current step and
  streams recent command output. Elapsed time belongs to the current attempt.
  A quiet step offers log and cancel guidance. Recent activity is kept even
  when file logging is off.

### Changed

- `opencode-sbx.sh` follows the OpenCode CLI. No arguments opens the TUI in
  the same sandbox, including while the IDE server is running. Flags and
  subcommands pass through (`--continue`, `run`, `auth login`). Use `--web`
  for the published server and `acp` for ACP. `--sbx-directory` selects
  another project sandbox; `--sbx-help` is launcher help. The older `--cli`,
  `--acp`, and `--oc-args` forms still work. Setup stays off OpenCode's
  stdout, and piped stdin is preserved.
- The foreign-session warning treats folders in the same Git worktree as one
  project, including a sandbox working directory that is not the mount root.
  A linked worktree stays distinct. Windows guest paths are translated to
  host paths first.

### Fixed

- On Windows, sandbox commands use the guest spelling of the working
  directory, and guest scripts are passed so quotes survive `sbx` argument
  conversion. Install, upgrade, serve, and extra-mount linking no longer
  fail for that reason.
- sbx 0.45+ keeps `daemon start` in the foreground. The plugin and launcher
  pass `--detach`, so a startup timeout does not kill a daemon that just
  became healthy. An older CLI that rejects `--detach` still uses the
  previous command.
- When Docker Sandboxes cannot start the VM, the failure says the mount step
  never ran. A locked task bundle and a timeout while a stopped VM is
  starting are called out, with a pointer to `sbx daemon status`.
- Home project path previews still appear when the home page also lists
  session rows.
- File and code links also resolve against the IDE project directory, so a
  reference outside the OpenCode directory can still open.
- Code navigation recognizes schema files (`.xsd`, `.xsl`, `.xslt`, `.wsdl`)
  and a bare filename with a known extension.
- A Windows path written as `/C:/...` opens in the IDE.
- Pasting into chat reads bounded plain text before HTML or RTF. The IDE
  Paste shortcut and the browser context-menu Paste use the same path.

## [2.5.0] - 2026-09-23

### Security

- Sandbox names from a spec are validated; a crafted name could make the
  launcher's `--recreate` delete files outside the plugin data directory.
- Creating a sandbox requires a trusted project, and a spec that grants
  access beyond the project (outside mounts, shared config, kits) must be
  allowed once per distinct set of grants.

### Changed

- Starting never recreates the sandbox. Differences that need a new VM stop
  the start with a **Recreate Sandbox** action; Apply asks before recreating.
- The spec is parsed strictly in the plugin and the launcher; Apply keeps
  comments and unknown keys.
- Mounts can be read-only. Missing mount paths are skipped.
- A project without `opencode-sbx.yaml` runs the Host CLI; hidden legacy
  application sandbox defaults no longer apply.
- An existing sbx network policy counts as consent.

### Fixed

- A leftover guest serve is stopped before a new one starts.
- Another project's sandbox that mounts this directory is no longer treated as
  foreign; adopted sandboxes no longer get their kits re-added.
- Apply previews port changes for projects without a spec, ignores sandbox
  fields in Host mode, reports removed mounts, and no longer writes the
  previous directory's settings into a new directory.
- stderr notices no longer break `sbx ls` parsing; Stop cancels running sbx
  commands; starts from Settings no longer wait for the dialog to close.
- A new sandbox port is published before the old one is removed; a taken
  fixed port fails fast.
- The launcher links mounts, shares config and reuses VMs like the plugin,
  works under Git Bash path conversion, and keeps the password out of argv.
- Loopback MCP URLs from `opencode.jsonc` and `config.json` are rewritten.
- Restart works when the tool window was never opened.

## [2.4.1] - 2026-09-23

### Changed

- Foreign-session warning keeps the red border around the panel and no longer
  outlines the conversation tab.

## [2.4.0] - 2026-09-23

### Added

- Optional IDE warning when a selected conversation belongs to a different directory
  than this project's OpenCode workspace. Off by default. Does not block opening
  the conversation. While that conversation is open, its tab and the panel border
  are outlined in red.

### Fixed

- Basic auth accepts loopback aliases (`localhost`, `::1`, `127.0.0.1`) on the
  same port, so a Chromium challenge that uses a different loopback name than the
  bound server still receives the panel password.

## [2.3.0] - 2026-09-22

### Added

- Move the live OpenCode panel between the tool window and an editor tab without
  reloading or losing an unsent draft. Editor tabs support moving between splits
  and windows, retain the panel controls, and return the panel to the tool window
  when closed. Chat actions and notifications follow the current placement.
  Thanks to [@herrlegno](https://github.com/herrlegno) for the shared-browser
  proposal and transfer tests in [#14](https://github.com/moritzfl/intellij-opencode-web-panel/pull/14).
- **Move OpenCode Panel** action in Find Action and Keymap, with a user-assignable
  shortcut for switching between the tool window and editor.

### Fixed

- OpenCode 2.x Home uses the full available width when **Lock to compact view**
  is enabled, including in wide editor tabs.
- Password and Host CLI upgrade command copy buttons briefly show a checkmark
  after copying, matching the LLM Subscription Usage plugin.

## [2.2.0] - 2026-09-21

### Added

- Per-project OpenCode 1.x / 2.x selection for Docker Sandboxes, with automatic
  2.x installation, version validation, and streamed download progress. Switching
  versions keeps the VM; new 2.x sandboxes persist the binary until Reset Sandbox.
- Optional same-major OpenCode update indicator in the tool-window title and gear
  menu. Click to upgrade a sandbox or copy the Host CLI upgrade command.
- Project-level sandbox setup checks for installation and model-catalog network access.

### Changed

- Share-host-config no longer copies host `auth.json` into the sandbox. Set up
  provider access with `sbx secret` or by signing in inside OpenCode. Accounts
  already copied into persisted sandbox data remain there.

### Fixed

- Sandbox OpenCode 2.x upgrade passes `--method curl`. Persist extra-mounts make
  `$HOME/.opencode` a symlink, so CLI 2.x cannot detect the curl install and
  fails with "Pass --method".
- Detect CLI 2.0.8+ through `/api/info`, with `/api/status` fallback for older 2.x
  versions. Standalone health checks reject SPA HTML responses.
- Preserve shared MCP configuration schemas when rewriting loopback URLs, including
  disabled servers, timeouts, and OAuth settings.
- Recognize read-only workspace entries without unnecessarily recreating sandboxes.
- Preserve ACP's initial JSON-RPC request and keep provisioning output off stdout.

## [2.1.0] - 2026-09-16

### Added

- Dual-stack OpenCode **1.18** and **CLI 2.x**. Start and health checks accept both
  (`GET /api/health` and `GET /api/status`). The JVM event reader, session status,
  messages, continue, diffs, and permission list/reply follow whichever wire is
  live. Project settings show a `1.18` / `2.x` label. IDE question notifications
  stay 1.18-only (CLI 2.x forms are not mapped). Stop no longer POSTs
  `/global/dispose` against CLI 2.x. Failed chunk recovery also matches `/_assets/`.

- Panel conveniences on the CLI 2.x SPA: chat file drop, home path hover,
  open-in-IDE from edit/write/review, and Alt/Ctrl/Cmd+Click diffs (chat tools,
  last-turn changes, and Git/Branch Changes). On the Files tab, that modifier-click
  opens the file instead of a diff.

### Changed

- The tool window always boots at Home instead of a restored session URL.
  Stale OpenCode 2 session tabs from another project's auto-port origin are dropped
  so the panel does not show "This session cannot be found".

### Fixed

- Host CLI start recognizes CLI 2.x's `server listening on` banner. 2.0.6 only
  matched `opencode server listening on`, so a 2.x process waited 60s then was killed.

## [2.0.6] - 2026-09-15

### Fixed

- Stopping a Docker Sandbox now SIGKILLs leftover OpenCode serve processes, including bun/node wrappers.
- Cancelling sandbox start is reported as cancelled instead of an unhealthy server.
- Server log tails no longer show a garbled first line when the 64KiB window starts mid-character.

## [2.0.5] - 2026-09-14

### Fixed

- Default project settings no longer write `.idea/opencode-web-panel-project.xml`.

## [2.0.4] - 2026-09-13

### Fixed

- Jump to Source (F4) from a conversation diff now opens the original file at the matching line.

## [2.0.3] - 2026-09-12

### Changed

- Web localStorage restore no longer seeds tabs, layout, or other session
  state into isolated per-project servers. Only settings, theme, language,
  and model preferences are mirrored, and they are shared across backends.

## [2.0.2] - 2026-09-12

### Fixed

- Chat code navigation matches incomplete subpaths and class names more often
  (`src/Foo` → `Foo.kt`, `com.example.Foo` uses package folders, `Foo.Bar` /
  `Foo.Companion` fall back to the outer file). Member clicks prefer the
  definition over an earlier call, including Java methods and Kotlin properties.
- Grep/glob output, stack traces, and `File "…", line N` now resolve (trailing
  `:` headers and `(Foo.kt:12)` wrappers).
- Edit, write, apply-patch, and turn "Changed files" headers show an open-file
  icon. Clicking it opens the file (then jumps to the first changed line when
  a tool part is known). Accordion expand is suppressed only on the icon.
  Alt/Ctrl/Cmd+Click still opens the IDE diff.

## [2.0.1] - 2026-09-11

### Fixed

- Clicking a file, class, or method in chat now opens it when OpenCode reported a
  sandbox path that differs from the host (extra mounts, persist data, Windows
  `/c/Users/...` binds). `Type.method` and `Type#method` open the type and jump
  to the member instead of being treated as filenames.
- Opening the tool-window gear menu no longer freezes the IDE for many seconds
  on Windows. New Session no longer `realpath`s the project directory on the UI
  thread; canonical path lookups are cached.

## [2.0.0] - 2026-09-10

### Added

- Optional Docker Sandboxes (`sbx`) runtime. One sandbox per project directory;
  native Host CLI remains the default and is also one `opencode serve` per
  project. Project `opencode-sbx/opencode-sbx.yaml` is the source of truth
  (runtime, port, mounts, kits, including flow-style `kits: […]`). Apply writes
  `./opencode-sbx/opencode-sbx.sh` so a teammate can run `--web`, `--cli`, or
  `--acp` without the IDE (Git Bash on Windows; no `.cmd` wrapper). The launcher
  never invents a server password. Provider keys stay on the host. Host OpenCode
  config can be mounted read-only (`opencode.json` / `opencode.jsonc`).
  `protectSandboxFiles` overlays `opencode-sbx/` and other local kit directories
  read-only. Sessions persist across Reset in a plugin data directory (Windows
  in-guest path `/c/Users/...`). Ownership is the persisted sandbox id. Apply
  previews live vs restart vs recreate: port remap and kit append stay on the
  running VM; memory/CPU/protect/persist apply at Reset; a runtime or directory
  switch keeps the old VM. The tool-window strip shows start/restart stage,
  elapsed time, Cancel, View log, and recovery (including sandbox upgrade).
  Invalid YAML fails closed.

- Session tab path previews appear after 250ms instead of OpenCode's 2s delay
  (the popover timer only; other page timers keep their delay). Home project
  rows get the same path overlay so duplicate names stay distinguishable.
  Disable under Browser Appearance if an OpenCode update clashes with the overlay.

### Changed

- Changing the OpenCode directory always loads that directory's
  `opencode-sbx.yaml` when it exists. Project YAML is the source of truth;
  there is no Keep-current prompt that would overwrite it on Apply.

### Fixed

- Opening a chat file or code reference no longer surfaces a JetBrains Next Edit
  classloader `ClassCastException` as an OpenCode Web Panel error.
- A failed lazy `new-session-*.js` chunk import no longer leaves OpenCode's error
  page stuck until a manual reload (1.13.5 recovered other chunks; Solid's error
  boundary swallowed this one).
- Unanswered basic-auth challenges are cancelled so Chromium does not show a
  login dialog. Without a restorable session, boot on OpenCode Home rather than
  the empty id-less session shell.
- Restarting (including sandbox Upgrade OpenCode) keeps the tool-window strip
  with Cancel, View log, elapsed time, and the last CLI line. Stage text no
  longer draws over the buttons on a narrow panel.
- Sandbox `opencode upgrade` streams into the server log and strip instead of
  buffering until exit.
- JCEF Basic auth keeps the last origin/password after stop so a parked page
  does not 401 into Chromium's login dialog.

## [1.13.9] - 2026-09-04

### Fixed

- Dropping a fresh screenshot from the macOS screenshot overlay into chat no longer freezes
  typing across the IDE. The drop already went through the Swing transfer path; the focus
  restore afterwards used to be a no-op on the still-focused browser component, leaving the
  JCEF IME peer half-detached. Focus now takes a real round trip through the tool-window
  panel before returning to the browser, and CEF-native drags are forwarded to the Swing
  handler so the same restore always runs.

## [1.13.8] - 2026-09-03

### Fixed

- Restart OpenCode Server no longer freezes the IDE. Stopping the JVM event stream used to
  call `HttpURLConnection.disconnect()` on the UI thread, which blocked on the live SSE read.
  Disconnect now runs in the background. A new panel also no longer waits 20s on a stuck
  document-start bootstrap before loading the page.

## [1.13.7] - 2026-09-03

### Fixed

- Renderer-silence recovery no longer fights Restart. The watchdog still reloads a dead page
  and recreates a stuck panel, but it will not loop a broken JCEF stack, flood the embedded
  browser with per-frame heartbeats, or treat a hidden or still-loading page as stalled.
  Restart OpenCode Server and Retry remain the way out of a hung “Opening the OpenCode page…”
  overlay. Busy-turn stall timeouts apply even when the agent-status badge is off, and chat
  text/file drops still reach the page when the acknowledgement channel is missing.
- Renderer recovery no longer lets a healthy sibling panel reset a dead panel's recreate
  budget, or leave a renderer that died while hidden frozen after the tool window is shown.
  Restart still replaces JCEF after a failed attempt. Chat text no longer wedges when the
  acknowledgement channel is missing. A pending permission no longer shortens the busy-turn
  stall timeout, and re-enabling the agent badge restores the current icon.

## [1.13.6] - 2026-09-03

### Fixed

- A stuck or silently dead embedded page no longer needs an IDE restart. The panel watches a
  page-side heartbeat and reloads the page when the renderer goes silent without an error;
  a persistent stall recreates the panel, and the Retry card is the final fallback.
  Hidden panels are paused so a background project window does not get recovered spuriously.
  (Settings → Tools → OpenCode Web Panel: "Reload the panel when its renderer goes silent".)
- Recreating the panel (Restart OpenCode Server, renderer crash) no longer empties the tool
  window on Windows when out-of-process JCEF refuses the new browser or its page callbacks.
  The new panel is built before the old one is dropped, a failed attempt keeps the current
  panel or offers a Retry card, and a panel whose IDE callbacks are missing is recreated once.

## [1.13.5] - 2026-09-03

### Fixed

- Reload the panel once when a lazy-loaded OpenCode chunk fails to fetch, instead of leaving
  OpenCode's error boundary on screen until a manual restart.

## [1.13.4] - 2026-09-02

### Fixed

- Restart OpenCode Server also recreates the embedded browser, so a stuck or crashed panel can recover.
- Opening the panel no longer fails when JCEF reports no document yet (`RemoteBrowser.hasDocument` NPE).

## [1.13.3] - 2026-08-30

### Added

- Cycle Agent Reverse (Ctrl+Shift+., Cmd+Shift+. on macOS) selects the previous OpenCode agent.

## [1.13.2] - 2026-08-28

### Fixed

- On Windows, permission and question prompts no longer leave leftover pixels after they
  appear or dismiss.

## [1.13.1] - 2026-08-28

### Fixed

- Auto-Accept Permissions now covers nested subagent sessions, including prompts that arrive
  as soon as a child session is created.

## [1.13.0] - 2026-08-27

### Removed

- "Open the most recent conversation on startup". The panel binds the project directory
  and leaves the conversation to OpenCode.

### Fixed

- The panel no longer logs an error on Windows when it opens after being closed.

## [1.12.1] - 2026-08-26

### Fixed

- The stopped state is a centered empty card with one Start button. The status strip no longer
  repeats Start.

## [1.12.0] - 2026-08-26

### Added

- Gear menu: New Session, Project Directory, and Keyboard Shortcuts.
- A stopped-state card with a Start button instead of a blank panel.

### Fixed

- Pasting or dropping a screenshot into chat no longer locks typing in the rest of the IDE.

## [1.11.1] - 2026-08-24

### Changed

- Choose Model also accepts Ctrl+Shift+# (Cmd+Shift+# on macOS), so German layouts can type the
  same apostrophe chord OpenCode shows in the tooltip.

## [1.11.0] - 2026-08-24

### Changed

- New Session in the panel also accepts Ctrl+N (Cmd+N on macOS), matching OpenCode's current v2 default.
- Close Tab (Ctrl+Alt+W, Cmd+Option+W on macOS) closes the current OpenCode conversation or
  file tab. Remap it under Keymap if you want a different chord; Cmd+W still hides the panel.

### Fixed

- Turning off file drop and paste into chat discards any queued IDE-to-chat text instead of
  sending it the next time the setting is turned back on.

## [1.10.9] - 2026-08-23

### Fixed

- Dropping files into chat no longer locks typing in the rest of the IDE.

## [1.10.8] - 2026-08-21

### Changed

- Chat diffs also open on Ctrl+Click (Cmd+Click on macOS), not only Alt+Click. Alt is the
  Windows menu-bar mnemonic and often never reaches the embedded page.

### Fixed

- Chat file references that put the line outside the code span (`Main.kt`:L42, `Foo.java` (L10))
  open at that line. `Class.method()` opens the type when the workspace match is unique.
- Leaving the embedded page no longer keeps a stale mouse cursor on the rest of the IDE.

## [1.10.7] - 2026-08-20

### Fixed

- The embedded panel no longer flickers on Windows after session or permission UI
  changes. Repaint recovery now re-rasters the page instead of resizing the host.
- Alt+Click on a chat edit or patch opens that tool's change, not the whole turn's snapshot.
- File references in chat with a line location (`Main.kt:42`, `Foo.java:L10-20`,
  `file.ts#L12-L18`, `file.go(12,3)`) open in the IDE when the workspace match is unique.
- Stack-trace paths in bash and tool output open the matching file.
- On Windows, attaching a file from the panel no longer opens the file dialog behind the IDE.
  The IDE file chooser is used instead of Chromium's.

## [1.10.6] - 2026-08-18

### Changed

- First-open session restore now uses one JVM navigation instead of a page-script
  `location.assign` retry loop.
- Compact layout and IDE theme share a single `matchMedia` wrapper.
- Root-relative chat links are opened in the IDE only when the last path segment
  looks like a file, so unknown SPA routes are not intercepted.

## [1.10.5] - 2026-08-18

### Fixed

- After a fresh IDE start, sending a follow-up no longer fails with
  "Failed to send prompt / Unable to retrieve session" when the IDE project path and
  OpenCode's stored session directory differ (symlinks, `/var` vs `/private/var`).
- Provider API calls from the embedded server can use the IDE HTTP Proxy (manual,
  auto-detect, or PAC), inherited environment variables, or no proxy (#11).
- The “Opening the OpenCode page…” strip no longer flashes again after the page is
  already visible, and a server restart no longer leaves it stuck on top of a
  loaded page.
- Stopping or restarting the server opens the same conversation again instead of
  injecting a most-recent-session navigation.
- Inline code path references now use the same best-guess file resolution as
  markdown file links.

## [1.10.4] - 2026-08-16

### Fixed

- The embedded page now waits for its startup safeguards before opening, retries every stalled
  full-page navigation, and no longer loses a newer startup conversation lookup.
- The connection watchdog now also recovers when a connection stalls before response headers,
  cleans up cancelled streams, and never modifies pages outside the local OpenCode server.
- Stopping the server while it is starting no longer replaces the stopped panel with an error.

### Changed

- The opt-in JCEF checks now exercise protected page assets, document-start origin isolation, and
  stalled event-stream recovery; failures can no longer be reported as skipped tests.
- Manual installation now points to the current Marketplace versions instead of an older GitHub release.

## [1.10.3] - 2026-08-16

### Fixed

- The plugin again passes JetBrains’ Marketplace checks for current IDE builds.

## [1.10.2] - 2026-08-16

### Fixed

- Opening a second project window no longer stays on “Opening the OpenCode page…”. A hung first
  load is retried instead of waiting forever.
- The panel no longer cancels a load that is still in progress. A too-short retry was leaving
  the first window stuck on the opening status as well.
- The panel now opens the OpenCode page immediately instead of waiting for the conversation list.
  A slow or paginated listing no longer leaves the tool window blank after the server is already running.
- If the page never finishes loading, the panel retries on its own instead of staying empty until a manual reload.
- The connection watchdog is installed before the OpenCode web app starts, so a dead connection can
  reconnect instead of blocking the next message until the page is refreshed.
- The status strip now stays visible with “Opening the OpenCode page…” until the page actually
  appears, so a running server no longer looks like a blank panel.
- When the server fails to start, every open panel shows the error page — not only the window
  that triggered the start.
- A warning appears if this OpenCode version would hide permission requests from the IDE.

## [1.10.1] - 2026-08-13

### Fixed

- Stopping the OpenCode server and starting it again no longer leaves the panel blank on Windows.
  The stopped state now hides the page with a native placeholder instead of parking Chromium on
  `about:blank`, and a later start waits for the previous process to finish exiting before binding
  a new one.

## [1.10.0] - 2026-08-12

### Added

- A **Stop OpenCode Server** action is available in the tool-window gear menu.
  Health checks will not bring it back; **Start**, **Restart**, Reload, or opening the panel starts it again.

## [1.9.9] - 2026-08-09

### Fixed

- The **Auto-Accept Permissions** menu item is now enabled as soon as a conversation is open. It previously stayed greyed out on the first menu open and only became clickable when the menu was opened a second time.

## [1.9.8] - 2026-08-06

### Added

- The panel menu now has a non-persistent **Auto-Accept Permissions** toggle for the displayed conversation and its subagent children. Each conversation keeps its own in-memory toggle state, and explicit deny rules still apply.

## [1.9.7] - 2026-07-30

### Fixed

- The panel now reconnects on its own when its connection to OpenCode goes quiet. Sleeping the machine or switching network could leave the connection open but dead, and the panel had no way to notice: it kept showing the conversation as it was, ignored anything that happened afterwards, and refused to send the next message until the page was reloaded. This was most common on Windows and after longer breaks.
- Answering a permission request from an IDE notification now clears the request in the panel. When the connection had died in the meantime, the answer still reached OpenCode but the panel never heard about it and left the request on screen.
- Waking the machine from sleep reconnects the panel immediately instead of after a short delay.

## [1.9.6] - 2026-07-29

### Fixed

- Saving settings now reports secure-storage failures instead of restarting OpenCode with credentials that were not saved.
- OpenCode shortcuts on macOS no longer inherit duplicate Control-key variants from the default keymap.
- Explicitly stopping the server can no longer leave the panel stuck in a restarting state when a health check finishes at the same time.
- Agent completion sounds survive temporary event-stream reconnects while still discarding stale state after a server restart.
- Diff navigation prefers exact paths, rejects ambiguous filename-only matches, and respects case-sensitive filesystems.
- File navigation checks every exact location before guessing, handles Windows path case consistently, and ignores stale results from older clicks.
- The startup project seed no longer loses its one-shot conversation target when the page's session pointer cannot be saved early.
- Response notifications are dismissed when their conversation becomes visible through in-panel navigation.

## [1.9.5] - 2026-07-28

### Changed

- The project-specific settings page under Tools is now called "OpenCode Web Panel (Project)", so it is no longer listed with the same name as the main settings page right above it.

### Fixed

- File references in chat now open in the IDE even when the path contains spaces or non-ASCII characters (umlauts, accents). OpenCode escapes those characters in links, and the panel previously failed to find the file, so only plain ASCII paths worked reliably.
- Relative references written with a leading slash (`/src/Main.kt`) or as `file:src/Main.kt` now open as well, and stray spaces around a link no longer prevent it from opening.
- Incomplete references are now resolved as best as possible: a reference to `src/Main.kt` (or just `Main.kt`) opens the matching file even when it actually lives deeper in the project, and a reference that repeats folders the panel is already inside still works. Exact matches always win; build output, `node_modules` and version-control folders are skipped.
- The panel opens the most recent conversation again when that conversation changed outside the panel — for example after another window, another OpenCode client, or the automatic continuation of an interrupted session worked on it. The embedded web app restored its own last-viewed conversation instead, overriding the one the IDE had selected.
- The settings page no longer shows a scrollbar on a tab whose content fits. Both tabs were sized to the longer one, so "OpenCode Server Setup" scrolled even with empty space below it.

## [1.9.4] - 2026-07-27

### Fixed

- Automatic continuation of interrupted sessions works again for conversations started in the panel. The recovery path was reading a message store the embedded OpenCode web app never writes to, so it always saw an empty history and never continued a turn cut off by a restart or suspend.

## [1.9.3] - 2026-07-21

### Fixed

- Saved OpenCode UI state (open tabs, layout, home sidebar) no longer breaks when the local OpenCode server comes back on a different port — for example after an IDE restart with automatic port selection.
- The "agent finished" notification sound no longer plays on IDE startup for conversations that were already idle, and no longer fires twice for the same finished turn.

## [1.9.2] - 2026-07-20

### Changed

- The tool window is now labeled "OpenCode" instead of "OpenCode Web Panel".

### Fixed

- Right after starting the IDE, the automatic continuation of interrupted sessions could mistake a message you had just sent for a conversation cut off by the previous shutdown and inject a spurious "Continue" into it — leading to unexpected notification sounds and extra responses shortly after startup. Messages sent after the current start are now left alone.

## [1.9.1] - 2026-07-19

### Added

- OpenCode notification sounds (agent finished, permission required, errors) now play from the IDE using the sound choices configured in OpenCode's own settings. The embedded browser previously stayed silent for these cues.
- New "Reset OpenCode Web State" option in the tool window's gear menu clears the embedded OpenCode web app's locally stored state and reloads the panel — a one-click recovery if the panel ever gets stuck in a bad state, for example after an OpenCode update.
- New "Open Browser DevTools" option in the gear menu opens Chromium's built-in developer tools (console, network, elements) for the embedded page — useful for diagnosing problems with the panel. If DevTools asks you to sign in, a notification provides the username and a one-click copy of the server password.

### Changed

- The panel is now more careful with OpenCode's own stored browser data: data in an unrecognized format (e.g. from a newer OpenCode version) is left untouched instead of being rewritten, automatic notification-toast handling is bounded, and internal panel errors can no longer interfere with the web app's storage.
- The context menu's "View Page Source" entry has been removed — it never worked in the embedded browser. Use the gear menu's "Open Browser DevTools" for page inspection instead.

### Fixed

- The text caret in the chat input no longer intermittently disappears (typing kept working but the cursor position was invisible, e.g. after switching back to the IDE window or when OpenCode changed pages).

## [1.9.0] - 2026-07-18

### Added

- OpenCode's New Session, Home/sidebar, model, agent, thinking-effort, file-attachment, and stop shortcuts now work inside the panel and can be remapped under the IDE's Keymap settings.
- Pressing Esc while the panel is focused now closes OpenCode popups or stops the running response; remove the shortcut from "OpenCode: Cancel or Stop" in the Keymap to restore the IDE's Esc-to-editor behavior instead.

### Changed

- Panel zoom shortcuts can now be remapped. Cut, copy, paste, select all, undo, and redo follow the active IDE keymap on Windows and Linux; macOS keeps the standard system chords.

### Fixed

- Project selection no longer repeatedly expands or reorders an existing project while the panel starts, and malformed saved project state now repairs itself.
- More OpenCode interface preferences survive browser-profile or server-port changes, including tab history and review-panel state.
- File and code links recover their pointer cursor if OpenCode replaces page styles, and browser enhancements are active immediately after a page loads.
- Slow startup lookups and agent-status refreshes can no longer overwrite a newer project, server, or explicitly opened conversation.
- Files prepared for drag-and-drop are discarded if the panel navigates before preparation finishes, rather than being delivered to the newer page.
- Event-driven status, notifications, and refreshes now recognize macOS path aliases, symlinks, Windows path case, and UNC shares as the same project.
- IDE actions that add file references or selected text now wait for confirmation from OpenCode's real prompt before removing queued input; unavailable prompts and open dialogs no longer lose it silently.
- Generic selected text is inserted through OpenCode's paste path, while file references and attachments use its drop path.
- Diff loading now distinguishes a real empty diff from a server or response failure and reports the latter clearly.
- The OpenCode event connection now recovers within roughly 45 seconds after missed heartbeats instead of remaining silently stalled for up to ten minutes.
- Session-error notifications now display messages from OpenCode's current structured error format.
- Most-recent-session lookup follows paginated results, so heavily used projects do not miss an older conversation with newer activity.
- File and code navigation now acts only on OpenCode's Markdown and review surfaces, so future application routes, unknown link schemes, fenced code, and inline URLs retain their native behavior.
- Interrupted-session recovery now retries transient listing/message failures, stops when the project, server, or setting changes, and reports rejected continuation requests instead of silently treating them as successful.
- System notifications now expire when their server stops or notifications are disabled, and queued events from an older server instance can no longer appear after a restart.
- Browser repaint recovery can no longer leave the embedded panel one pixel too large when navigation or overlapping refreshes interrupt a resize nudge.
- Improved server health detection, session-list paging, and text-cursor behavior in the embedded panel.
- Preparing pasted images and dropped files now runs in the background, keeping the IDE responsive for large or slow files.
- Pending permission and question notifications are reconciled after event-stream reconnects, restoring missed requests and dismissing requests already answered elsewhere.
- Windows drive and network file links now open in the IDE, and editor selections beginning with a file reference are pasted intact instead of being mistaken for one file path.
- Retried IDE-to-chat inputs ignore late acknowledgements from older attempts, and rapid file/image drops retain their submission order.
- Session-error notifications now keep the actual error detail alongside the conversation title, including across server lifecycle changes.
- The tool-window badge no longer lets a delayed server snapshot overwrite a newer idle or attention state.
- Malformed nested project state in OpenCode's browser storage is now repaired instead of being rewritten ineffectively on every retry.
- Permission and question notifications now preserve event order, so an already answered request cannot appear after its reply event.

## [1.8.0] - 2026-07-17

### Added

- A setting to show or hide OpenCode's floating website/help button in the panel (default: hide). Turn it off if an OpenCode update needs that control visible again.

### Fixed

- The "suppress project-switch prompts" option now works in every language: the permission/question notification toast is recognized by its structure and icons instead of English/German label texts.

### Changed

- Compact layout now relies only on the browser media-query breakpoint OpenCode already uses, without extra CSS class overrides that tracked Tailwind class names.
- The website-button hide rule matches more durable signals (opencode.ai link + icon button / fixed chrome) instead of English labels and fixed position utility classes.
- Smoother chat streaming: the panel's page tweaks now stay idle while OpenCode updates the conversation, instead of re-scanning the page on every change.

## [1.7.1] - 2026-07-16

### Fixed

- The panel no longer crashes on IntelliJ IDEA 2026.2 with `NoClassDefFoundError: JBCefBrowser`. JetBrains moved the embedded browser (JCEF) into a separate **Web Browser (JCEF)** plugin; the panel now declares that dependency so the browser classes load again.

### Changed

- Minimum supported IDE version is now **2025.3** (was 2025.2), because the JCEF module dependency is only available from 2025.3.1 onward.

## [1.7.0] - 2026-07-16

### Added

- A **Reload** button in the panel's title bar and gear menu that refreshes the OpenCode web UI without restarting the server, so you can recover from a stuck or glitchy page without interrupting running sessions. Unlike **Restart Server**, it only reloads the panel you triggered it from.
- A warning now explains when the installed OpenCode version is too old for the panel, including the minimum version required (**OpenCode 1.18.0** or newer).

### Changed

- OpenCode's floating "open the website" button (the circled question mark pinned to the bottom-right corner) is now hidden inside the panel, where it only overlapped the message box and linked out to the website. The hide rule is re-applied if OpenCode's SPA replaces the page head, so the button no longer reappears after navigation.

### Fixed

- Fixed frequent "Failed to send prompt / Unable to retrieve session" errors with OpenCode 1.18. The panel was opening on a route that crashes OpenCode 1.18's web UI on load, which left it unable to send messages; the panel now opens on the route OpenCode 1.18 expects and reliably lands on your most recent conversation.
- When "Open the most recent conversation on startup" is enabled, the panel boots on that conversation's 1.18 session URL and navigates to it even if the shared browser profile had restored a different session first.
- Clicking a subagent or task card in chat now opens that session. OpenCode 1.18 links these as `/server/.../session/...` routes; the panel was treating those as local file paths and blocking navigation.
- "Show in OpenCode" on IDE notifications opens the 1.18 session route and no longer force-reloads the panel when you are already viewing that session.
- Sidebar, home, and other in-app SPA links that are not real files are no longer intercepted as IDE file opens.
- The IDE now reliably refreshes its files and version-control view after OpenCode edits, patches, or commits — including after a commit, which previously often left the Changes/Local Changes view stale until a manual refresh. Updates are debounced, so a burst of edits in one turn no longer triggers repeated refreshes.
- This refresh no longer depends on the "Show agent status on the tool window icon" setting; it now works even with that badge turned off.

## [1.6.6] - 2026-07-15

### Fixed

- Clicking the file name in OpenCode's redesigned review panel (desktop layout, when "Lock to compact view" is off) now opens that file in the IDE. The classic compact review panel already had an open-in-IDE control; the redesigned panel did not.

## [1.6.5] - 2026-07-14

### Fixed

- With several IDE projects open, a panel could show another project's OpenCode workspace, because the embedded OpenCode restored its own last-used project from the shared browser profile. Each panel now opens directly on its configured project directory instead of the server home.
- With OpenCode's "New layout and designs" enabled, the panel could stay on the wrong project after OpenCode rewrote the address to its directoryless form. The panel now detects this and re-opens the configured project.
- After a manual restart of the OpenCode server, every open project's panel reliably returns to its own project.

### Note

- If a project keeps opening under its **old path after you renamed its folder on disk**, that is a server-side OpenCode bug ([anomalyco/opencode#35240](https://github.com/anomalyco/opencode/issues/35240)) — OpenCode keeps serving the old project location to every client, so no IDE plugin can correct it. Until it is fixed upstream, repoint the project in OpenCode's own database while no OpenCode instance is running.

## [1.6.4] - 2026-07-13

### Fixed

- Permission and question notifications can no longer reappear after they were already answered: OpenCode events are now processed strictly in order.
- "Automatically continue interrupted conversations" no longer sends prompts to subagent child sessions, and it now finds a still-active conversation even when many subagent sessions were created after it.
- A server restart that was superseded by another stop or restart can no longer briefly launch an extra server process — on Windows this could leave an orphaned server behind.
- The embedded panel now reliably stays on OpenCode: pages reached through redirects, forms, or scripts open in the system browser just like clicked links (controlled by the same setting), and IDE file-open links are only accepted while the panel is showing OpenCode itself.
- Dragging or pasting very large clipboard content into chat no longer risks freezing the IDE: text, images, and files are size-checked before they are processed. A malformed server emitting an endless event line can no longer exhaust memory either.
- Changing the OpenCode project directory of one project no longer restarts the shared server for every open project; only the changed project's panel reloads.
- The agent-status badge no longer misses busy/attention changes that happened exactly while it was refreshing after a reconnect.
- snake_case code references in chat are now clickable for IDE navigation; previously this never worked.
- The settings page no longer stacks duplicate handlers when it is reopened (for example, "Generate" no longer produces two passwords per click), and the show-password toggle is reachable with the keyboard again.

### Changed

- Server log files now rotate once they reach 50 MB, and OpenCode's server output no longer fills the IDE's own log file.
- Plugin settings no longer roam through Settings Sync, since they contain machine-specific paths and local browser state. The per-project OpenCode directory stays shareable with your team as before.

## [1.6.3] - 2026-07-10

### Fixed

- On Windows, browser Basic auth and the graceful server dispose step no longer depend on the launcher process still being alive. After OpenCode's launcher exits (normal there), the panel keeps authenticating and can still ask the server to dispose before force-killing descendants.
- Stopping the OpenCode server no longer freezes the IDE UI for several seconds: dispose and process kill run off the EDT, restarts wait for the previous stop before rebinding, and IDE shutdown still waits with a bound so the process is not orphaned.
- Server URLs advertised in process logs are accepted only for loopback hosts, so auth traffic is never sent to a non-local address.
- Event-stream blocks and REST response bodies are size-capped so a runaway stream or huge diff/list cannot exhaust heap; oversized SSE blocks trigger a reconnect instead.

## [1.6.2] - 2026-07-10

### Fixed

- Before terminating the bundled OpenCode server — on IDE shutdown or when a server-affecting setting changes — the plugin now asks the server to dispose its resources via its global dispose endpoint, giving OpenCode a chance to shut down cleanly instead of only being force-terminated. If the graceful request fails, the process is stopped as before.

## [1.6.1] - 2026-07-09

### Fixed

- Alt+Click now opens the diff for OpenCode's "Patch" (apply_patch) tool as well — previously only chat edits, writes, and "Changed files" rows responded. Opening these diffs is also fixed on Windows: patches with CRLF line endings no longer add stray blank lines, and file paths that differ only by separator or case now match, so diffs open the same on Windows and macOS.

## [1.6.0] - 2026-07-08

### Added

- Alt+Click a diff in a conversation to open it in the IDE's native diff viewer — works on file edits in the chat, rows in the "Changed files" turn summary, and changes-list entries. Alt is reserved for this, so a plain click still opens the file in the editor. Can be turned off with the new "Open diffs in the IDE on Alt+Click" setting.

### Changed

- Agent permission requests are now answered through OpenCode's current permission-reply endpoint instead of the deprecated one it replaced, keeping the IDE-side Allow / Always Allow / Deny actions working against current and future OpenCode releases.

## [1.5.1] - 2026-07-07

### Fixed

- Fixed blank or partially painted areas in the embedded OpenCode page after navigating between conversations and when a permission or question section appears. The off-screen Chromium renderer now gets the extra nudge it needs to redraw after the SPA changes routes, and permission/question prompts trigger the same recovery from the IDE-side event stream, since they render without a route change the previous fix could not see. The backing-surface reallocation that clears frame-buffer mismatches now also survives past one EDT cycle so CEF actually observes the resize.

## [1.5.0] - 2026-07-05

### Added

- "Open the most recent conversation on startup" now really does open the most recent conversation. Instead of picking up whatever session happened to be last shown in the panel, the plugin asks the OpenCode server which conversation was updated most recently — even if the new messages came from another IDE window, the terminal, or an OpenCode agent — and navigates there after a restart.
- Hovering anything the panel opens in the IDE — local file links, changed-file buttons, and code references in chat — now shows the hand cursor, in the page and on the mirrored panel cursor, so clickable IDE targets are recognizable before you click.

### Changed

- The agent-status badge and system notifications are now driven by a single IDE-side connection to the OpenCode event stream instead of scripts injected into every embedded page. The badge stays correct while a page is loading or after a browser crash, notifications appear even when the panel shows an error page, toggling either setting no longer reloads the panel, and the plugin no longer competes with the embedded pages for Chromium's six-connections-per-host budget.
- System notifications are now suppressed while the OpenCode tool window is visible and the IDE window is focused (previously: while the embedded page itself had focus), and bringing the notified session into view dismisses them.

### Fixed

- Fixed blank or partially painted areas in the embedded OpenCode page after navigating between conversations. The off-screen Chromium renderer now gets the extra nudge it needs to redraw after the SPA changes routes.
- The panel now mirrors the web page's mouse cursor like a regular browser: text shows the I-beam, links and buttons show the hand, and resize handles show resize arrows that no longer get stuck, because JCEF's off-screen rendering does not propagate Chromium's cursor changes itself. Can be disabled via the new "Mirror the web page mouse cursor" setting.

## [1.4.11] - 2026-07-03

### Added

- IDE notifications now dismiss themselves when they become obsolete: permission and question notifications close as soon as the request is answered in the OpenCode UI (or from any other client), and "Show in OpenCode" notifications close when the session starts working again or when you interact with an OpenCode page that is showing that session.

### Fixed

- Sessions survive laptop sleep: a failed health check is now confirmed with slower retries before the server is restarted, so a machine that is still busy waking up no longer triggers a spurious restart that kills running sessions.
- Conversations interrupted by system sleep now continue automatically: a turn that lost its provider connection while the machine slept is recognized after wake (started before the sleep, error-settled after the resume) and receives a continuation prompt.
- After a wake-time server restart, the interrupted-session recovery window now spans the sleep gap instead of only the last five minutes, so turns crashed by a long sleep are resumed too.

## [1.4.10] - 2026-07-03

### Fixed

- Session restore can never navigate the panel to another project's session: the remembered session is only used when its own directory matches the panel's project.

## [1.4.9] - 2026-07-03

### Fixed

- The panel no longer navigates away from a conversation you opened: the startup script that restores the most recent session could previously yank the browser back to the remembered session right after a manual navigation.
- Restoring the most recent conversation now works on Windows when the stored project key uses backslashes or a drive-letter root.
- Automatic continuation of interrupted conversations now runs once per server process instead of on every page load, so reloading the panel during a running turn no longer queues spurious "Continue" prompts.
- Interrupted conversations are now detected after a real crash: a hard kill mid-turn leaves the unanswered user prompt as the session's last message, which was previously not recognized.
- Recovery checks now parse server responses structurally instead of with text heuristics, so messages containing code snippets or nested error objects can no longer be misclassified.
- Stopping or restarting the OpenCode server now also works after the launcher process has exited (the normal case on Windows), instead of orphaning the server and causing port conflicts.
- The project file refresh after an agent turn runs asynchronously, avoiding UI freezes in large projects.
- "Add to OpenCode Chat" stays available in the project view and editor tab menus while text is selected in the editor; it only yields to "Add Selection to OpenCode Chat" inside the editor popup itself.
- Startup health checks are paced again while waiting for the server, and the repeated launcher-exited warning on Windows is now logged only once per start.

## [1.4.8] - 2026-07-02

### Added

- "Add to OpenCode Chat" now also appears in the editor context menu when no text is selected, complementing "Add Selection to OpenCode Chat" which shows when a selection exists.

## [1.4.7] - 2026-07-02

### Fixed

- The Show in OpenCode notification action now skips browser navigation when the conversation route is already open, avoiding unnecessary screen refreshes.

## [1.4.6] - 2026-07-02

### Fixed

- Starting OpenCode on Windows no longer treats short-lived launcher processes as a failed server when the authenticated health endpoint is reachable, and the startup wait now consistently uses the full 60-second window.

## [1.4.5] - 2026-07-02

### Fixed

- VCS refresh after agent turn no longer triggers a threading assertion error on non-EDT threads; the refresh now runs entirely on the event dispatch thread.

## [1.4.4] - 2026-07-02

### Added

- Automatically continue interrupted conversations after server recovery: sessions updated within the last 5 minutes with a crashed assistant turn (missing completion time or unsettled tools) receive a continuation prompt. User-initiated stops are not resumed. Own safeguard toggle in settings.
- Refresh project files and VCS change detection when the OpenCode agent finishes a turn, so file modifications and commits appear in the project view and changelists without a manual refresh.

### Removed

- "Hide browser until the OpenCode project page is ready" setting and its associated browser-hiding logic. The lifecycle status panel and faster project-page injection make this workaround unnecessary.

### Changed

- Renamed the "OpenCode Notifications" settings group to "OpenCode Event Handling".

## [1.4.3] - 2026-07-02

### Added

- "Always Allow" action on OpenCode permission notifications, granting the permission permanently alongside the existing "Allow" (once) and "Deny" actions.

## [1.4.2] - 2026-07-02

### Fixed

- The Add Selection to OpenCode Chat context-menu action now sends the selected code lines instead of adding the entire file, combining the file reference and the snippet into a single chat input.

## [1.4.1] - 2026-07-02

### Fixed

- Panels no longer stall with endlessly loading model and session selectors when several project windows are open: the plugin's event bridges now share a single event-stream connection per IDE instead of exhausting the browser's per-host connection limit.
- The Add to OpenCode Chat context-menu icon renders at the normal menu size instead of oversized.

## [1.4.0] - 2026-07-02

### Added

- Context-menu actions to add project files or the current editor selection to the OpenCode chat, using the same references as drag-and-drop; queued input is delivered once the panel finishes loading.
- Allow and Deny actions on OpenCode permission notifications, answering the agent without switching to the panel (own safeguard toggle).
- Agent status on the tool window icon: a live indicator while the agent works and a warning overlay while it awaits input, scoped to the panel's project (own safeguard toggle).
- The settings server status shows the OpenCode version reported by the running server.
- The startup error panel detects fixed-port conflicts and offers a one-click switch to automatic port selection.
- Browser-style keyboard zoom inside the panel (Cmd/Ctrl with plus, minus, and zero).

## [1.3.0] - 2026-07-01

### Added

- Tool-window title-bar controls for zooming the panel and restarting the OpenCode server, with a gear menu that also offers reset zoom, view server log, and settings.
- Native startup error panel with recent server output and direct Retry, Open Settings, and View Full Log actions, replacing the previous static error page.
- Confirmation prompt before manually restarting a running OpenCode server, since a restart interrupts OpenCode work in all open projects.

### Changed

- Zoom changes apply to the live page immediately instead of reloading the panel and losing the chat draft and scroll position.
- Starting the server during the failure backoff window now waits and starts automatically instead of failing immediately.

### Fixed

- Panels reload automatically after the shared server recovers from a crash or is restarted from another project window, instead of staying blank.
- Applying server-affecting settings restarts the server and reloads open panels instead of leaving them on a stopped server.
- Connection errors and browser renderer crashes now trigger immediate recovery instead of showing a stale error page until the next periodic health check.
- Opening a panel while the server is already running no longer flashes a brief "Starting" status in every open panel.
- Compact layout enforcement could silently skip its CSS depending on injection timing, and now also covers OpenCode views that use the inverse desktop media query.
- Mirrored OpenCode web-session state follows current OpenCode storage keys (tab state, app settings) and caps oversized entries instead of discarding the whole snapshot.
- OpenCode idle notifications follow the current OpenCode event format without duplicating notifications on servers that emit both old and new events.
- The configured project now opens even when the initial page load is very slow, and panel scripts never run against pages outside the embedded OpenCode app.

## [1.2.7] - 2026-06-27

### Fixed

- Pasting a screenshot or other image from the clipboard now attaches it to chat instead of doing nothing.
- Dropping an image from another app now attaches it to chat when it cannot be added as a project file reference.
- Keep the existing OpenCode server password when the system keychain is briefly unavailable, instead of replacing it and breaking authentication.
- Avoid a short UI freeze when applying settings while the saved password is read from secure storage.
- Handle file names with unusual characters more reliably when dragging or pasting files into chat.

## [1.2.6] - 2026-06-24

### Changed

- Group settings by related behavior and indent dependent controls to make option relationships clearer.

### Fixed

- Restarting the OpenCode server from settings now starts it again and reloads the tool window.

## [1.2.5] - 2026-06-23

### Fixed

- Resolve Qodana inspection findings in the Kotlin sources changed for the release.

## [1.2.4] - 2026-06-23

### Fixed

- Avoid stale OpenCode authentication prompts after stopping or restarting the embedded server.
- Route OpenCode notifications to the IDE window for the matching open project, and suppress notifications when the project is not open.

## [1.2.3] - 2026-06-23

### Fixed

- Use IntelliJ's public application lifecycle listener for the shutdown guard that avoids late JCEF network access warnings.

## [1.2.2] - 2026-06-23

### Fixed

- Improve OpenCode binary auto-detection on Windows by preferring runnable command shims such as `opencode.cmd`.
- Reduce startup flicker while the embedded OpenCode UI navigates to the current project, with a setting to disable the startup hiding behavior.
- Avoid JCEF browser disposal work during IDE shutdown to prevent late network access warnings.

## [1.2.1] - 2026-06-21

### Fixed

- The changes panel “Open file” action now opens changed files in the IDE instead of only switching tabs inside the embedded OpenCode web app.

## [1.2.0] - 2026-06-21

### Changed

- Dragging files from the active OpenCode project into chat now uses OpenCode's `@relative/path` file-reference behavior, making repository files easier to mention in prompts.
- Pasting copied project files into chat now uses the same `@relative/path` file-reference behavior.
- Dropped files can still be attached when OpenCode treats the drop as a file attachment.
- OpenCode notification actions now say “Show in OpenCode” to better describe that they bring the related item into view.

### Fixed

- Undo and redo shortcuts now work in the embedded OpenCode editor when the browser has focus.

## [1.1.0] - 2026-06-21

### Added

- Show the actual running OpenCode server URL in settings, which makes auto-selected ports visible.
- Persist OpenCode server logs to disk and automatically prune old log files.
- Add a setting to enable or disable writing server logs to disk; logging is enabled by default.
- Add clear start/restart markers to server log files so separate OpenCode runs are easier to distinguish.

### Changed

- Place the server log viewer directly under the server log setting.
- Show an error when no server log file exists instead of silently falling back to temporary in-memory output.

## [1.0.1] - 2026-06-21

### Fixed

- Wait for IntelliJ MCP server readiness without declaring an MCP plugin dependency.
- Remove plugin verifier warnings from MCP integration and tool-window registration.
- Show click-to-navigate as a first-class setting independent of local file-link handling.

## [1.0.0] - 2026-06-20

### Added

- Embedded OpenCode web app in a right-side JetBrains IDE tool window.
- Shared local OpenCode server startup with loopback binding, automatic port selection, and Password Safe-backed authentication.
- Project-coupled startup that opens the current IDE project and can restore its most recent OpenCode conversation.
- Persistence for selected OpenCode web-session settings across embedded sessions and dynamic ports.
- IDE-native local file-link opening, clickable code-reference navigation, and limited file drag-and-drop into chat.
- Configurable browser-side safeguards for injected UI behaviors, compact layout, project-switch prompt suppression, and system notifications.
- IntelliJ notification bridge for OpenCode browser notifications.

[Unreleased]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.17.1...HEAD
[2.17.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.17.0...2.17.1
[2.17.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.16.3...2.17.0
[2.16.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.16.2...2.16.3
[2.16.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.16.1...2.16.2
[2.16.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.16.0...2.16.1
[2.16.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.15.0...2.16.0
[2.15.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.14.1...2.15.0
[2.14.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.14.0...2.14.1
[2.14.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.13.0...2.14.0
[2.13.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.12.0...2.13.0
[2.12.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.11.0...2.12.0
[2.11.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.10.0...2.11.0
[2.10.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.9.1...2.10.0
[2.9.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.9.0...2.9.1
[2.9.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.8.3...2.9.0
[2.8.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.8.2...2.8.3
[2.8.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.8.1...2.8.2
[2.8.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.8.0...2.8.1
[2.8.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.7.6...2.8.0
[2.7.6]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.7.5...2.7.6
[2.7.5]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.7.4...2.7.5
[2.7.4]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.7.3...2.7.4
[2.7.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.7.2...2.7.3
[2.7.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.7.1...2.7.2
[2.7.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.7.0...2.7.1
[2.7.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.6.3...2.7.0
[2.6.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.6.2...2.6.3
[2.6.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.6.1...2.6.2
[2.6.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.6.0...2.6.1
[2.6.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.5.0...2.6.0
[2.5.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.4.1...2.5.0
[2.4.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.4.0...2.4.1
[2.4.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.3.0...2.4.0
[2.3.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.2.0...2.3.0
[2.2.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.1.0...2.2.0
[2.1.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.0.6...2.1.0
[2.0.6]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.0.5...2.0.6
[2.0.5]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.0.4...2.0.5
[2.0.4]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.0.3...2.0.4
[2.0.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.0.2...2.0.3
[2.0.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.0.1...2.0.2
[2.0.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/2.0.0...2.0.1
[2.0.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.13.9...2.0.0
[1.13.9]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.13.8...1.13.9
[1.13.8]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.13.7...1.13.8
[1.13.7]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.13.6...1.13.7
[1.13.6]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.13.5...1.13.6
[1.13.5]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.13.4...1.13.5
[1.13.4]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.13.3...1.13.4
[1.13.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.13.2...1.13.3
[1.13.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.13.1...1.13.2
[1.13.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.13.0...1.13.1
[1.13.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.12.1...1.13.0
[1.12.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.12.0...1.12.1
[1.12.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.11.1...1.12.0
[1.11.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.11.0...1.11.1
[1.11.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.10.6...1.11.0
[1.10.6]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.10.5...1.10.6
[1.10.5]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.10.4...1.10.5
[1.10.4]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.10.3...1.10.4
[1.10.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.10.2...1.10.3
[1.10.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.10.1...1.10.2
[1.10.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.10.0...1.10.1
[1.10.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.9.9...1.10.0
[1.9.9]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.9.8...1.9.9
[1.9.8]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.9.7...1.9.8
[1.9.7]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.9.6...1.9.7
[1.9.6]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.9.5...1.9.6
[1.9.5]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.9.4...1.9.5
[1.9.4]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.9.3...1.9.4
[1.9.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.9.2...1.9.3
[1.9.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.9.1...1.9.2
[1.9.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.9.0...1.9.1
[1.9.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.8.0...1.9.0
[1.8.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.7.1...1.8.0
[1.7.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.7.0...1.7.1
[1.7.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.6.6...1.7.0
[1.6.6]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.6.5...1.6.6
[1.6.5]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.6.4...1.6.5
[1.6.4]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.6.3...1.6.4
[1.6.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.6.2...1.6.3
[1.6.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.6.1...1.6.2
[1.6.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.6.0...1.6.1
[1.6.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.5.1...1.6.0
[1.5.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.5.0...1.5.1
[1.5.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.11...1.5.0
[1.4.11]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.10...1.4.11
[1.4.10]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.9...1.4.10
[1.4.9]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.8...1.4.9
[1.4.8]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.7...1.4.8
[1.4.7]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.6...1.4.7
[1.4.6]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.5...1.4.6
[1.4.5]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.4...1.4.5
[1.4.4]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.3...1.4.4
[1.4.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.2...1.4.3
[1.4.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.1...1.4.2
[1.4.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.4.0...1.4.1
[1.4.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.3.0...1.4.0
[1.3.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.2.7...1.3.0
[1.2.7]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.2.6...1.2.7
[1.2.6]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.2.5...1.2.6
[1.2.5]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.2.4...1.2.5
[1.2.4]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.2.3...1.2.4
[1.2.3]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.2.2...1.2.3
[1.2.2]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.2.1...1.2.2
[1.2.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.2.0...1.2.1
[1.2.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.1.0...1.2.0
[1.1.0]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.0.1...1.1.0
[1.0.1]: https://github.com/moritzfl/intellij-opencode-web-panel/compare/1.0.0...1.0.1
[1.0.0]: https://github.com/moritzfl/intellij-opencode-web-panel/commits/1.0.0
