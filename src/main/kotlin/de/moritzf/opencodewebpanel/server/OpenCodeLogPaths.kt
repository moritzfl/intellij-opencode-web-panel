package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.project.Project
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

internal object OpenCodeLogPaths {
    fun serverDirectory(): Path = root().resolve("server")

    fun serverPath(backend: OpenCodeServerBackend?): Path =
        backend?.getCurrentServerLogFile() ?: serverDirectory()

    fun navigationDirectory(): Path = root().resolve("navigation")

    fun navigationFile(project: Project): Path? {
        val location = project.basePath ?: project.projectFilePath ?: return null
        val path = Path.of(location).toAbsolutePath().normalize().toString()
        val hash = MessageDigest.getInstance("SHA-256").digest(path.toByteArray())
        return navigationDirectory()
            .resolve("navigation-misses-${HexFormat.of().formatHex(hash, 0, 16)}.jsonl")
    }

    private fun root(): Path = Path.of(PathManager.getLogPath(), "opencode-web-panel")
}
