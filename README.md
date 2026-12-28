# OpenCode Web Panel

[![Marketplace version](https://img.shields.io/jetbrains/plugin/v/32384?style=flat&label=version)](https://plugins.jetbrains.com/plugin/32384)
[![Marketplace downloads](https://img.shields.io/jetbrains/plugin/d/32384?style=flat&label=downloads)](https://plugins.jetbrains.com/plugin/32384)
[![Marketplace rating](https://img.shields.io/jetbrains/plugin/r/rating/32384?style=flat&label=rating)](https://plugins.jetbrains.com/plugin/32384)
[![GitHub stars](https://img.shields.io/github/stars/moritzfl/intellij-opencode-web-panel?style=flat&logo=github&label=stars)](https://github.com/moritzfl/intellij-opencode-web-panel/stargazers)

[Get it on JetBrains Marketplace](https://plugins.jetbrains.com/plugin/32384) · [Report an issue](https://github.com/moritzfl/intellij-opencode-web-panel/issues)

<!-- Plugin description -->

OpenCode Web Panel puts the official OpenCode web UI directly inside JetBrains IDEs. Chat with OpenCode beside your code, keep sessions focused on the current project, and open files or diffs in the editor without switching to a terminal or standalone browser.

### Why use it

- **Bring context into chat:** add files and selected lines to an unsent draft, or ask OpenCode to explain code, documentation, or a JVM exception in the current conversation.
- **Use your OpenCode commands:** review and approve project or global commands on OpenCode 2.x, then run them from Tools, the editor, or the VCS Log.
- **Work with your project:** open file links, code references, and diffs in the IDE.
- **Move without losing work:** switch between the tool window and an editor while keeping the current session and draft.
- **Choose your runtime:** use Host CLI or an optional per-project Docker Sandbox.
- **Stay informed:** see agent status and IDE notifications, including permission requests.

<!-- Plugin description end -->

![OpenCode Web Panel showing an OpenCode chat beside a JetBrains editor](docs/opencode-web-panel.png)

*OpenCode beside your code: project-aware chat, IDE navigation, and a live panel that moves between the tool window and an editor tab.*

## Requirements

- A JetBrains IDE **2025.3 or later** with the embedded Chromium browser (JCEF) available.
- **OpenCode 1.x (1.18+) or CLI 2.x**, or **OpenCode Desktop 2.2+** with its bundled CLI. Older Desktop installations may need a separate CLI; see the [user guide](docs/user-guide.md#requirements).
- Optional: **Docker Sandboxes** (`sbx`; minimum enforced version in `SbxCli.MINIMUM_SBX_VERSION`) if you want an isolated per-project runtime.

## Install and start

1. Install **OpenCode Web Panel** from **Settings/Preferences → Plugins → Marketplace**, or [download it from JetBrains Marketplace](https://plugins.jetbrains.com/plugin/32384/versions) and choose **Install Plugin from Disk…**.
2. Install a supported OpenCode CLI or Desktop version (see **Requirements**).
3. Open a project in your JetBrains IDE.
4. Click the **OpenCode** tool window on the right sidebar and start chatting.

The panel authenticates the embedded web UI automatically and opens the configured project directory. Host CLI is the default runtime. For an isolated runtime, choose **Docker Sandbox** under **Settings → Tools → OpenCode Web Panel → This Project → Runtime**.

See the [user guide](docs/user-guide.md) for runtime choices, detailed settings, shortcuts, sandbox setup, and troubleshooting.

## Everyday use

- **Navigate in the IDE:** click a file or code reference to open the editor, a change to open the diff viewer, or a folder to reveal it in Project View. Hold **Alt**, **Ctrl** or **Cmd** while clicking to use OpenCode’s own preview or folder expansion. Web links open in your system browser.
- **Add context to chat:** use the editor, editor tab, or Project View menu to append files or a selected snippet to your unsent draft. You can also drag or paste files into chat.
- **Explain a selection:** open a conversation for this project, then right-click selected code or documentation and choose **Explain Selection with OpenCode**. This sends a prompt immediately after the panel verifies the conversation and working directory.
- **Explain a stack trace:** click **Explain with OpenCode** beside a JVM exception in the console. To ask about specific frames, select them in a console, log, or plain-text trace and choose **Explain Stack Trace with OpenCode**. See [what gets sent and the size limits](docs/user-guide.md#explain-code-documentation-or-errors).
- **Run an OpenCode command:** connect to OpenCode 2.x, then review and approve a project or global command under **Settings → Tools → OpenCode Web Panel → This Project → Custom Commands**. Open a conversation in that project and use **Tools → Run OpenCode Custom Command…** or the [editor and VCS Log menus](docs/user-guide.md#custom-commands).
- **Move the live panel:** choose **Move to Editor** or **Move to Tool Window**. The current session, draft, and browser state stay intact.
- **Review permissions:** choose **Review permission…** in an IDE notification to see the requested access and any proposed project rule before you decide. **Show in OpenCode** opens the conversation. The tool-window icon shows agent activity.
- **Adjust the panel:** open **Settings → Tools → OpenCode Web Panel**. Panel actions and shortcuts are remappable under **Settings → Keymap → OpenCode**.
- **Keep control after updates:** if an optional panel enhancement conflicts with an OpenCode update, disable it on the **Panel** settings tab and reload the page.

## IntelliJ MCP and the optional companion plugin

**Settings → Tools → OpenCode Web Panel → Server → IntelliJ MCP** checks the IDE endpoint against your global OpenCode configuration. OpenCode 2.x requires Streamable HTTP (IDE 2026.1+). See [MCP setup](docs/user-guide.md#intellij-mcp) to enable the server, copy its URL and check the connection.

Docker Sandbox access is a separate [project setting](docs/user-guide.md#sandbox-access-to-intellij-mcp), off by default. Allow it only for a trusted sandbox. Any process in that sandbox can reach the IDE port, and exposed tools can edit open projects and run commands.

[LLM Subscription Usage](https://plugins.jetbrains.com/plugin/30690-llm-subscription-usage) is optional. It provides subscription tools and can update existing IntelliJ MCP URLs when the port changes (IDE 2026.1+). If installed, choose **LLM Subscription Usage settings…**, then **MCP URL Sync**.

## Quick troubleshooting

- **OpenCode does not start:** check the error card and **View Log**, then verify the executable under **OpenCode Web Panel Settings**. Choose **Custom path** if auto-detection selected the wrong installation.
- **The panel is stuck or blank:** if it says **Reconnecting to OpenCode…**, give Shared Service a moment to recover with your draft intact. After a browser crash, choose **Retry** to reopen the browser while keeping the server running. If the page is still visible, copy your draft before using **Reload OpenCode Page**.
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
