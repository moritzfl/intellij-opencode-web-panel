# OpenCode Web Panel user guide

Detailed settings, panel controls, runtimes, sandboxes, and troubleshooting. For a quick start, see the [README](../README.md).

## Requirements

- A JetBrains IDE **2025.3 or later** with the embedded Chromium browser (JCEF) available.
- Host runtime (the default): the standalone **OpenCode 1.x CLI (1.18+)** or **CLI 2.x**, or **OpenCode Desktop 2.2.0+**, which bundles the CLI. Production Desktop 1.18/1.19 needs a separate CLI installation.
- The plugin auto-detects common CLI and Desktop installations. For other locations, configure **Custom path** in the plugin settings; Desktop-only installations do not need an `opencode` command on `PATH`.
- Optional: Docker Sandboxes (`sbx`; minimum enforced version in `SbxCli.MINIMUM_SBX_VERSION`) and a Docker account when **Runtime** is set to Docker Sandbox.

## Choose how Host CLI projects run

Under **Settings → Tools → OpenCode Web Panel → Server → Host CLI**, choose a mode for all host projects. Projects set to **Docker Sandbox** keep their own server.

- **Automatic** (default) selects Shared Service for OpenCode 2.x from **2.0.17**. Older installations, a disabled service or an incompatible registered service use Dedicated Server. The plugin checks the selected executable in the background. If it cannot identify a compatible installation or service, it uses Dedicated Server.
- **Dedicated Server** (OpenCode 1.18+ and 2.x) runs a separate `opencode serve` process per OpenCode directory. Choose it for process isolation or to control the executable, port, password and proxy in the IDE.
- **Shared Service** (OpenCode 2.x from **2.0.17**) connects to the [local background service](https://opencode.ai/docs/troubleshooting#check-the-background-service). OpenCode must have the service enabled.

Opening the panel starts the shared service if needed, even after a reboot. If Desktop, the TUI or another panel already started it, the panel connects to it. To start it yourself, clear **Start the shared service automatically when opening the panel** under **Server → Host CLI**. The panel then offers **Start OpenCode Service** when the service is absent.

If a busy service temporarily stops responding, the panel keeps your current page open and retries automatically. After two missed checks, **Reconnecting to OpenCode…** appears above the page. If the service stays unavailable for about a minute, the panel shows a connection error and keeps checking in the background. These checks never start, stop, or replace a service.

Each OpenCode directory keeps its own browser tabs and drafts. The panel uses its configured directory for new conversations, project configuration, IDE notifications and status. OpenCode Home can still open sessions from other projects. The separate browser origins do not restrict access to the shared service.

On OpenCode 2.6+, the panel reconnects to local session updates even when the embedded browser reports that the computer is offline. Remote models and tools still need their own network connections. **Explain** and custom commands appear only after the panel has subscribed to updates for the current page and verified the conversation.

**Disconnect** detaches the workspace. **Connect** attaches it again. **Reconnect** checks the connection and reloads the panel. **Reload OpenCode Page** refreshes just the web UI. Closing a project or the IDE leaves the service and other clients running. The panel reconnects after an external restart. OpenCode manages the service's port, credentials, proxy, logs and updates. The panel does not automatically continue interrupted turns on it.

## Panel controls

The tool window title bar and editor toolbar offer quick controls (also available in their gear menus on narrow panels):

- **Zoom out / Zoom in** - Scale the embedded OpenCode UI in 10% steps without reloading. Cmd/Ctrl with <kbd>+</kbd>, <kbd>-</kbd>, and <kbd>0</kbd> work inside the panel too.
- **Reload OpenCode Page** - Reload the embedded UI while connected. The server stays running.
- **Move to Editor / Move to Tool Window** - Move the live panel without reloading. The current session, draft, and browser state stay intact.
- **Start OpenCode Server** / **Restart OpenCode Server** - Start reuses the panel’s browser. Restart replaces both the running server and the browser. Shared Service offers **Connect** / **Reconnect**.
- The gear menu also offers **Reset Zoom**, **Project Settings…** and **OpenCode Web Panel Settings**. **Keyboard Shortcuts…** opens the IDE keymap filtered to OpenCode actions. **View Server Log** opens this project's dedicated or sandbox server log in the editor.

### Conversation notifications

**Panel → Notifications and Status → Show OpenCode notifications in the IDE** is on by default. Choose **Show in OpenCode** to return to the conversation. Viewing a conversation dismisses its result. Permission requests and questions stay until answered. Moving, archiving or deleting the conversation expires its notifications.

Failed turns show **Session error**. Stopping a turn does not trigger **Response ready**. On OpenCode 2.2.1+, the panel checks whether a direct subagent is still running in the same project and directory. If so, it skips the parent’s completion alert. Work in other conversations can still finish and notify you.

If two IDE projects use the same OpenCode directory on Shared Service, only one shows the pending request. If that project closes or loses trust, the other trusted project checks for unanswered requests and can show a fresh notification.

Choose sounds in OpenCode’s own settings. The IDE notification checkbox controls balloons separately. The panel respects conversation mute from OpenCode 2.3 and hidden servers from 2.4.4. On OpenCode 2, the IDE can still show a balloon for another conversation in this project even if its tab is closed.

### Review a permission request

When a conversation needs your approval while you’re working elsewhere, choose **Review permission…** in the IDE notification. Check the directory, conversation, action and resources. **Show in OpenCode** opens the conversation so you can inspect the surrounding messages. If the panel can’t verify the request, use OpenCode to review it.

- **Allow Once** approves this request.
- **Always allow matching requests in this OpenCode project** changes the button to **Always Allow**. Read the proposed rule first. OpenCode saves it across conversations and may approve other matching requests immediately. A `*` pattern covers every resource for that action. The checkbox starts unchecked and requires a known project and a proposed rule.
- **Deny** can reject other pending requests in the same conversation. **Cancel** leaves the request pending.

The panel checks the request and its conversation again before sending your decision. If the request has changed or the reply can’t be confirmed, check OpenCode before responding again. To keep only the link to the conversation, clear **Panel → Notifications and Status → Review and answer permission requests from notifications**.

### Auto-Accept Permissions

**Auto-Accept Permissions** is in the panel gear menu and has a shortcut (<kbd>Cmd+Option+Shift+S</kbd> / <kbd>Ctrl+Alt+Shift+S</kbd>, remappable under **Keymap → OpenCode**).

Check the label before enabling it. **Auto-Accept for Conversation** on OpenCode 1.x covers the open conversation and its subagents until the panel closes, is replaced or loses project trust. **Auto-Accept for OpenCode Project** on OpenCode 2 covers all folders and worktrees with the same OpenCode project ID. **Global Auto-Accept** changes the default for all projects on the server. Dedicated and sandbox servers can offer the global toggle on Home, in a new draft, or when OpenCode lacks project-level settings.

With **Shared Service**, the IDE offers only project-level Auto-Accept, on OpenCode 2.0.28+ in a verified conversation for this directory. **Global Auto-Accept in OpenCode itself can approve requests from other projects on the service**, including requests from other clients.

The toggle requires a trusted IDE project. On OpenCode 2 it waits for the page to report its saved value. The check mark previews your choice while the panel verifies the scope and runs OpenCode’s native command. If the change doesn’t go through, the check mark returns to the saved value. A new server port can have different browser settings.

### Opening files, folders and changes

With the default **Panel → Navigation and Input** settings, a single click uses the destination below:

| Click | Destination |
| --- | --- |
| A local link, file row or code reference | Editor, at the referenced line or range when available |
| A directory | Project View, with the directory selected. The folder stays collapsed in OpenCode if it was collapsed before the click. |
| An edit, a group of edits or a Review change | IDE diff viewer. Use **Jump to Source** (<kbd>F4</kbd> in the default keymap) to open the file. |
| A web link | System browser |

If OpenCode cannot supply or render a diff, the panel opens the verified file instead, at the first changed line when a matching patch provides one, or at the file start otherwise. Ambiguous or stale destinations are still rejected rather than guessed.

Hold **Alt**, **Ctrl** or **Cmd** while clicking to use OpenCode’s own controls, including file previews and folder expansion. Middle-clicks and right-clicks also go to OpenCode. Chromium’s built-in context menu is hidden. OpenCode can still show its own menus. Use the IDE’s Paste shortcut in chat and **Open Browser DevTools** in the gear menu for browser diagnostics.

On OpenCode 2.6 and later (Rune), **Enter** on a focused file, folder or change follows the same rule. Modified Enter stays in OpenCode. Pressing Enter in the composer keeps its usual chat behavior.

On OpenCode 2, relative paths follow the conversation’s current working directory, including after a session moves or a tab reopens. In a sandbox, the panel uses the running VM’s verified mounts to find the corresponding host files. A guest link can hide a file of the same name on the host. If the panel can’t verify the destination, it won’t open a similarly named file in a different project. An untracked file with no working-tree diff opens in the editor.

### OpenCode 2 navigation shortcuts

OpenCode 2 commands are also available as IDE actions on the panel, each remappable under **Keymap → OpenCode**. They only fire while the panel has focus, so they leave the same chords alone in editors and other tool windows.

| Action | macOS | Windows / Linux |
| --- | --- | --- |
| Toggle Review Panel | <kbd>Cmd+Option+H</kbd> | <kbd>Ctrl+Alt+H</kbd> |
| Jump to Message | <kbd>Cmd+Option+I</kbd> | <kbd>Ctrl+Alt+I</kbd> |
| Search Sessions | <kbd>Cmd+Option+1</kbd> | <kbd>Ctrl+Alt+1</kbd> |
| Open File | <kbd>Cmd+Option+2</kbd> | <kbd>Ctrl+Alt+2</kbd> |
| Open Settings | <kbd>Cmd+Option+,</kbd> | <kbd>Ctrl+Alt+,</kbd> |

You can assign shortcuts to these additional OpenCode 2 actions under **Settings → Keymap → OpenCode**. They have no default IDE shortcuts.

- **Chat:** Focus Chat Input, Find in Current Session, Toggle Shell Mode, Previous Message, Next Message.
- **Navigation:** Previous Session, Next Session, Close Session Tab, Archive or Restore Session, Go Back, Go Forward.
- **Commands and projects:** Command Palette, Choose MCP Servers, Select Project.
- **New sessions:** Select Worktree, Cycle New Session Location, Choose Branch. Available choices depend on the project and the selected location.

These actions use the commands available in the running OpenCode 2 web app and are disabled on OpenCode 1.x. Location shortcuts require a new conversation with the Git location controls visible.

On OpenCode 2.6+, **Toggle Review Panel** switches between **Session** and **Changes** in narrow panels. In wide panels it toggles the side panel. Use **Focus Chat Input** to return to the draft.

After you open OpenCode’s own Settings on 2.6+, IDE shortcuts that send OpenCode commands pause. Close Settings and choose **Reload OpenCode Page** to load the current key bindings. Avoid assigning OpenCode commands to Paste or a printable key without a standard physical key code. The panel skips these bindings to protect the draft.

### OpenCode in the editor

Choose **Move to Editor** from the panel title bar or gear menu. The editor tab can move between splits and IDE windows like other tabs; each project keeps one live OpenCode panel. Closing the tab returns that panel to the tool window without stopping the server. Choose **Move to Tool Window** to return and show it immediately.

Closing a project window leaves its dedicated or sandbox server running until you stop it or exit the IDE. Reopening the project can reuse it. With Shared Service, closing the project releases its connection and leaves the background service running.

Use **Find Action → Move OpenCode Panel** to toggle between the two hosts. To assign a keyboard shortcut, open **Settings/Preferences → Keymap** and search for **Move OpenCode Panel**. No shortcut is assigned by default.

While the panel is in an editor, clicking the OpenCode tool window icon returns to that editor instead of opening the side panel; use **Move to Tool Window** in the editor toolbar to bring the panel back. Chat context actions and **Show in OpenCode** notifications activate the current host.

### Context menu actions

- **Add to OpenCode Chat** (Project View, editor tabs, or an editor without a selection) - Append references for up to 32 files in the OpenCode working directory. Select files only. OpenCode uses `@` mentions for attachments. If the panel can only insert a path as text, it warns you before you send.
- **Add Selection to OpenCode Chat** (editor) - Append one selected range of up to 2,000,000 characters as a fenced snippet with the project-relative path and line numbers. For a local file outside the working directory, the snippet shows just the file name.

Both add actions open the panel and leave the draft unsent. They preserve existing text, including any selected text in the chat input. They require a trusted project and **Panel → Drop and paste files into chat**.

If the panel is starting, the action can wait up to two minutes for a chat. On OpenCode 2.6+, a new chat can take a few seconds to confirm its project. Switching conversations, typing in the panel, or changing projects during insertion can cancel the action. Check the draft for missing files before trying again. Close any picker or dialog and exit shell mode first.

The panel discards pending additions if the IDE stops trusting the project. Restoring trust rechecks the open conversation. If you still need the discarded context, add it again.

### Explain code, documentation, or errors

Open a conversation for this trusted project in the panel first. The explanation actions appear when the conversation is ready and send a prompt immediately. To review an editor snippet before sending it, use **Add Selection to OpenCode Chat**.

- **Explain Selection with OpenCode** (local project file) - Ask about selected code or documentation. OpenCode receives the selection, project-relative path, and line numbers.
- **Explain with OpenCode** (console) - Click the link beside a JVM exception once its first frame appears. This sends that exception and its contiguous frames, causes, and suppressed exceptions. The link leaves frame navigation and copied text unchanged. From the keyboard, place the caret on the exception header and choose **Explain Stack Trace with OpenCode** in **Find Action**.
- **Explain Stack Trace with OpenCode** (console, log, or plain-text trace) - Select a JVM exception with frames, or just the relevant frames. A selection takes precedence over the caret. Source files and Markdown examples keep their normal selection actions.

The plugin rechecks the connection, conversation, and working directory before sending. It never queues explanations for a later conversation. Archived conversations and conversations from another directory cannot receive context or prompts. On OpenCode 2.x, explanations and custom commands need a conversation with a project ID. If OpenCode lists the project as `global`, you can still add context to an unsent draft in the same directory.

Explanation selections are limited to 50,000 characters. The prompt asks OpenCode to avoid edits, shell commands, and configuration changes. OpenCode's permissions still apply.

Stack trace analysis recognizes JVM frames in consoles and `.log`, `.out`, `.err`, `.trace`, `.stacktrace`, and `.dump` files. It also recognizes frames selected in `.txt` and extensionless files, excluding README files. The plugin excludes unrelated console output, strips absolute frame paths, and redacts common credential assignments. Check for other sensitive information before sending.

The console link appears only for traces within the size limits: 50,000 characters, 4,000 characters per line, 80 frames, and 100,000 characters in the formatted prompt. For longer traces, select the relevant frames.

## Settings

Open <kbd>Settings/Preferences</kbd> > <kbd>Tools</kbd> > <kbd>OpenCode Web Panel</kbd>. It has three tabs; the settings of the open project are one level below, under **This Project**.

### Server

- **Host CLI**: choose **Automatic** (default), **Dedicated Server** or **Shared Service** for all host projects.
- **OpenCode Executable**: **Auto detect** or a **Custom path**. Auto detect prefers the standalone CLI, then looks for Desktop's bundled `opencode-cli` on Windows, macOS and Linux. The setting shows the executable a start would use and its version, or what is wrong.
  - Desktop detection covers Windows per-user and system installs, macOS `/Applications` and `~/Applications`, Linux `/opt/OpenCode`, and Desktop's versioned user cache. For Linux AppImages or a custom install location, open Desktop once to populate that cache, or select its `opencode-cli` executable manually. On macOS, a custom `OpenCode.app` path also works.
  - The panel uses that binary to start Dedicated Server or a missing Shared Service. Update a bundled CLI by updating Desktop.
- **Authentication**: edit, generate, show, or copy the dedicated and sandbox server password stored in IntelliJ Password Safe. **Generate** fills the field; **Apply** saves it. Leaving the field blank keeps the saved password. Shared Service pairs automatically and keeps the client token in memory.
- **HTTP Proxy**: how Dedicated Server reaches the network: the IDE HTTP Proxy, environment variables, or no proxy.
- **[IntelliJ MCP](#intellij-mcp)**: check the server and its global OpenCode entry, copy the endpoint, or wait up to 30 seconds for an enabled server to start.
- **Logs**: write server logs to disk; opt in to writing a separate navigation log. **Copy … log path** copies the current project's file path, or the log folder if no file path is available. **Reveal in Finder** on macOS, **Reveal in File Explorer** on Windows, or **Reveal in File Manager** on Linux selects the log or opens the nearest existing folder.
- **Updates**: an optional lightning-bolt action indicates a newer same-major OpenCode release for Dedicated Server or Docker Sandbox. Click it to upgrade a sandbox or view a copyable Host CLI upgrade command. For a 2.x sandbox that follows `latest`, it also offers **Reset Sandbox** when Docker's image is newer. A reset always uses the project's selected image.
- Changing the password, an executable, or the proxy restarts affected dedicated or sandbox servers that are running or starting; Apply asks first. A stopped server uses the new settings at its next start.

#### IntelliJ MCP

Enabling the IDE’s [MCP Server](https://www.jetbrains.com/help/idea/mcp-server.html) gives connected clients access to IDE tools. Depending on the tools you enable, clients can read and edit files or run commands in open projects. Choosing a conversation in the panel does not restrict MCP access to that project.

1. In **OpenCode Web Panel → Server → IntelliJ MCP**, choose **MCP Server settings…** if the server is disabled. Select **Enable MCP Server** and click **Apply**. The status updates when you return to Web Panel. If the server is still starting, choose **Refresh status** once it starts. If the plugin is unavailable, check **Settings → Plugins → MCP Server**.
2. For host projects, use **Copy endpoint**. OpenCode 2.x requires Streamable HTTP (`/stream`, IDE 2026.1 or later, build 261+). For OpenCode 1.18–1.19, the panel prefers `/stream` for new connections and recognizes existing `/sse` entries while the IDE still offers SSE. The copy link for SSE appears only after the executable check finds a supported 1.x CLI.
3. If an entry already exists, check its URL and whether it is enabled. For a new entry, choose an unused name such as `idea` and replace `<endpoint>` with the copied URL:
   - [OpenCode 2.x](https://opencode.ai/docs/mcp-servers/): `opencode mcp add idea --global --url <endpoint>` adds it for all host projects. Omit `--global` for the current project only.
   - [OpenCode 1.x](https://opencode.ai/v1/docs/mcp-servers/): `opencode mcp add idea --url <endpoint>` adds it to the global configuration.
4. Check the connection in the panel’s MCP server list. You can also run `opencode mcp list` in the project to check the CLI’s connection. Project settings can override global entries. **Refresh status** checks literal URLs in global `opencode.json` and `opencode.jsonc` files (up to 4 MiB each). It leaves the files unchanged.
5. To check a tool, ask OpenCode to list one folder using IntelliJ MCP. Specify the absolute path of the intended IDE project as `projectPath`, especially if several projects are open. For a sandbox, use the path on the IDE host.

If the server connects but cannot determine the project, check `projectPath`. In IDEA 2026.1, a space in any open project’s path can cause this error. Use IDEA 2026.2 or later for project paths with spaces.

The default directory is `$XDG_CONFIG_HOME/opencode` (usually `~/.config/opencode`). If you set `OPENCODE_CONFIG_DIR`, make sure the IDE inherits it. OpenCode 2.x uses that directory instead. OpenCode 1.x reads `config.json` and the usual files in the default directory first, then applies `opencode.json` and `opencode.jsonc` from the custom directory.

To follow IDE port changes, choose **LLM Subscription Usage settings… → MCP URL Sync** (optional plugin, IDE 2026.1+). Enable sync, click **+**, choose the OpenCode config file and select the existing URL property. For a server named `idea`, the usual path is `mcp.servers.idea.url` on 2.x or `mcp.idea.url` on 1.x. Click **Apply**. [Sandbox access to IntelliJ MCP](#sandbox-access-to-intellij-mcp) is a separate project setting.

### Panel

Most of these options change OpenCode's page in the panel. If one clashes with an OpenCode update, turn it off: the page reloads without it. **Restore panel defaults** resets just this tab.

- **Appearance**: zoom; use the full available width for chat, composer, and Home in OpenCode 2, or keep the compact (mobile) layout at any width in OpenCode 1. OpenCode 2 keeps its responsive tabs, sidebar, and review panel; turn the option off to restore OpenCode's own content width. Other options show agent and model on narrow responses (OpenCode 2.0–2.5), hide OpenCode's floating website button, hide promotional tips for Browse, Voice, and other tools (on by default, preserves saved tip history and normal notifications), show path previews faster, match OpenCode's color scheme to the IDE theme, and show the page's mouse cursors.
- **Navigation and Input**: choose [where clicks open files, folders and changes](#opening-files-folders-and-changes). Code references require file link navigation. You can also open web links in your system browser and drop or paste files into chat. Project files become `@relative/path` references.
- **Notifications and Status**: show OpenCode notifications in the IDE, optionally with [permission review](#review-a-permission-request); show agent status on the tool-window icon; hide prompts to switch to another session or project; warn when a conversation belongs to another folder or workspace (off by default).
  The optional warning adds a red border to the panel, including when a conversation moves while open. It compares the conversation's directory with the configured OpenCode working directory. Folders in the same Git worktree count as one workspace; linked worktrees are separate. Outside Git, the folders must match.
- **Recovery**: reconnect after sleep or a network change (OpenCode 1.x), retry failed page downloads, or reload a panel that stops responding.
- **Resume interrupted conversations automatically** is off by default. If enabled, a restart or wake can send “Continue” without asking again, including to conversations outside the current tab. This can run tools in any trusted project using Dedicated Server or Docker Sandbox. The panel checks the last five minutes of activity, allowing for time asleep. It skips busy, stopped, archived, reverted, and moved conversations. Shared Service is excluded.

### Navigation diagnostics

Open **Navigation Misses…** in the panel's gear menu while logging is enabled or a log exists. In Safe Mode you can review or clear the local log. Repository checks and analysis require a trusted project.

1. To capture misses, enable **Log navigation misses locally** under **Server → Logs**. It is off by default. The last 100 entries (up to 4 MiB) are saved as JSON Lines under `opencode-web-panel/navigation/` in the IDE log directory and survive IDE restarts. Each entry includes the missed link or code reference, both absolute project paths, OS, runtime, and running OpenCode version if known. Use **Copy navigation log path** or the adjacent reveal button to find the file. **Clear Log** deletes it.
2. Use **Add Public Project Repository** if the Git repository where navigation failed is public. The link gives the maintainer a checkout to try reproducing the miss. The plugin checks the project's Git `origin` on GitHub.com or GitLab.com without using Git credentials, then adds the link to the selected entry only if verified public. Logging itself makes no requests.
3. Click **Run Analysis** to start a new conversation on the running project server with only file and text search tools allowed. The plugin re-reads the selected entry from the log file. Your configured model receives that entry, including the public project repository if you added it, with your home directory shortened to `~` in both project paths. It does not receive the rest of the log. OpenCode saves the conversation, and search results may contain paths and matching source lines. For OpenCode 1.x before 1.19.6, set `"share": "disabled"` in OpenCode config before running analysis.
4. Copy the report from the OpenCode conversation and review it before sharing. Choose **Private Email Contact** to send it privately, or **Open Public GitHub Issue** to paste it into a public issue on the plugin's repository. The plugin never prefills, emails, or posts the report for you.

### Docker Sandboxes

- **sbx Executable**: **Auto detect** or a **Custom path**, with the version found. Docker Sandboxes need sbx at or above the plugin's enforced minimum (`SbxCli.MINIMUM_SBX_VERSION`).
- **Sign-In**: sign in once with `sbx login` in a terminal.
- **Network Policy**: **Check Network Policy** repeats the live check, for example after starting Docker. If no policy exists, **Set Up Default Network Policy…** offers Docker's balanced default. A failed check does not count as a missing policy.

### This Project

Apply asks before it recreates the sandbox, interrupts a running server, starts a stopped server, or gives the sandbox new access. Approving or revoking commands alone saves the changes locally without restarting OpenCode or creating a project file.

- **OpenCode directory**: **Auto detect** opens the IDE project root; **Custom directory** points OpenCode at another directory, such as a monorepo root or a subproject.
- **Runtime**: Host CLI or Docker Sandbox. The panel reads `opencode-sbx/opencode-sbx.yaml` in the OpenCode directory. Choosing Docker Sandbox shows whether this computer has a recent enough `sbx` and a network policy. Apply also writes `opencode-sbx/opencode-sbx.sh`: run it with no arguments for the TUI, `--web` for the published browser server, or `acp` for ACP stdio, without the plugin. On Windows, run the `.sh` from Git Bash.
- **Server** shows the saved runtime and its status. Apply or revert pending changes, including command approvals, before using the server controls or checking sandbox setup. Shared Service offers **Connect** / **Reconnect**. Dedicated and sandbox servers offer **Start OpenCode Server** / **Restart OpenCode Server**, log controls and automatic or fixed ports. Dedicated Server binds that loopback port; Docker Sandbox republishes VM port 4096 to it without recreating the sandbox.
- During startup, **Cancel** stays at the top of the panel alongside **View Log** for dedicated and sandbox servers. The panel explains the current step and shows elapsed time and recent activity, even with file logging disabled. Image downloads and kit installation can take several minutes.

If the project file changes while Settings is open, Apply preserves the external changes and leaves your edits in the form. Note any values you want to keep, then use **Reset** on the settings page to reload the file and reapply your changes. **Reset Sandbox** is a separate action that deletes and recreates the VM.

#### Custom Commands

1. Connect the panel to OpenCode 2.x. In **This Project → Custom Commands**, the list shows every discovered or approved command with its state (**Approved**, **Not approved**, **Changed since approval**, or a pending change). Select a command and click **Review…** (or double-click it) to view its source path, definition and menu locations. Use **Refresh** if a recent change has not appeared yet.
2. In the review dialog, click **Approve Revision** to mark that exact revision pending, then **Apply** to save. **Revoke Approval** marks a saved approval for removal (or undoes a pending change); **Apply** saves it. Approval applies only to this computer and OpenCode working directory. A different definition or source needs a new review, even for global commands.
3. Open a conversation in that project. Use **Tools → Run OpenCode Custom Command…** or **OpenCode Custom Commands** in the editor or VCS Log. The editor prefills selected text or a project-relative `file:` reference. The reference is a text argument; the plugin doesn’t upload the file. VCS Log prefills up to 100 commit hashes from one matching repository. Check the arguments before clicking **Run**.

Context menus show up to eight shortcuts. When more commands apply, choose **All Commands…** and type in the command list to search. The dialog keeps the selection, file reference, or commit hashes from the menu.

OpenCode supplies the [commands](https://opencode.ai/docs/commands/) registered for the current working directory and the order in which it loads their sources. The list includes project and global Markdown files, nested names such as `/team/review`, the legacy `command/` directory, and `commands` entries in `opencode.json` or `opencode.jsonc`. A project definition can override a global one. The review dialog shows just the selected definition. Built-ins and plugin commands without a reviewable source stay in OpenCode.

While disconnected, you can review Markdown commands under `.opencode/commands/` and `.opencode/command/` in the working directory, including subfolders. If both directories define the same name, `commands/` takes precedence. A connected server must confirm the command before you can run it. A sandbox uses its configured working directory and only offers host global commands if the running sandbox shares the host config read-only. You can still select an unavailable approval and choose **Revoke Approval → Apply**.

**Review commands and arguments carefully.** OpenCode expands arguments before evaluating [shell blocks](https://opencode.ai/docs/commands/#shell). These blocks run outside the agent’s permission prompts. If a command could run a shell block, select **Allow shell execution for this run** only if you trust both the command and its arguments. Editing the arguments or choosing another command clears the checkbox. The plugin rejects arguments containing a shell block opener (an exclamation mark followed by a backtick), a null character, or more than 100,000 characters.

The plugin checks the source, approval, project and displayed conversation before sending once. OpenCode runs commands by name and cannot pin the approved revision during execution. If the panel cannot confirm delivery, check the conversation before trying again.

By default, approved commands appear in every applicable IDE menu. To restrict a Markdown command to the VCS Log, put `review.ocwp.json` next to `review.md`:

```json
{"contexts":["vcs-history"]}
```

Available contexts: `tools`, `editor`, `editor-markdown`, `vcs-history`, or `"*"` for all. `{"hidden":true}` hides IDE shortcuts. An unreadable or invalid file, including an unknown setting or duplicate entry, also hides them. These settings leave native OpenCode commands available.

#### Docker Sandbox

- **Fixed port** maps a host loopback port to port 4096 in the sandbox. Copy any unsent text before clicking **Apply**. A successful port change reloads the panel and reopens the verified conversation. Drafts and browser preferences can be tied to the old address.
- If the new port is busy or OpenCode fails its health check, the running panel keeps the old address. The new port is still saved for the next start. Choose another port or **Auto select** to keep the current connection. Changing the port on a stopped VM takes effect on its next start.
- **Reset Sandbox** and **Upgrade OpenCode** are available for a sandbox managed by this project. If the selected OpenCode version requires a different Docker kit, only **Reset Sandbox** can switch kits. Review the data retention message before confirming.
- The panel checks the project settings and sandbox identity again after confirmation. If it detects a change before stopping OpenCode, it skips the operation and leaves the running panel open. Choose **Open project settings** in the notification to review the current configuration.
- For monorepos, keep the project directory on the repository root and set **Working directory** to a relative subdirectory, for example `workingDirectory: ./app` in the project YAML. The whole repository stays mounted; OpenCode starts in that subdirectory. Changing it restarts OpenCode without recreating the sandbox or deleting its conversations. The foreign-session warning maps Windows sandbox paths back to the host and treats folders in one Git worktree as the same project; a separate linked worktree stays distinct.
- **Check Sandbox Setup** checks guest access to `models.opencode.ai` (model catalog). It uses saved settings and an owned, running VM. A healthy local server does not prove provider authentication or other outbound connections work.

##### Choose an OpenCode version

- **OpenCode version** is stored per project as `openCodeVersion: 1.x` or `2.x` (default `1.x`). Both come from Docker's published [`docker.io/sbx/opencode`](https://hub.docker.com/r/sbx/opencode) kits and need sbx at or above the plugin's enforced minimum; an older `sbx` stops with an update message.
  - **1.x** uses the `sbx/opencode:1.18.31` kit. **Upgrade OpenCode** (project settings, gear menu, or the update indicator) runs `opencode upgrade` inside the VM and keeps it.
  - **2.x** uses the `opencode` agent, Docker's latest OpenCode 2 kit. Docker's image can trail OpenCode's releases. **Upgrade OpenCode** installs the newest release inside the VM with OpenCode's own installer and keeps it across Stop/Start; the TUI, ACP, and `--web` of the standalone launcher use it too. **Reset Sandbox** (or the launcher's `--recreate`) returns to Docker's latest image. If a new Docker image breaks the sandbox, pin an earlier one under **OpenCode version → Docker image** (`openCodeImage: 2.2.7` or a `sha256:` digest in `opencode-sbx.yaml`); Docker keeps only recent tags, so switch back to `latest` once it is fixed.
  - Each version is a separate image, so switching versions needs a new VM; Apply asks before recreating. A start or launcher run that finds the other version stops with **Recreate Sandbox** (launcher: `--recreate`). Select 2.x before the first start when sharing an OpenCode 2 host configuration.
- 2.x sandboxes that still run the OpenCode 2 copy installed by earlier plugin releases stop with a **Recreate Sandbox** action; recreating also deletes that copy. 1.x sandboxes never launched it and keep running.

##### Share configuration and keep conversations

- **Share your OpenCode config with the sandbox (read-only)** mounts `$XDG_CONFIG_HOME/opencode` (usually `~/.config/opencode`), even if your host CLI uses another `OPENCODE_CONFIG_DIR`. The sandbox can read the entire folder, including plugins, commands, and any credentials in the files. A missing folder leaves the sandbox defaults in place. If mount verification fails, check `sbx ls --json` and remove overlapping mounts or guest links.
- **Docker's 2.x kit can run tools without approval prompts.** The panel preserves the kit's permissions. At startup it translates eligible loopback MCP URLs in the shared config for use inside the sandbox. Project definitions can override these defaults. After changing a shared URL, choose **Restart OpenCode Server** to refresh the translation. If the kit sets `OPENCODE_CONFIG`, remove that setting or turn off config sharing and IntelliJ MCP access.
- Use Docker's `sbx secret` for API keys or sign in through OpenCode inside the sandbox. The panel and launcher leave the separate host sign-in store and credential database alone. See [Sandbox credentials and standalone use](#sandbox-credentials-and-standalone-use).
- **Persist sandbox sessions and sign-ins across Reset Sandbox** is on by default. Check **Server → Conversations** for the current VM. The saved setting applies to the next VM. Turning it on cannot recover conversations stored only in the old VM. Turning it off keeps the host folder on disk and starts the next VM without it. Reset deletes installed packages, sandbox-specific secrets and data stored only in the VM.
- Keep `canonicalDirectory: ./` for shared projects. Each checkout gets its own sandbox name and storage. An absolute `canonicalDirectory` can specify a custom `name`. Review the storage folder before granting access: an existing folder can contain another project's conversations and sign-ins. Keep both the current and next VM’s storage separate from the workspace, extra mounts and shared configuration.
- The default storage folder is `$XDG_DATA_HOME/opencode-web-panel/sbx/<name>` (usually `~/.local/share/opencode-web-panel/sbx/<name>`) on macOS and Linux, or `%LOCALAPPDATA%\opencode-web-panel\sbx\<name>` on Windows. Setting `OCWP_DATA_DIR` changes it to `<OCWP_DATA_DIR>/sbx/<name>`. The IDE and launcher must use the same data directory.
- If storage verification fails, keep the old VM. Check `sbx ls --json` and the original data folder. A `.ocwp-copy-pending` marker means a copy stopped partway through. Back up the VM's data and the host folder before repairing the copy. Removing the marker alone can leave conversations missing.

##### Configure resources, mounts and kits

- **Protect sandbox files and local kits (read-only)** mounts `opencode-sbx/` (spec, launcher, extra-network kit) and local kit folders read-only by default. Review any kit folder outside the project: the sandbox can read its contents. Reset the sandbox to apply this option to an existing VM.
- **Resources, Mounts and Kits** (collapsed while all are defaults): memory and CPUs apply at the next Reset Sandbox.
  - **Kits → +** accepts a local kit folder, its `spec.yaml` or `spec.yml`, a ZIP file, or a registry or Git reference. Both Docker OpenCode kits require `schemaVersion: "3"`. If a kit needs new permissions, such as network hosts, the panel may offer **Recreate Sandbox**.
  - **Extra-Network Kit for This Project…** opens the project kit or a v3 template. **Save and Add** writes the descriptor under `opencode-sbx/opencode-network-kit/` and adds the kit to the form. **Cancel** leaves both alone. **Restore Template** replaces the text in the editor until you save.
  - Select a local kit folder and choose **Edit Kit Descriptor…** to edit its `spec.yaml` or `spec.yml` (up to 1 MiB), including unsaved text from the IDE. **Save writes the file immediately**, even if you later cancel Settings. If the file or editor changes during the edit, the dialog keeps your draft. Copy it and reopen the kit to review the conflict. An installed kit keeps its previous contents until **Reset Sandbox**.
  - **+ → File or Folder…** adds one or more mounts. Double-click a host path or kit cell to type or browse. The chooser uses project-relative paths or `~` under your home folder where possible. Missing mounts are marked in the table and skipped at startup. Choose **Read-only** (`readOnly: true`, or sbx's `host:ro`) to prevent writes.
  - Extra-mount host paths support a leading `${NAME}` or `${NAME:-fallback}`, resolved from the host environment. For example, `host: '${GRADLE_USER_HOME:-~/.gradle}'` with `readOnly: true` shares each developer's existing Gradle configuration without copying it. The fallback applies when the variable is unset or empty; `~` expands to the host home. Expansion is literal (no shell evaluation) and applies only to host mount paths, not guest environment variables. The entire directory is mounted, so its credentials and other contents are readable in the sandbox. Keep writable guest caches separate. An existing VM needs Recreate Sandbox to apply changed mounts.
- A project without `opencode-sbx/opencode-sbx.yaml` runs the Host CLI. Creating or extending a sandbox requires a trusted project. Review any new access to host paths, shared config, kits, or the IDE's MCP port before confirming.
- Starting never deletes the VM. When the spec asks for kits removed or reordered, config sharing toggled, or mounts added, removed, or switched to read-only, OpenCode stops with the differences and a **Recreate Sandbox** action; Apply asks before recreating. Before removing the VM, the panel checks the saved settings, project trust and sandbox access. If a local kit is missing, fix its path in **Project Settings** and try again.
- The panel and launcher read up to 1 MiB of UTF-8 YAML. Unsupported structure, `yes`/`no` flags, or values such as `8GB` make the file invalid. Use `512m` or more, for example `8g`. Apply preserves comments and unknown keys when the merged settings remain valid.

##### Sandbox access to IntelliJ MCP

1. Enable the IDE's [MCP Server](https://www.jetbrains.com/help/idea/mcp-server.html). In **This Project**, select **Let OpenCode in the sandbox use IntelliJ's MCP server**. Access is off by default. Existing `enableIntellijMcp` choices in the project YAML are preserved.
2. Click **Apply** and review the port. **Any process in the sandbox can reach that IDE port. Exposed tools can change open projects and run commands.** Only approve access if you trust the sandbox, its code, and its kits.
3. Check `idea` in OpenCode's MCP server list in the panel. OpenCode 2.x needs `/stream` (IDE 2026.1+). If no compatible endpoint is available, the panel starts without granting access. When the port becomes available or changes, review it at the next start.

To turn off access, clear the checkbox and apply the change. When the server stops, the panel tries to remove each unchanged network rule it can verify it created. Docker rules can outlive the server or VM shutdown. Existing rules, edited rules, and rules left after an IDE crash can still allow access. If the panel warns that access may remain, inspect `sbx policy ls <name> --wide` for the indicated port before reusing the sandbox.

Sharing the config folder alone does not grant network access. The standalone launcher uses the same sandbox and network rules. It does not configure IntelliJ MCP or translate shared loopback URLs.

### Sandbox credentials and standalone use

The sandbox can run without IntelliJ or this plugin. Docker Sandboxes owns its credential proxy; OpenCode owns accounts created inside the sandbox.

1. Keep the generated `opencode-sbx/` directory with the project, including the YAML, launcher, and any network kit. Install Docker Sandboxes and set up its network policy on each machine. Use `sbx ls` to find the local sandbox name.
2. For an API key, run `sbx secret set openai --sandbox <name>` in a terminal and enter the key at its prompt. Replace `openai` with a supported service such as `anthropic`, `mistral`, or `xai`. Sandbox-scoped changes apply immediately. Global secrets (`sbx secret set openai`) apply when a sandbox is created.
3. For an independent OpenCode 2 account, launch `./opencode-sbx/opencode-sbx.sh`, enter `/connect`, and select the provider and authentication method. ChatGPT **headless** and SuperGrok **device** login avoid callbacks to a port inside the VM. Alternatively, run `./opencode-sbx/opencode-sbx.sh auth login`. Complete sign-in yourself in the browser. Do not combine this with an `sbx` secret for the same provider: Docker's proxy can replace the account's header. With `sbx` 0.39.0, removing a secret did not clear its injected value even after a VM Stop/Start. Remove the secret and recreate the sandbox when switching from native key injection to a sandbox-owned account; keep **Persist sandbox sessions and sign-ins across Reset Sandbox** enabled to retain OpenCode data.
4. Run `./opencode-sbx/opencode-sbx.sh` to open a TUI, even while the IDE-managed server is running. The launcher attaches with `sbx exec` and keeps the configured working directory. It checks the OpenCode agent and writable workspace before using an existing sandbox. If the IDE adopted a differently named VM, check the name under **Server** first.

OpenCode flags and commands pass through, for example `./opencode-sbx/opencode-sbx.sh --continue` or `./opencode-sbx/opencode-sbx.sh run "Summarize this change"`. A positional project path is resolved against the caller's directory and mapped into the VM. Use `--sbx-directory DIR` to select another project's sandbox and `--sbx-help` for launcher-only options.

Stop the IDE-managed server before starting another server with `--web`; use `acp` for another editor. The launcher does not read IntelliJ Password Safe. Set `OPENCODE_PASSWORD` (or `OPENCODE_SERVER_PASSWORD`) in the environment to protect the standalone web server. **Without a password, `--web` on OpenCode 1.x allows unauthenticated access.** On 2.x the launcher generates a temporary password and prints it to the terminal.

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

`--help` and `--version` show the selected guest OpenCode's output. The older `--cli`, `--acp`, and `--oc-args` forms still work. For scripts using the old positional **sandbox directory**, replace that argument with `--sbx-directory DIR`. Setup diagnostics go to stderr; piped stdin and command stdout belong to OpenCode. TTY allocation requires both stdin and stdout to be terminals; ACP never gets a TTY. `--web` reserves guest `0.0.0.0:4096`; set YAML `hostPort` for its host port. Native `serve`/`web` commands forward their own flags, with ports inside the VM.

Launcher regression smoke checks: `bash scripts/check-sbx-launcher.sh`. They use a fake `sbx`, including pipe and argument checks, plus PTY checks when util-linux `script` is available; no sandbox or provider call is made.

Network permission is separate from credentials. Docker's OpenCode kits already allow their providers' hosts (OpenAI including `auth.openai.com` and `chatgpt.com`, Anthropic, Google, Groq, OpenRouter, `api.x.ai`, GitHub Copilot) plus `opencode.ai`, `*.opencode.ai` and `registry.npmjs.org`. Other hosts, such as `auth.x.ai` for SuperGrok login or Mistral, need an extra-network kit or an explicit `sbx policy allow network --sandbox <name> <host>`. The browser opens the provider's own authorization page.

Docker's 2.x kit also accepts `sbx secret set openai --oauth` (ChatGPT subscription) and seeds OpenCode's GitHub Copilot provider from a `github` secret; the real tokens stay with Docker's proxy.

Existing installations that relied on automatic host authentication need to set up sandbox credentials once. Previously copied accounts can remain in persisted sandbox data; manage them with OpenCode's `/connect` or `auth logout`, rather than editing either credential database. Closing or uninstalling the plugin does not delete the generated launcher, sandbox, or persisted data. IntelliJ MCP tools remain available only while the IDE is running.

See [Docker credentials](https://docs.docker.com/sandboxes-cli/configuration/credentials/) and [OpenCode provider accounts](https://opencode.ai/docs/cli/providers).

## Troubleshooting

**Linux: “Embedded Browser is suspended”**

The IDE needs permission to create a user namespace for its Chromium sandbox. If AppArmor blocks it, use the IDE’s **Install profile…** option as described in [JetBrains’ instructions](https://youtrack.jetbrains.com/articles/JBR-A-11). On a managed system or in a container, ask the administrator to check the policy for the IDE. Keep the browser sandbox enabled.

**Shared Service cannot connect**

- Run `opencode service status` as the same user as the IDE. Check that the IDE and CLI use the same `XDG_STATE_HOME`, `XDG_CONFIG_HOME` and `OPENCODE_CONFIG_DIR` if customized.
- The panel requires a registered local HTTP loopback service with pairing enabled. The panel checks again automatically. Choose **Reconnect** to check immediately or **Disconnect** to stop checking.

**An OpenCode 2 plugin opens a form that the panel cannot see**

On OpenCode 2.5.1, `ctx.session.form.create()` in a `model.request` hook can emit an event without a Location. The web app then misses the form. Posting to `/api/session/{sessionID}/form` through `opencode api` works around this. The command targets the background service by default. For a dedicated or sandbox server, direct it to the process serving the panel. For example, inside the sandbox:

```sh
opencode --server http://127.0.0.1:4096 api post "/api/session/$sessionID/form" --data "$formJson"
```

Use the running loopback URL for Dedicated Server. Inside the server plugin the CLI inherits authentication from the process. A bare `opencode api` in the VM may start a second service.

**OpenCode does not start**

- Check that the OpenCode CLI or OpenCode Desktop is installed.
- Check the message and recent output on the error card. **View Log** opens the full log when one is available for this attempt.
- **OpenCode Settings** takes you to the executable or Docker setup. Choose **Custom path** if the detected executable is wrong. **Project Settings** opens the directory, runtime and port controls.
- If another process is using the project's fixed host port, choose **Use Automatic Port** to save an automatic port for this project and retry. This leaves the other process running. If you need a specific port instead, change it in **Project Settings**. For other startup failures, fix the reported problem and click **Retry**.

**The panel opens but Explain and command actions are missing**

- Open an existing conversation in the project's OpenCode working directory. Check that the IDE trusts the project. On OpenCode 2.x, the panel retries project registration automatically when it loads or when you reopen it. This can take a few seconds on a large project.
- IDE shortcuts for custom commands require OpenCode 2.x. Check **This Project → Custom Commands** for a changed definition or a menu restriction. Click **Refresh** after saving. If a command appears only in OpenCode, check that it has one verifiable source. Markdown files must be regular UTF-8 files without symlinks. Definitions are limited to 64 KiB. Each part of a name such as `team/review` must start with an ASCII letter or digit and use only letters, digits, `.`, `_` or `-` after that. The full name can contain up to 128 characters.

**A sandbox already uses this name or directory**

- **Adopt Sandbox** keeps the existing VM. This option is available for an OpenCode sandbox that mounts this project read-write and is not managed by another project.
- **Delete and Replace…** asks you to confirm the sandbox name before deleting the VM, its sandbox-specific secrets and any conversations stored only in it. The panel checks the VM's identity again before removal.
- If another project manages the sandbox, check the OpenCode directory in **Project Settings**. After resolving the conflict, choose **Retry**.

**Provider API calls fail behind a proxy (Dedicated Server)**

- Open <kbd>Settings</kbd> > <kbd>Tools</kbd> > <kbd>OpenCode Web Panel</kbd> and set **HTTP Proxy**.
- **Use IDE HTTP Proxy** forwards the IDE proxy (<kbd>Settings</kbd> > <kbd>Appearance & Behavior</kbd> > <kbd>System Settings</kbd> > <kbd>HTTP Proxy</kbd>), including auto-detect and PAC. PAC is resolved for a generic HTTPS target, because OpenCode accepts only a single `HTTP_PROXY` value.
- **Use environment variables** keeps `HTTP_PROXY` / `HTTPS_PROXY` from the environment the IDE was started with.
- **No proxy** removes proxy variables from the OpenCode process.
- Click **Apply** and confirm the restart if prompted.

**The panel is stuck, blank, or frozen on “Opening the OpenCode page…”**

- If the browser crashes again during automatic recovery, the panel stops reopening it. Click **Retry** to open a new browser and leave the OpenCode server running.
- If the panel still shows the web page, try **Reload OpenCode Page** first. Copy any unsent text before reloading.
- If the page stays stuck, use **Reconnect** for Shared Service or **Restart OpenCode Server** for Dedicated Server or Docker Sandbox. Both actions are available in the title bar, gear menu and **OpenCode Web Panel → This Project**.

**The embedded UI behaves unexpectedly after an OpenCode update**

- Turn off the affected option on the **Panel** tab of the settings.
- Reload or reopen the tool window.
- Report the issue with the OpenCode version and plugin version.

**Reporting exceptions and freezes**

- The plugin opts in to the JetBrains Marketplace error handler, so exception and freeze reports attributed to it can go to the plugin author.
- The IDE's error dialog shows the technical details before you send. Automatic reporting only happens if **Send error reports to JetBrains automatically** is enabled in the IDE settings.
- Reports appear under the **Exceptions** and **Freezes** tabs of the plugin page on JetBrains Marketplace.
