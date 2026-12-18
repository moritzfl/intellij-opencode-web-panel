# OpenCode Web Panel

<table align="center">
  <tr>
    <td align="center">
      <a href="https://plugins.jetbrains.com/plugin/32384">
        <img src="src/main/resources/META-INF/pluginIcon.svg" alt="OpenCode Web Panel on JetBrains Marketplace" width="96" />
      </a>
      <br />
      <strong><a href="https://plugins.jetbrains.com/plugin/32384">OpenCode Web Panel on JetBrains Marketplace</a></strong>
      <br />
      Embed OpenCode inside JetBrains IDEs.
      <br />
      <br />
      <a href="https://plugins.jetbrains.com/plugin/32384">
        <img src="https://img.shields.io/jetbrains/plugin/v/32384" alt="JetBrains Marketplace version" />
      </a>
      <a href="https://plugins.jetbrains.com/plugin/32384">
        <img src="https://img.shields.io/jetbrains/plugin/d/32384" alt="JetBrains Marketplace downloads" />
      </a>
      <a href="https://plugins.jetbrains.com/plugin/32384">
        <img src="https://img.shields.io/jetbrains/plugin/r/rating/32384" alt="JetBrains Marketplace rating" />
      </a>
    </td>
  </tr>
</table>

![OpenCode Web Panel running inside a JetBrains IDE](docs/opencode-web-panel.png)

<!-- Plugin description -->

OpenCode Web Panel brings the official OpenCode web UI into JetBrains IDEs. Use it in a right-side tool window or move the live panel into an editor tab. It stays focused on the project you are working on and adds small IDE conveniences on top of the normal OpenCode experience. Host CLI and Docker Sandbox work with **OpenCode 1.x (1.18+)** and **CLI 2.x**; sandboxes use Docker's published OpenCode kits.

> **Frontend compatibility:** Solid (through **2.5.1**) and Rune (**2.6+**) are both supported. Rune includes query-based navigation, timeline and Review diffs (working tree, branch, and last turn), file/code/external links, paste and file drops, persisted keybind remapping with Rune's chord grammar (IDE-dispatched shortcuts pause after Settings until panel reload), namespaced settings and Auto-Accept, native session-tab previews, response-model labels for unique plain-text responses, promotional-tip suppression, cursor mirroring, and chunk recovery. Solid-only stylesheet/DOM safeguards (the compact-layout patch, floating website button, and project-switch toast suppression) are not injected on Rune; its native canvas layout and permission UI stay intact. Home-row hover previews are not currently targeted. Review scope tracking follows selections in the current page; a persisted Rune scope is not guessed after reload. Real-browser gates cover both frontends; the headful JCEF integration lane currently covers Solid.

> **Note:** This is an unofficial community plugin for OpenCode and is not affiliated with OpenCode.

### Why use it

- **OpenCode where you code** - Use OpenCode beside your editor instead of switching to the terminal, desktop app, or standalone web app.
- **Official web UI** - The embedded panel loads OpenCode's own web app, so the core experience stays familiar.
- **Project-aware sessions** - OpenCode starts on the directory configured for the current IDE project.
- **Shared Service** - On supported OpenCode 2 installations, Host CLI projects use the same background service as Desktop and the TUI by default.
- **Optional Docker Sandboxes** - Run OpenCode inside a per-project Docker Sandbox (`sbx`) instead of on the host.
- **IDE file navigation** - Click local file links and code references from chat to open them in the IDE.
- **Chat file drop and paste** - Drag or paste project files into chat as `@relative/path` references, or attach dropped files.
- **Send code to chat** - Add files or the current selection to the OpenCode chat from the editor and project view context menus.
- **External links stay outside** - HTTP links open in your system browser instead of taking over the panel.
- **IDE notifications** - OpenCode browser notifications can appear as JetBrains IDE notifications, including Allow/Deny actions for agent permission requests.
- **Agent status at a glance** - The tool window icon shows when the agent is working or waiting for your input.
- **Optional workspace warning** - Opt in to an IDE warning when a selected conversation belongs to a different directory than this project.
- **Tool window or editor tab** - Move the same live panel between hosts without reloading or losing an unsent draft. Zoom, restart, and other controls are available in both.
- **Recovery built in** - Failed or crashed servers surface a clear error panel with recent logs, retry, and settings shortcuts, and the panel recovers automatically where possible.
- **Configurable safeguards** - Browser-side convenience features can be disabled if an OpenCode update conflicts with them.

<!-- Plugin description end -->

## Requirements

- A JetBrains IDE compatible with this plugin.
- Host runtime (the default): the standalone **OpenCode 1.x CLI (1.18+)** or **CLI 2.x**, or **OpenCode Desktop 2.2.0+**, which bundles the CLI. Production Desktop 1.18/1.19 needs a separate CLI installation.
- The plugin auto-detects common CLI and Desktop installations. For other locations, configure **Custom path** in the plugin settings; Desktop-only installations do not need an `opencode` command on `PATH`.
- Optional: Docker Sandboxes (`sbx` 0.51.0 or later) and a Docker account when **Runtime** is set to Docker Sandbox.

