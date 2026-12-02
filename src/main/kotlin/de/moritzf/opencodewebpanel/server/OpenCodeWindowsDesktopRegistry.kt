package de.moritzf.opencodewebpanel.server

import com.intellij.execution.configurations.GeneralCommandLine
import com.intellij.execution.process.CapturingProcessHandler
import com.intellij.openapi.util.SystemInfoRt
import java.io.File
import java.util.Base64

/** Electron and Tauri NSIS installers record their selected install directories in the registry. */
internal object OpenCodeWindowsDesktopRegistry {
    private const val UNINSTALL = """Software\Microsoft\Windows\CurrentVersion\Uninstall"""
    // Electron Builder derives these UUIDv5 keys from the stable, beta and dev app IDs.
    private val keys =
        listOf(
            """Software\d074f30d-5f88-5885-b075-be1348cc7676""",
            "$UNINSTALL\\OpenCode",
            """Software\2e1ed2cc-b17a-5964-94e2-e2fb97abadd2""",
            "$UNINSTALL\\OpenCode Beta",
            """Software\b82a3793-6cb8-5d2a-9ed8-4e6f2297ac4b""",
            "$UNINSTALL\\OpenCode Dev",
        )

    fun installDirectories(environment: Map<String, String>): List<File> {
        if (!SystemInfoRt.isWindows) return emptyList()
        val systemRoot =
            environment.entries.firstOrNull { it.key.equals("SystemRoot", true) }?.value
                ?: return emptyList()
        val powerShell = File(systemRoot, "System32/WindowsPowerShell/v1.0/powershell.exe")
        if (!powerShell.isAbsolute || !powerShell.isFile) return emptyList()
        val keyList = keys.joinToString(", ") { "'$it'" }
        val script =
            """
            [Console]::OutputEncoding = [Text.UTF8Encoding]::new(${'$'}false)
            foreach (${'$'}key in $keyList) {
              foreach (${'$'}hive in 'CurrentUser', 'LocalMachine') {
                foreach (${'$'}view in 'Registry64', 'Registry32') {
                  try {
                    ${'$'}root = [Microsoft.Win32.RegistryKey]::OpenBaseKey(${'$'}hive, ${'$'}view)
                    try {
                      ${'$'}entry = ${'$'}root.OpenSubKey(${'$'}key)
                      if (${'$'}null -ne ${'$'}entry) {
                        try {
                          ${'$'}location = ${'$'}entry.GetValue('InstallLocation')
                          if (${'$'}location -is [string]) { [Console]::WriteLine(${'$'}location) }
                        } finally { ${'$'}entry.Dispose() }
                      }
                    } finally { ${'$'}root.Dispose() }
                  } catch {}
                }
              }
            }
            """
                .trimIndent()
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val command =
            GeneralCommandLine(
                    powerShell.path,
                    "-NoLogo",
                    "-NoProfile",
                    "-NonInteractive",
                    "-EncodedCommand",
                    encoded,
                )
                .withCharset(Charsets.UTF_8)
        val output =
            runCatching { CapturingProcessHandler(command).runProcess(3_000, true) }.getOrNull()
                ?: return emptyList()
        if (output.isTimeout || output.exitCode != 0) return emptyList()
        return output.stdout
            .lineSequence()
            .map { File(it.trim().trim('"')) }
            .filter { it.isAbsolute && it.isDirectory }
            .distinct()
            .toList()
    }
}
