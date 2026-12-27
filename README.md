# OpenCode Web Panel

[Get it on JetBrains Marketplace](https://plugins.jetbrains.com/plugin/32384) · [Report an issue](https://github.com/moritzfl/intellij-opencode-web-panel/issues)

<!-- Plugin description -->

OpenCode Web Panel puts the official OpenCode web UI directly inside JetBrains IDEs. Chat with OpenCode beside your code, keep sessions focused on the current project, and open files or diffs in the editor without switching to a terminal or standalone browser.

### Why use it

- **Stay in your workflow:** chat with OpenCode without switching to a terminal or standalone browser.
- **Use the familiar OpenCode UI:** the panel loads OpenCode's own web app.
- **Work with your project:** open file links, code references, and diffs in the IDE.
- **Move without losing work:** switch between the tool window and an editor while keeping the current session and draft.
- **Choose your runtime:** use Host CLI or an optional per-project Docker Sandbox.
- **Stay informed:** see agent status and IDE notifications, including permission requests.

<!-- Plugin description end -->

![OpenCode Web Panel showing an OpenCode chat beside a JetBrains editor](docs/opencode-web-panel.png)

*OpenCode beside your code: project-aware chat, IDE navigation, and a live panel that moves between the tool window and an editor tab.*

## Requirements

- A JetBrains IDE compatible with this plugin.
- **OpenCode 1.x (1.18+) or CLI 2.x**, or **OpenCode Desktop 2.2+** with its bundled CLI. Older Desktop installations may need a separate CLI; see the [user guide](docs/user-guide.md#requirements).
- Optional: **Docker Sandboxes** (`sbx` 0.51.0 or later) if you want an isolated per-project runtime.

## Install and start

1. Install **OpenCode Web Panel** from **Settings/Preferences → Plugins → Marketplace**, or [download it from JetBrains Marketplace](https://plugins.jetbrains.com/plugin/32384/versions) and choose **Install Plugin from Disk…**.
2. Install a supported OpenCode CLI or Desktop version (see **Requirements**).
3. Open a project in your JetBrains IDE.
4. Click the **OpenCode** tool window on the right sidebar and start chatting.

The panel authenticates the embedded web UI automatically and opens the configured project directory. Host CLI is the default runtime. For an isolated runtime, choose **Docker Sandbox** under **Settings → Tools → OpenCode Web Panel → This Project → Runtime**.

See the [user guide](docs/user-guide.md) for runtime choices, detailed settings, shortcuts, sandbox setup, and troubleshooting.

## Everyday use

- **Navigate in the IDE:** click a file or code reference to open the editor, a change to open the diff viewer, or a folder to reveal it in Project View. Hold **Alt**, **Ctrl** or **Cmd** while clicking to use OpenCode’s own preview or folder expansion. Web links open in your system browser.
- **Add context to chat:** drag or paste files into chat as `@relative/path` references, or use the editor and project-view context menus to add files or a selection.
- **Explain a selection:** right-click selected code or documentation in a local project file and choose **Explain Selection with OpenCode**. Open the project's conversation in the panel first; the prompt goes only to that verified conversation and Location. Selections over 50,000 characters are rejected rather than truncated. The prompt asks OpenCode not to edit files, run shell commands, or change configuration.
- **Explain a stack trace:** click **Explain with OpenCode** beside a JVM exception in the console. To ask about just a few frames, select them in a console, log, or plain-text trace and choose **Explain Stack Trace with OpenCode**. The plugin excludes unrelated output, strips absolute frame paths, and redacts common credential assignments. The same verified-conversation rules apply.
- **Run an OpenCode command:** connect to OpenCode 2.x, then review and approve a project or global command under **Settings → Tools → OpenCode Web Panel → This Project → Custom Commands**. Open a conversation in that project and use **Tools → Run OpenCode Custom Command…** or the [editor and VCS Log menus](docs/user-guide.md#custom-commands).
- **Move the live panel:** choose **Move to Editor** or **Move to Tool Window**. The current session, draft, and browser state stay intact.
- **Respond from the IDE:** OpenCode notifications can appear as IDE notifications, including Allow/Deny actions for permission requests. The tool-window icon shows agent activity.
- **Adjust the panel:** open **Settings → Tools → OpenCode Web Panel**. Panel actions and shortcuts are remappable under **Settings → Keymap → OpenCode**.
- **Keep control after updates:** if an optional panel enhancement conflicts with an OpenCode update, disable it on the **Panel** settings tab and reload the page.

## Companion plugin: LLM Subscription Usage

**Settings → Tools → OpenCode Web Panel → Server → IntelliJ MCP** checks the running IDE endpoint against enabled entries in the global OpenCode configuration. Copy a compatible endpoint or refresh the status there. See [MCP setup](docs/user-guide.md#intellij-mcp) for the initial connection.

[LLM Subscription Usage](https://plugins.jetbrains.com/plugin/30690-openai-usage-quota) is optional. It provides subscription tools and can update existing IntelliJ MCP URLs when the port changes (IDE build 261+). When installed, **Open MCP URL Sync** opens its settings. Web Panel handles sandbox MCP access separately.

## Quick troubleshooting

- **OpenCode does not start:** check the error card and **View Log**, then verify the executable under **OpenCode Web Panel Settings**. Choose **Custom path** if auto-detection selected the wrong installation.
- **The panel is stuck or blank:** if it says **Reconnecting to OpenCode…**, give Shared Service a moment to recover with your draft intact. Otherwise try **Reload OpenCode Page**, then **Reconnect** for Shared Service or **Restart OpenCode Server** for Dedicated Server or Docker Sandbox.
- **Something changed after an OpenCode update:** disable the affected option on the **Panel** tab, reload, and report the issue with your OpenCode and plugin versions.

The [user guide](docs/user-guide.md#troubleshooting) covers shared-service connections, sandbox conflicts, proxies, and error reporting.

## Developer onboarding

The project uses **JDK 21** and the included Gradle wrapper.

```bash
./gradlew runIde        # launch a sandbox IDE with the plugin
./gradlew ktfmtFormat   # format Kotlin sources before committing
./gradlew check         # formatting, JVM/IntelliJ tests, and build checks
```

- Main sources: `src/main/kotlin/de/moritzf/opencodewebpanel`.
- Tests mirror the main packages under `src/test/kotlin`.
- Package layers, architecture rules, and project conventions are documented in [AGENTS.md](AGENTS.md).
- For real-browser/JCEF checks, use `./gradlew test -Pjcef` with a display and OpenCode installed. See the [development guide](docs/development.md) for compatibility gates, sandbox contract checks, and release verification.

## Documentation

- [User guide](docs/user-guide.md) — detailed settings, panel controls, runtimes, sandboxes, and troubleshooting.
- [Development guide](docs/development.md) — architecture, formatting, compatibility gates, CI, and validation.
- [Validation summary and retest steps](docs/validation-limitations.md) — tested targets, current boundaries, and how to retest.

## License and disclaimer

This project is licensed under the [MIT License](LICENSE).

This is an unofficial community plugin for OpenCode and is not affiliated with OpenCode. Please report plugin issues through [GitHub Issues](https://github.com/moritzfl/intellij-opencode-web-panel/issues).
