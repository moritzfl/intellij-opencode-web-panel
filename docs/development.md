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

- Rune includes query-based navigation, timeline and Review diffs (working tree, branch, and last turn), file/code/external links, paste and file drops, persisted keybind remapping with Rune's chord grammar (IDE-dispatched shortcuts pause after Settings until panel reload), namespaced settings and Auto-Accept, native session-tab previews, response-model labels for unique plain-text responses, promotional-tip suppression, cursor mirroring, and chunk recovery.
- Solid-only stylesheet/DOM safeguards (the compact-layout patch, floating website button, and project-switch toast suppression) are not injected on Rune; its native canvas layout and permission UI stay intact.
- Home-row hover previews are not currently targeted. Review scope tracking follows selections in the current page; a persisted Rune scope is not guessed after reload.
- Real-browser gates cover both frontends; the headful JCEF integration lane currently covers Solid.

## Compatibility CI

The **OpenCode compatibility** GitHub Actions workflow runs every Monday and supports manual runs. It installs the latest stable OpenCode 1.x, the last Solid 2.x release (2.5.1), and the latest Rune 2.x release. Solid lanes check DOM markers, API contracts, browser behavior, real JCEF callbacks, browser replacement, editor transfers, and IDE clipboard delivery. A separate Rune lane checks API contracts, query routes, timeline and Review diff/edit targets, file/code/external links, paste/drop, native disclosure behavior, Rune's literal/named/multi-stroke keybind grammar and storage precedence, composer focus and busy Stop, Auto-Accept, settings mirroring, promotional storage, cursor/heartbeat callbacks, chunk recovery, early/late response labels with refresh and navigation cleanup, and path previews. Installed versions are logged on each run; skipped JCEF tests fail the Solid workflow.

Push and pull-request builds also check all three frontend lanes and a pinned 1.18 baseline. Ordinary `check` stays headless; run `./gradlew test -Pjcef` locally with a display and OpenCode installed. Use `-PlocalIdePath="/path/to/IntelliJ IDEA"` to test an installed IDE/JCEF version.

The **Docker Sandboxes compatibility** workflow checks sbx 0.51.0 (the minimum, the first release with Docker's v3 OpenCode kits) and the latest stable Docker release on pushes, pull requests, Mondays, and manual runs. It verifies the version gate and 12 consumed CLI command surfaces against the plugin's actual command builders, runs JSON-parser regressions (legacy envelopes and current arrays), and tests the standalone launcher. Release versions and CLI output are retained in the run artifacts.

```bash
./gradlew checkSbxContract                         # commands/flags, no Docker login needed
./gradlew checkSbxContract -PsbxLive=true          # also validate real JSON using production parsers
./gradlew checkSbxContract -PsbxExecutable=/path/to/sbx
bash scripts/check-sbx-launcher.sh
```

The live gate needs an existing Docker sign-in. It reads sandbox inventory, each sandbox's ports, policy, and diagnostics; sbx may start its daemon, but the gate does not create/start/remove VMs or change policy. Reports go to `build/sbx-contract`. Hosted CI checks CLI surface and recorded JSON fixtures, not authenticated runtime behavior. Empty inventories cannot verify populated row fields; repeat the live check with existing sandboxes after sbx updates. Last live JSON validation: **sbx 0.53.0** with Docker's OpenCode kits (1.18.31 and 2.3.0), macOS, 2026-11-13.

## Validation scope

See [Validation scope and remaining limitations](validation-limitations.md) for the evidence and accepted boundaries. Presence checks and unit tests do not prove real DOM behavior; injection and wire-contract changes require the appropriate live gates.

Repository: https://github.com/moritzfl/intellij-opencode-web-panel