## Installation

- Install from the IDE plugin marketplace:

  <kbd>Settings/Preferences</kbd> > <kbd>Plugins</kbd> > <kbd>Marketplace</kbd> > <kbd>Search "OpenCode Web Panel"</kbd> > <kbd>Install</kbd>

- Install from JetBrains Marketplace:

  Visit [OpenCode Web Panel on JetBrains Marketplace](https://plugins.jetbrains.com/plugin/32384) and install the plugin.

- Install manually:

  Download the [latest version from JetBrains Marketplace](https://plugins.jetbrains.com/plugin/32384/versions), then install it with <kbd>Settings/Preferences</kbd> > <kbd>Plugins</kbd> > <kbd>Settings</kbd> > <kbd>Install Plugin from Disk...</kbd>

## Getting Started

1. Install the OpenCode CLI or OpenCode Desktop 2.2.0 or later.
2. Open a project in your JetBrains IDE.
3. Click the **OpenCode** tool window on the right sidebar.
4. Start using OpenCode in the embedded panel.

The panel authenticates the embedded web UI automatically and opens the configured project directory.

### Choose how Host CLI projects run

Under **Settings → Tools → OpenCode Web Panel → Server → Host CLI**, choose a mode
for all host projects. Projects set to **Docker Sandbox** keep their own server.

- **Automatic** (default) selects Shared Service for OpenCode 2.x from **2.0.17**. Older installations, a disabled service or an incompatible registered service use Dedicated Server. The plugin checks the selected executable in the background. If it cannot identify a compatible installation or service, it uses Dedicated Server.
- **Dedicated Server** (OpenCode 1.18+ and 2.x) runs a separate `opencode serve` process per OpenCode directory. Choose it for process isolation or to control the executable, port, password and proxy in the IDE.
- **Shared Service** (OpenCode 2.x from **2.0.17**) connects to the [local background service](https://opencode.ai/docs/troubleshooting#check-the-background-service). OpenCode must have the service enabled.

Opening the panel starts the shared service if needed, even after a reboot.
If Desktop, the TUI or another panel already started it, the panel connects to it.
To start it yourself, clear **Start the shared service automatically when opening the panel**
under **Server → Host CLI**. The panel then offers **Start OpenCode Service** when the service is absent.
Connection or pairing errors stay visible; the panel does not replace a running service.

Each OpenCode directory keeps its own browser tabs and drafts. The panel uses its configured
directory for new conversations, project configuration, IDE notifications and
status. OpenCode Home can still open sessions from other projects. The separate
browser origins do not restrict access to the shared service.

**Disconnect** detaches the workspace. **Connect** attaches it again.
**Reconnect** checks the connection and reloads the panel. **Reload OpenCode Page**
refreshes just the web UI. Closing a project or the IDE leaves
the service and other clients running. The panel reconnects after an external
restart. OpenCode manages the service's port, credentials, proxy, logs and
updates. The panel does not automatically continue interrupted turns on it.

## Panel Controls

The tool window title bar and editor toolbar offer quick controls (also available in their gear menus on narrow panels):

- **Zoom out / Zoom in** - Scale the embedded OpenCode UI in 10% steps without reloading. Cmd/Ctrl with <kbd>+</kbd>, <kbd>-</kbd>, and <kbd>0</kbd> work inside the panel too.
- **Reload OpenCode Page** - Reload the embedded UI while connected. The server stays running.
- **Move to Editor / Move to Tool Window** - Move the live panel without reloading. The current session, draft, and browser state stay intact.
- **Start OpenCode Server** / **Restart OpenCode Server** - Start a stopped server or restart the running server and recreate the embedded browser. Shared Service offers **Connect** / **Reconnect** instead.
- The gear menu also offers **Reset Zoom**, **Project Settings…** and **OpenCode Web Panel Settings**. **Keyboard Shortcuts…** opens the IDE keymap filtered to OpenCode actions. **View Server Log** opens this project's dedicated or sandbox server log in the editor.

### Auto-Accept Permissions

**Auto-Accept Permissions** is in the panel gear menu and has a shortcut
(<kbd>Cmd+Option+Shift+S</kbd> / <kbd>Ctrl+Alt+Shift+S</kbd>, remappable under
**Keymap → OpenCode**).

On OpenCode 2 the toggle and shortcut run OpenCode's native command. The
check mark updates immediately. If OpenCode ignores the command, it returns
to the saved setting. OpenCode stores this choice
with the panel's browser origin; a new server port may require enabling it
again. IntelliJ can still notify you about requests awaiting a manual
decision.

With **Shared Service**, the IDE enables **Auto-Accept for OpenCode Project**
only on OpenCode 2.0.28+ in a conversation verified to belong to the panel's
directory and a non-global project. The setting covers all folders and
worktrees with that OpenCode project ID. **Global Auto-Accept in OpenCode
itself can approve requests from other projects on the service**, including
requests from other clients. Earlier OpenCode 2 versions only have the global
toggle.

On OpenCode 1.x the toggle applies to the open conversation and its
subagents until the panel is closed or replaced.

### OpenCode 2 Navigation Shortcuts

OpenCode 2 commands are also available as IDE actions on the panel, each
remappable under **Keymap → OpenCode**. They only fire while the panel has
focus, so they leave the same chords alone in editors and other tool windows.

| Action | macOS | Windows / Linux |
| --- | --- | --- |
| Toggle Review Panel | <kbd>Cmd+Option+H</kbd> | <kbd>Ctrl+Alt+H</kbd> |
| Jump to Message | <kbd>Cmd+Option+I</kbd> | <kbd>Ctrl+Alt+I</kbd> |
| Search Sessions | <kbd>Cmd+Option+1</kbd> | <kbd>Ctrl+Alt+1</kbd> |
| Open File | <kbd>Cmd+Option+2</kbd> | <kbd>Ctrl+Alt+2</kbd> |
| Open Settings | <kbd>Cmd+Option+,</kbd> | <kbd>Ctrl+Alt+,</kbd> |

You can assign shortcuts to these additional OpenCode 2 actions under
**Settings → Keymap → OpenCode**. They have no default IDE shortcuts.

- **Chat:** Focus Chat Input, Find in Current Session, Toggle Shell Mode,
  Previous Message, Next Message.
- **Navigation:** Previous Session, Next Session, Close Session Tab, Archive
  or Restore Session, Go Back, Go Forward.
- **Commands and projects:** Command Palette, Choose MCP Servers, Select Project.
- **New sessions:** Select Worktree, Cycle New Session Location, Choose Branch.
  Available choices depend on the project and the selected location.

These actions use the commands available in the running OpenCode 2 web app
and are disabled on OpenCode 1.x.

### OpenCode in the Editor

Choose **Move to Editor** from the panel title bar or gear menu. The editor tab can move between splits and IDE windows like other tabs; each project keeps one live OpenCode panel. Closing the tab returns that panel to the tool window without stopping the server. Choose **Move to Tool Window** to return and show it immediately.

Closing a project window leaves its dedicated or sandbox server running until you stop it
or exit the IDE. Reopening the project can reuse it. With Shared Service, closing the
project releases its connection and leaves the background service running.

Use **Find Action → Move OpenCode Panel** to toggle between the two hosts. To assign a keyboard shortcut, open **Settings/Preferences → Keymap** and search for **Move OpenCode Panel**. No shortcut is assigned by default.

While the panel is in an editor, clicking the OpenCode tool window icon returns to that editor instead of opening the side panel; use **Move to Tool Window** in the editor toolbar to bring the panel back. Chat context actions and **Show in OpenCode** notifications activate the current host.

### Context Menu Actions

- **Add to OpenCode Chat** (project view, editor tabs) - Insert `@path` references for the selected project files into the chat.
- **Add Selection to OpenCode Chat** (editor) - Insert the file reference plus the selected lines as a code snippet.

Both actions activate the panel wherever it is currently placed and deliver the input once OpenCode has finished loading. They follow the **Drop and paste files into chat** setting.

## Settings

Open <kbd>Settings/Preferences</kbd> > <kbd>Tools</kbd> > <kbd>OpenCode Web Panel</kbd>. It has three tabs; the settings of the open project are one level below, under **This Project**.

### Server

- **Host CLI**: choose **Automatic** (default), **Dedicated Server** or **Shared Service** for all host projects.
- **OpenCode Executable**: **Auto detect** or a **Custom path**. Auto detect prefers the standalone CLI, then looks for Desktop's bundled `opencode-cli` on Windows, macOS and Linux. The setting shows the executable a start would use and its version, or what is wrong.
  - Desktop detection covers Windows per-user and system installs, macOS `/Applications` and `~/Applications`, Linux `/opt/OpenCode`, and Desktop's versioned user cache. For Linux AppImages or a custom install location, open Desktop once to populate that cache, or select its `opencode-cli` executable manually. On macOS, a custom `OpenCode.app` path also works.
  - The panel uses that binary to start Dedicated Server or a missing Shared Service. Update a bundled CLI by updating Desktop.
- **Authentication**: edit, generate, show, or copy the dedicated and sandbox server password stored in IntelliJ Password Safe. **Generate** fills the field; **Apply** saves it. Leaving the field blank keeps the saved password. Shared Service pairs automatically and keeps the client token in memory.
- **HTTP Proxy**: how Dedicated Server reaches the network: the IDE HTTP Proxy, environment variables, or no proxy.
- **Startup and Logs**: wait briefly for the IntelliJ MCP server before starting OpenCode; write server logs to disk; opt in to writing a separate navigation log. **Copy … log path** copies the current project's file path, or the log folder if no file path is available. **Reveal in Finder** on macOS, **Reveal in File Explorer** on Windows, or **Reveal in File Manager** on Linux selects the log or opens the nearest existing folder.
- **Updates**: an optional lightning-bolt action indicates a newer same-major OpenCode release for Dedicated Server or Docker Sandbox. Click it to upgrade a sandbox or view a copyable Host CLI upgrade command. For a 2.x sandbox it also checks Docker's OpenCode image and offers **Reset Sandbox** when that image is newer.
- Changing the password, an executable, or the proxy restarts affected dedicated or sandbox servers that are running or starting; Apply asks first. A stopped server uses the new settings at its next start.

### Panel

Most of these options change OpenCode's page in the panel. If one clashes with an OpenCode update, turn it off: the page reloads without it. **Restore panel defaults** resets just this tab.

- **Appearance**: zoom; use the full available width for chat, composer, and Home in OpenCode 2, or keep the compact (mobile) layout at any width in OpenCode 1. OpenCode 2 keeps its responsive tabs, sidebar, and review panel; turn the option off to restore OpenCode's own content width. Other options show agent and model on narrow responses, hide OpenCode's floating website button, hide promotional tips for Browse, Voice, and other tools (on by default, preserves saved tip history and normal notifications), show path previews faster, match OpenCode's color scheme to the IDE theme, and show the page's mouse cursors.
- **Navigation and Input**: open file links in the IDE, optionally also file, class, and code references in chat; open diffs in the IDE with Ctrl/Cmd+Click or Alt+Click, including grouped edit/write/patch rows in classic and New Solid timelines; open web links in the system browser; drop and paste files into chat, using `@relative/path` for project files.
- **Notifications and Status**: show OpenCode notifications in the IDE, optionally with Allow and Deny buttons on permission requests; show agent status on the tool window icon; hide prompts to switch to another session or project; warn when a conversation belongs to another folder or workspace (off by default).
  The optional warning adds a red border to the panel, including when a conversation moves while open. It compares the conversation's directory with the configured OpenCode working directory. Folders in the same Git worktree count as one workspace; linked worktrees are separate. Outside Git, the folders must match.
- **Recovery**: continue interrupted conversations after a restart (Dedicated Server and Docker Sandbox); reconnect after sleep or a network change (OpenCode 1.x); reload the page when part of it fails to load; reload the panel when the embedded browser stops responding.

### Navigation diagnostics

1. To capture misses, enable **Log navigation misses locally** under **Server → Startup and Logs**. It is off by default. The last 100 entries (up to 4 MiB) are saved as JSON Lines under `opencode-web-panel/navigation/` in the IDE log directory and survive IDE restarts. Each entry includes the missed link or code reference, both absolute project paths, OS, runtime, and running OpenCode version if known. Use **Copy navigation log path** or the adjacent reveal button to find the file. **Clear Log** deletes it.
2. Use **Add Public Project Repository** if the Git repository where navigation failed is public. The link gives the maintainer a checkout to try reproducing the miss. The plugin checks the project's Git `origin` on GitHub.com or GitLab.com without using Git credentials, then adds the link to the selected entry only if verified public. Logging itself makes no requests.
3. Click **Run Analysis** to start a new conversation on the running project server with only file and text search tools allowed. The plugin re-reads the selected entry from the log file. Your configured model receives that entry, including the public project repository if you added it, with your home directory shortened to `~` in both project paths. It does not receive the rest of the log. OpenCode saves the conversation, and search results may contain paths and matching source lines. For OpenCode 1.x before 1.19.6, set `"share": "disabled"` in OpenCode config before running analysis.
4. Copy the report from the OpenCode conversation and review it before sharing. Choose **Private Email Contact** to send it privately, or **Open Public GitHub Issue** to paste it into a public issue on the plugin's repository. The plugin never prefills, emails, or posts the report for you.

### Docker Sandboxes

- **sbx Executable**: **Auto detect** or a **Custom path**, with the version found. Docker Sandboxes need **sbx 0.51.0** or later.
- **Sign-In**: sign in once with `sbx login` in a terminal.
- **Network Policy**: **Check Network Policy** repeats the live check, for example after starting Docker. If no policy exists, **Set Up Default Network Policy…** offers Docker's balanced default. A failed check does not count as a missing policy.

### This Project

Settings for the open project, stored with it. Apply asks before it recreates the sandbox, restarts or starts OpenCode, or gives the sandbox new access; other changes apply without a prompt.

- **OpenCode directory**: **Auto detect** opens the IDE project root; **Custom directory** points OpenCode at another directory, such as a monorepo root or a subproject.
- **Runtime**: Host CLI or Docker Sandbox, stored in `opencode-sbx/opencode-sbx.yaml` (source of truth; the panel hydrates from it). Choosing Docker Sandbox shows whether this computer has a recent enough `sbx` and a network policy. Apply also writes `opencode-sbx/opencode-sbx.sh`: run it with no arguments for the TUI, `--web` for the published browser server, or `acp` for ACP stdio, without the plugin. On Windows, run the `.sh` from Git Bash.
- **Server** shows the saved runtime and its status. Apply or revert project edits before using the server controls or checking sandbox setup. Shared Service offers **Connect** / **Reconnect**. Dedicated and sandbox servers offer **Start OpenCode Server** / **Restart OpenCode Server**, log controls and automatic or fixed ports. Dedicated Server binds that loopback port; Docker Sandbox republishes VM port 4096 to it without recreating the sandbox. Sandboxes also offer **Upgrade OpenCode** and **Reset Sandbox…**.
- During startup, **Cancel** stays at the top of the panel alongside **View Log** for dedicated and sandbox servers. The panel explains the current step and shows elapsed time and recent activity, even with file logging disabled. Image downloads and kit installation can take several minutes.

#### Docker Sandbox

- For monorepos, keep the project directory on the repository root and set **Working directory** to a relative subdirectory, for example `workingDirectory: ./app` in the project YAML. The whole repository stays mounted; OpenCode starts in that subdirectory. Changing it restarts OpenCode without recreating the sandbox or deleting its conversations. The foreign-session warning maps Windows sandbox paths back to the host and treats folders in one Git worktree as the same project; a separate linked worktree stays distinct.
- **Share your OpenCode config with the sandbox (read-only)** mounts the host config directory, including JSON/JSONC, skills, agents, commands, and plugins. The sandbox can read any credentials embedded in those files, but cannot change them. Host `auth.json` and the host credential database are not shared. Sandbox sessions and browser preferences remain separate.
- Provider authentication is independent of IntelliJ: use Docker's `sbx secret` for API keys or sign in separately through OpenCode inside the sandbox. The plugin and standalone launcher never copy host OpenCode credentials or run an OAuth proxy. See [Sandbox credentials and standalone use](#sandbox-credentials-and-standalone-use).
- **Check Sandbox Setup** checks guest access to `models.opencode.ai` (model catalog). It uses saved settings and an owned, running VM. A healthy local server does not prove provider authentication or other outbound connections work.
- **OpenCode version** is stored per project as `openCodeVersion: 1.x` or `2.x` (default `1.x`). Both come from Docker's published [`docker.io/sbx/opencode`](https://hub.docker.com/r/sbx/opencode) kits and need **sbx 0.51.0** or later; an older `sbx` stops with an update message.
  - **1.x** uses the `sbx/opencode:1.18.31` kit. **Upgrade OpenCode** (project settings, gear menu, or the update indicator) runs `opencode upgrade` inside the VM and keeps it.
  - **2.x** uses the `opencode` agent, Docker's latest OpenCode 2 kit. Docker's image can trail OpenCode's releases. **Upgrade OpenCode** installs the newest release inside the VM with OpenCode's own installer and keeps it across Stop/Start; the TUI, ACP, and `--web` of the standalone launcher use it too. **Reset Sandbox** (or the launcher's `--recreate`) returns to Docker's latest image. If a new Docker image breaks the sandbox, pin an earlier one under **OpenCode version → Docker image** (`openCodeImage: 2.2.7` or a `sha256:` digest in `opencode-sbx.yaml`); Docker keeps only recent tags, so switch back to `latest` once it is fixed.
  - Each version is a separate image, so switching versions needs a new VM; Apply asks before recreating. A start or launcher run that finds the other version stops with **Recreate Sandbox** (launcher: `--recreate`). Select 2.x before the first start when sharing an OpenCode 2 host configuration.
- 2.x sandboxes that still run the OpenCode 2 copy installed by earlier plugin releases stop with a **Recreate Sandbox** action; recreating also deletes that copy. 1.x sandboxes never launched it and keep running.
- Docker's 2.x kit configures OpenCode to run tools without approval prompts, because the sandbox is the isolation boundary. The plugin keeps each kit's configuration and only merges its MCP entries over it.
- Apply/start writes one shell launcher, `opencode-sbx.sh`. The IDE and launcher leave provider/model configuration to OpenCode. Apply/start removes the older helper scripts and provider-compatibility JSON.
- **Protect sandbox files** overlays the `opencode-sbx/` folder (spec, launchers, extra-network kit) and other local kit directories read-only on top of the writable project mount (on by default). Reset the sandbox to apply to an existing VM.
- **Persist sandbox sessions and sign-ins across Reset Sandbox** keeps the sandbox's OpenCode data in a separate directory on this computer. The **Server** section shows where the current VM stores conversations. Changing this option takes effect at the next reset and does not migrate conversations out of the current VM. Reset deletes installed packages, sandbox-specific secrets and data stored only in the VM.
- **Resources, Mounts and Kits** (collapsed while all are defaults): memory and CPUs apply at the next Reset Sandbox.
  - Kits must use `schemaVersion: "3"`: both of Docker's OpenCode kits are v3, and `sbx` refuses to combine them with v1/v2 kits. Add a kit with **+**: a local folder or `.zip` file from the chooser (a kit's `spec.yaml` stands for its folder), a typed registry or Git reference, or **Extra-Network Kit for This Project…**, which opens the existing descriptor or a v3 template in an editor. **Save and Add** writes it to `opencode-sbx/opencode-network-kit` and adds it to the form before Apply installs it; Cancel does neither. **Edit spec.yaml** opens any local kit folder the same way; its **Restore Template** replaces an extra-network kit written by an earlier release. A kit that requests new permissions, such as network hosts, cannot be added to an existing sandbox without a terminal prompt, so OpenCode offers **Recreate Sandbox** instead.
  - Mounts can be marked **Read-only** (`readOnly: true`, or sbx's `host:ro`). Mount paths that do not exist on this machine are skipped, and marked in the table. **+ → File or Folder…** writes a chosen path relative to the project, or with `~` under your home folder, so the shared spec also works on a colleague's computer.
  - Extra-mount host paths support a leading `${NAME}` or `${NAME:-fallback}`, resolved from the host environment. For example, `host: '${GRADLE_USER_HOME:-~/.gradle}'` with `readOnly: true` shares each developer's existing Gradle configuration without copying it. The fallback applies when the variable is unset or empty; `~` expands to the host home. Expansion is literal (no shell evaluation) and applies only to host mount paths, not guest environment variables. The entire directory is mounted, so its credentials and other contents are readable in the sandbox. Keep writable guest caches separate. An existing VM needs Recreate Sandbox to apply changed mounts.
- A project without `opencode-sbx/opencode-sbx.yaml` runs the Host CLI. Creating a sandbox from a spec requires a trusted project; a spec that mounts host paths outside the project, shares the host config, or adds kits asks once per distinct set of grants (settings Apply counts as consent).
- Starting never deletes the VM. When the spec asks for kits removed or reordered, config sharing toggled, or mounts added, removed, or switched to read-only, OpenCode stops with the differences and a **Recreate Sandbox** action; Apply asks before recreating. Before removing the VM, the panel checks the saved settings, project trust and sandbox access. If a local kit is missing, fix its path in **Project Settings** and try again.
- The spec is parsed strictly by the plugin and the launcher alike: unknown structure, `yes`/`no` flags or values such as `8GB` make it invalid instead of being ignored. Apply keeps comments and unknown keys.

### Sandbox credentials and standalone use

The sandbox can run without IntelliJ or this plugin. Docker Sandboxes owns its
credential proxy; OpenCode owns accounts created inside the sandbox.

1. Keep the generated `opencode-sbx/` directory with the project, including the
   YAML, launcher, and any network kit. Install Docker Sandboxes and set up
   its network policy on each machine. Use `sbx ls` to find the local sandbox name.
2. For an API key, run `sbx secret set openai --sandbox <name>` in a terminal and
   enter the key at its prompt. Replace `openai` with a supported service such as
   `anthropic`, `mistral`, or `xai`. Sandbox-scoped changes apply immediately.
   Global secrets (`sbx secret set openai`) apply when a sandbox is created.
3. For an independent OpenCode 2 account, launch
   `./opencode-sbx/opencode-sbx.sh`, enter `/connect`, and select the provider
   and authentication method. ChatGPT **headless** and SuperGrok **device** login
   avoid callbacks to a port inside the VM. Alternatively, run
   `./opencode-sbx/opencode-sbx.sh auth login`.
   Complete sign-in yourself in the browser. Do not combine this with an `sbx`
   secret for the same provider: Docker's proxy can replace the account's header.
   With `sbx` 0.39.0, removing a secret did not clear its injected value even
   after a VM Stop/Start. Remove the secret and recreate the sandbox when
   switching from native key injection to a sandbox-owned account; keep
   **Persist sandbox sessions and sign-ins across Reset Sandbox** enabled to
   retain OpenCode data.
4. Run `./opencode-sbx/opencode-sbx.sh` to open a TUI in the same sandbox, even
   while the IDE-managed server is running. The launcher attaches with `sbx exec`
   and keeps the configured project working directory; it never creates another
   sandbox for that project. OpenCode flags and commands pass through, for example
   `./opencode-sbx/opencode-sbx.sh --continue` or
   `./opencode-sbx/opencode-sbx.sh run "Summarize this change"`. A positional
   project path is resolved against the caller's directory and mapped into the VM.
   Use `--sbx-directory DIR` to select another project's sandbox and `--sbx-help`
   for launcher-only options. Stop the IDE-managed server before starting another
   server with `--web`; use `acp` for another editor. Export `OPENCODE_PASSWORD`
   (or `OPENCODE_SERVER_PASSWORD`) to set the standalone web password. OpenCode
   2.x gets a temporary password printed by the launcher if neither is set; the
   launcher does not read IntelliJ Password Safe. Reuse the same sandbox and
   persisted data to continue conversations.

Launcher options must precede OpenCode arguments. For example:

```bash
./opencode-sbx/opencode-sbx.sh                              # TUI alongside the IDE
./opencode-sbx/opencode-sbx.sh --continue                    # resume in the TUI
./opencode-sbx/opencode-sbx.sh --model provider/model ./app  # native project argument
./opencode-sbx/opencode-sbx.sh session list                  # native CLI command
./opencode-sbx/opencode-sbx.sh --print-logs acp              # ACP, including piped initialize
./opencode-sbx/opencode-sbx.sh --sbx-directory ../other --version
./opencode-sbx/opencode-sbx.sh --web                         # published browser server
./opencode-sbx/opencode-sbx.sh --sbx-help                    # launcher help
```

`--help` and `--version` show the selected guest OpenCode's output. The older
`--cli`, `--acp`, and `--oc-args` forms still work. For scripts using the old
positional **sandbox directory**, replace that argument with `--sbx-directory DIR`.
Setup diagnostics go to stderr; piped stdin and command stdout belong to OpenCode.
TTY allocation requires both stdin and stdout to be terminals; ACP never gets a TTY.
`--web` reserves guest `0.0.0.0:4096`; set YAML `hostPort` for its host port.
Native `serve`/`web` commands forward their own flags, with ports inside the VM.

Launcher regression smoke checks: `bash scripts/check-sbx-launcher.sh`. They use
a fake `sbx`, including pipe and argument checks, plus PTY checks when util-linux
`script` is available; no sandbox or provider call is made.

Network permission is separate from credentials. Docker's OpenCode kits already
allow their providers' hosts (OpenAI including `auth.openai.com` and `chatgpt.com`,
Anthropic, Google, Groq, OpenRouter, `api.x.ai`, GitHub Copilot) plus `opencode.ai`,
`*.opencode.ai` and `registry.npmjs.org`. Other hosts, such as `auth.x.ai` for
SuperGrok login or Mistral, need an extra-network kit or an explicit
`sbx policy allow network --sandbox <name> <host>`. The browser opens the
provider's own authorization page.

Docker's 2.x kit also accepts `sbx secret set openai --oauth` (ChatGPT
subscription) and seeds OpenCode's GitHub Copilot provider from a `github` secret;
the real tokens stay with Docker's proxy.

Existing installations that relied on automatic host authentication need to set
up sandbox credentials once. Previously copied accounts can remain in persisted
sandbox data; manage them with OpenCode's `/connect` or `auth logout`, rather than
editing either credential database. Closing or uninstalling the plugin does not
delete the generated launcher, sandbox, or persisted data. IntelliJ MCP tools
remain available only while the IDE is running.

See [Docker credentials](https://docs.docker.com/ai/sandboxes/security/credentials/)
and [OpenCode provider accounts](https://opencode.ai/v2/docs/cli/providers).

## Troubleshooting

**Shared Service cannot connect**

- Run `opencode service status` as the same user as the IDE. Check that the IDE and CLI use the same `XDG_STATE_HOME`, `XDG_CONFIG_HOME` and `OPENCODE_CONFIG_DIR` if customized.
- The panel requires a registered local HTTP loopback service with pairing enabled. After resolving the issue, choose **Reconnect**.

**An OpenCode 2 plugin opens a form that the panel cannot see**

On OpenCode 2.5.1, `ctx.session.form.create()` in a `model.request` hook can
emit an event without a Location. The web app then misses the form. Posting
to `/api/session/{sessionID}/form` through `opencode api` works around this.
The command targets the background service by default. For a dedicated or
sandbox server, direct it to the process serving the panel. For example,
inside the sandbox:

```sh
opencode --server http://127.0.0.1:4096 api post "/api/session/$sessionID/form" --data "$formJson"
```

Use the running loopback URL for Dedicated Server. Inside the server plugin
the CLI inherits authentication from the process. A bare `opencode api`
in the VM may start a second service.

**OpenCode does not start**

- Check that the OpenCode CLI or OpenCode Desktop is installed.
- Check the message and recent output on the error card. **View Log** opens the full log when one is available for this attempt.
- **OpenCode Settings** takes you to the executable or Docker setup. Choose **Custom path** if the detected executable is wrong. **Project Settings** opens the directory, runtime and port controls.
- If another process is using the fixed port, choose **Use Automatic Port**. Otherwise, fix the reported problem and click **Retry**.

**A sandbox already uses this name or directory**

- **Adopt Sandbox** keeps the existing VM. This option is available for an OpenCode sandbox that mounts this project read-write and is not managed by another project.
- **Delete and Replace…** asks you to confirm the sandbox name before deleting the VM, its sandbox-specific secrets and any conversations stored only in it. The panel checks the VM's identity again before removal.
- If another project manages the sandbox, check the OpenCode directory in **Project Settings**. After resolving the conflict, choose **Retry**.

**Provider API calls fail behind a proxy (Dedicated Server)**

- Open <kbd>Settings</kbd> > <kbd>Tools</kbd> > <kbd>OpenCode Web Panel</kbd> and set **HTTP Proxy**.
- **Use IDE HTTP Proxy** forwards the IDE proxy
  (<kbd>Settings</kbd> > <kbd>Appearance & Behavior</kbd> > <kbd>System Settings</kbd> > <kbd>HTTP Proxy</kbd>),
  including auto-detect and PAC. PAC is resolved for a generic HTTPS target, because OpenCode
  accepts only a single `HTTP_PROXY` value.
- **Use environment variables** keeps `HTTP_PROXY` / `HTTPS_PROXY` from the environment the IDE was started with.
- **No proxy** removes proxy variables from the OpenCode process.
- Click **Apply** and confirm the restart if prompted.

**The panel is stuck, blank, or frozen on “Opening the OpenCode page…”**

- Try **Reload OpenCode Page** first. If the embedded browser could not open, click **Retry** to reopen it.
- If the page stays stuck, use **Reconnect** for Shared Service or **Restart OpenCode Server** for Dedicated Server or Docker Sandbox. Both actions are available in the title bar, gear menu and **OpenCode Web Panel → This Project**.

**The embedded UI behaves unexpectedly after an OpenCode update**

- Turn off the affected option on the **Panel** tab of the settings.
- Reload or reopen the tool window.
- Report the issue with the OpenCode version and plugin version.

**Reporting exceptions and freezes**

- The plugin opts in to the JetBrains Marketplace error handler, so exception
  and freeze reports attributed to it can go to the plugin author.
- The IDE's error dialog shows the technical details before you send. Automatic
  reporting only happens if **Send error reports to JetBrains automatically** is
  enabled in the IDE settings.
- Reports appear under the **Exceptions** and **Freezes** tabs of the plugin page
  on JetBrains Marketplace.

## Development

Useful development commands:

```bash
./gradlew ktfmtFormat
./gradlew check
./gradlew test
./gradlew runIde
./gradlew runIdeForUiTests
```

- `ktfmtFormat` formats Kotlin sources, tests, and root Gradle Kotlin scripts with
  [ktfmt](https://github.com/Kotlin/ktfmt), using KotlinLang style (four spaces, 100-column width).
- `check` runs Kotlin formatting checks, JVM and IntelliJ Platform tests, and the other build checks.
  CI uses the same task and rejects unformatted Kotlin. Use `./gradlew ktfmtCheck` for formatting only.
- `test` runs JVM and IntelliJ Platform tests.
- `runIde` launches a sandbox IDE with the plugin installed.
- `runIdeForUiTests` launches the sandbox IDE with the JetBrains Robot Server enabled.

Run `ktfmtFormat` before committing Kotlin changes. For IDE formatting, install the
[ktfmt IntelliJ plugin](https://plugins.jetbrains.com/plugin/14912-ktfmt) and select KotlinLang style.
The Gradle formatter is authoritative; `.editorconfig` aligns basic editor indentation and line width.

The **OpenCode compatibility** GitHub Actions workflow runs every Monday and supports manual runs.
It installs the latest stable OpenCode 1.x, the last Solid 2.x release (2.5.1), and the latest Rune 2.x release. Solid lanes check DOM markers, API contracts, browser behavior, real JCEF callbacks, browser replacement, editor transfers, and IDE clipboard delivery. A separate Rune lane checks API contracts, query routes, timeline and Review diff/edit targets, file/code/external links, paste/drop, native disclosure behavior, Rune's literal/named/multi-stroke keybind grammar and storage precedence, composer focus and busy Stop, Auto-Accept, settings mirroring, promotional storage, cursor/heartbeat callbacks, chunk recovery, early/late response labels with refresh and navigation cleanup, and path previews. Installed versions are logged on each run; skipped JCEF tests fail the Solid workflow.
Push and pull-request builds also check all three frontend lanes and a pinned 1.18 baseline. Ordinary
`check` stays headless; run `./gradlew test -Pjcef` locally with a display and OpenCode installed.
Use `-PlocalIdePath="/path/to/IntelliJ IDEA"` to test an installed IDE/JCEF version.

The **Docker Sandboxes compatibility** workflow checks sbx 0.51.0 (the minimum, the
first release with Docker's v3 OpenCode kits) and the latest stable Docker release on
pushes, pull requests, Mondays, and manual runs. It verifies the version gate and
12 consumed CLI command surfaces against the plugin's actual command builders,
runs JSON-parser regressions (legacy envelopes and current arrays), and tests the
standalone launcher. Release versions and CLI output are retained in the run artifacts.

```bash
./gradlew checkSbxContract                         # commands/flags, no Docker login needed
./gradlew checkSbxContract -PsbxLive=true          # also validate real JSON using production parsers
./gradlew checkSbxContract -PsbxExecutable=/path/to/sbx
bash scripts/check-sbx-launcher.sh
```

The live gate needs an existing Docker sign-in. It reads sandbox inventory, each
sandbox's ports, policy, and diagnostics; sbx may start its daemon, but
the gate does not create/start/remove VMs or change policy. Reports go to
`build/sbx-contract`. Hosted CI checks CLI surface and recorded JSON fixtures, not
authenticated runtime behavior. Empty inventories cannot verify populated row
fields; repeat the live check with existing sandboxes after sbx updates. Last live
JSON validation: **sbx 0.53.0** with Docker's OpenCode kits (1.18.31 and 2.3.0), macOS, 2026-11-13.

Repository: https://github.com/moritzfl/intellij-opencode-web-panel

## Acknowledgements

This project started as a fork of an early draft by xausky: https://github.com/xausky/intellij-opencode-web-ui/

## License

This project is licensed under the MIT License.

## Disclaimer

This plugin is an unofficial community plugin for OpenCode and is not affiliated with OpenCode. Please report plugin issues through GitHub Issues.

---

If you find this plugin useful, please consider giving it a star.
