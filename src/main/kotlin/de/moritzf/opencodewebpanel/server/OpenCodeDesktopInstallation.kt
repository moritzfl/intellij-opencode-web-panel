package de.moritzf.opencodewebpanel.server

import com.intellij.util.text.VersionComparatorUtil
import java.io.File

/** Desktop ships the ordinary server CLI alongside its GUI. Never launch the GUI as a server. */
internal object OpenCodeDesktopInstallation {
    private const val APP_ID = "ai.opencode.desktop"
    private val channels =
        listOf(
            APP_ID to "OpenCode",
            "$APP_ID.beta" to "OpenCode Beta",
            "$APP_ID.dev" to "OpenCode Dev",
        )
    private val stagedVersion = Regex("""\d+\.\d+\.\d+(?:-[a-zA-Z0-9._-]+)?""")
    private val stagedArchitecture = Regex("""-(x64|arm64)$""")
    private val windowsLaunchers = channels.map { (_, name) -> "$name.exe" }
    private val linuxLaunchers =
        channels.map { (id, _) -> id } + listOf("ai.opencode", "opencode-desktop", "opencode")

    fun executableName(osName: String): String =
        if (osName.startsWith("Windows", ignoreCase = true)) "opencode-cli.exe" else "opencode-cli"

    fun executableDirectories(
        environment: Map<String, String>,
        osName: String,
        osArch: String,
        registeredWindowsInstalls: () -> List<File> = {
            OpenCodeWindowsDesktopRegistry.installDirectories(environment)
        },
    ): List<String> {
        fun env(key: String) =
            environment.entries
                .firstOrNull { it.key.equals(key, ignoreCase = true) }
                ?.value
                ?.takeIf { it.isNotBlank() }
                ?.let(::File)

        val home = env("HOME") ?: env("USERPROFILE")
        val directories =
            when {
                osName.startsWith("Windows", ignoreCase = true) -> {
                    val profile = env("USERPROFILE") ?: home
                    val local = env("LOCALAPPDATA") ?: profile?.resolve("AppData/Local")
                    val programs =
                        listOfNotNull(
                            local?.resolve("Programs"),
                            env("ProgramW6432"),
                            env("ProgramFiles"),
                            env("ProgramFiles(x86)"),
                        )
                    val defaults = channels.flatMap { (id, name) ->
                        programs.flatMap { listOf(it.resolve(id), it.resolve(name)) } +
                            listOfNotNull(local?.resolve(name))
                    }
                    // #56904 moved Electron installs out of their shared package-name directory.
                    val shared = programs.flatMap {
                        listOf(it.resolve("@opencodedesktop"), it.resolve("@opencode-aidesktop"))
                    }
                    val appData = env("APPDATA") ?: profile?.resolve("AppData/Roaming")
                    (registeredWindowsInstalls() + defaults + shared).flatMap(::windowsSidecars) +
                        stagedDirectories(appData, osArch)
                }
                osName.startsWith("Mac", ignoreCase = true) -> {
                    val applications =
                        listOfNotNull(home?.resolve("Applications"), File("/Applications"))
                    channels.flatMap { (_, name) ->
                        applications.flatMap { macSidecars(it.resolve("$name.app")) }
                    } + stagedDirectories(home?.resolve("Library/Application Support"), osArch)
                }
                osName.startsWith("Linux", ignoreCase = true) -> {
                    channels.map { (_, name) -> File("/opt/$name/resources") } +
                        stagedDirectories(
                            env("XDG_CONFIG_HOME") ?: home?.resolve(".config"),
                            osArch,
                        )
                }
                else -> emptyList()
            }
        return directories.map { it.path }.distinct()
    }

    private fun windowsSidecars(install: File): List<File> =
        listOf(install.resolve("resources"), install)

    private fun macSidecars(bundle: File): List<File> =
        listOf(bundle.resolve("Contents/Resources"), bundle.resolve("Contents/MacOS"))

    private fun stagedDirectories(appData: File?, osArch: String): List<File> {
        if (appData == null) return emptyList()
        val arch =
            when (osArch.lowercase()) {
                "aarch64",
                "arm64" -> "arm64"
                "amd64",
                "x86_64",
                "x64" -> "x64"
                else -> return emptyList()
            }
        return channels.flatMap { (id, _) ->
            appData
                .resolve("$id/cli")
                .listFiles()
                .orEmpty()
                .filter {
                    val suffix = stagedArchitecture.find(it.name)?.groupValues?.get(1)
                    it.isDirectory &&
                        (suffix == null || suffix == arch) &&
                        stagedVersion.matches(it.name.replace(stagedArchitecture, ""))
                }
                .sortedWith { left, right ->
                    VersionComparatorUtil.compare(
                            right.name.replace(stagedArchitecture, ""),
                            left.name.replace(stagedArchitecture, ""),
                        )
                        .takeIf { it != 0 } ?: right.name.compareTo(left.name)
                }
        }
    }

    fun isLauncher(file: File): Boolean {
        val resolved = runCatching { file.canonicalFile }.getOrDefault(file)
        if (resolved.isDirectory && resolved.name.endsWith(".app", ignoreCase = true)) return true
        if (!resolved.isFile) return false
        return launcherDirectories(resolved) != null
    }

    /** Supports a custom .app path and launchers/symlinks pointing into a Desktop install. */
    fun bundledExecutables(file: File, osName: String): List<File> {
        val resolved = runCatching { file.canonicalFile }.getOrDefault(file)
        val name = executableName(osName)
        val directories =
            if (resolved.name.endsWith(".app", ignoreCase = true)) macSidecars(resolved)
            else if (resolved.isFile) launcherDirectories(resolved).orEmpty() else emptyList()
        return directories.map { it.resolve(name) }
    }

    /** Null means a standalone executable; an empty list means a GUI with no accessible sidecar. */
    private fun launcherDirectories(file: File): List<File>? {
        val parent = file.parentFile ?: return null
        val name = file.name
        val bundle = parent.parentFile?.parentFile
        if (
            parent.name == "MacOS" &&
                parent.parentFile?.name == "Contents" &&
                bundle?.name?.endsWith(".app", ignoreCase = true) == true &&
                !name.equals("opencode-cli", ignoreCase = true) &&
                (channels.any { (_, product) -> bundle.name.equals("$product.app", true) } ||
                    macSidecars(bundle).any { it.resolve("opencode-cli").isFile })
        ) {
            return macSidecars(bundle)
        }
        if (name.startsWith("opencode-desktop-", true) && name.endsWith(".AppImage", true)) {
            return emptyList()
        }
        val resources = parent.resolve("resources")
        if (windowsLaunchers.any { it.equals(name, true) }) {
            if (
                resources.resolve("app.asar").isFile || resources.resolve("opencode-cli.exe").isFile
            ) {
                return listOf(resources)
            }
            // Tauri's sidecar and uninstaller are siblings of OpenCode.exe.
            if (
                parent.resolve("opencode-cli.exe").isFile || parent.resolve("uninstall.exe").isFile
            ) {
                return listOf(parent)
            }
        }
        if (
            name in linuxLaunchers &&
                (resources.resolve("app.asar").isFile || resources.resolve("opencode-cli").isFile)
        ) {
            return listOf(resources)
        }
        if (
            name == "OpenCode" &&
                (parent.resolve("opencode-cli").isFile ||
                    parent == File("/usr/bin") &&
                        File("/usr/share/applications/OpenCode.desktop").isFile)
        ) {
            return listOf(parent)
        }
        return null
    }
}
