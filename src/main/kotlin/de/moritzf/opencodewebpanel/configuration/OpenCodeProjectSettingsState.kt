package de.moritzf.opencodewebpanel.configuration

import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.Service
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project

/** Drive, UNC and portable relative paths accept Windows separators. A POSIX bind is literal. */
internal fun portablePathSeparators(path: String): String =
    if (path.startsWith('/') && !path.startsWith("//")) path else path.replace('\\', '/')

// Shareable .idea file for team-visible project settings (custom OpenCode directory, XML port
// fallback). Path-macro substitution keeps project-relative paths portable. getState() is null
// while those stay at defaults so a one-shot in-memory port-import flag cannot create the file.
@State(
    name = "OpenCodeWebPanelProjectSettings",
    storages = [Storage("opencode-web-panel-project.xml")],
)
@Service(Service.Level.PROJECT)
class OpenCodeProjectSettingsState : PersistentStateComponent<OpenCodeProjectSettingsState> {
    var projectDirectoryMode: String = OpenCodeProjectDirectoryMode.AUTO.name
    var openCodeProjectDirectory: String = ""
    var portMode: String = OpenCodePortMode.AUTO.name
    var fixedPort: Int = OpenCodeSettingsState.DEFAULT_FIXED_PORT
    var portImportedFromApplication: Boolean = false
    private var legacyPortMode: OpenCodePortMode? = null

    override fun getState(): OpenCodeProjectSettingsState? {
        return if (hasShareableSettings()) this else null
    }

    private fun hasShareableSettings(): Boolean {
        return projectDirectoryModeValue() != OpenCodeProjectDirectoryMode.AUTO ||
            portModeValue() != OpenCodePortMode.AUTO ||
            // An explicit switch to Auto must survive the next legacy import, even for port 4096.
            legacyPortMode == OpenCodePortMode.FIXED
    }

    override fun loadState(state: OpenCodeProjectSettingsState) {
        projectDirectoryMode =
            OpenCodeProjectDirectoryMode.fromStorageValue(state.projectDirectoryMode).name
        openCodeProjectDirectory = sanitizeProjectDirectory(state.openCodeProjectDirectory)
        portMode = OpenCodePortMode.fromStorageValue(state.portMode).name
        fixedPort = OpenCodeSettingsState.sanitizePort(state.fixedPort)
        portImportedFromApplication = state.portImportedFromApplication
        legacyPortMode = null
    }

    fun projectDirectoryModeValue(): OpenCodeProjectDirectoryMode {
        return OpenCodeProjectDirectoryMode.fromStorageValue(projectDirectoryMode)
    }

    fun portModeValue(): OpenCodePortMode = OpenCodePortMode.fromStorageValue(portMode)

    fun portArgument(): String {
        return when (portModeValue()) {
            OpenCodePortMode.AUTO -> OpenCodeSettingsState.DYNAMIC_PORT
            OpenCodePortMode.FIXED -> OpenCodeSettingsState.sanitizePort(fixedPort).toString()
        }
    }

    fun hostPortOrNull(): Int? {
        return if (portModeValue() == OpenCodePortMode.FIXED) {
            OpenCodeSettingsState.sanitizePort(fixedPort)
        } else {
            null
        }
    }

    private fun importLegacyApplicationPortIfNeeded() {
        synchronized(this) {
            if (legacyPortMode != null) return
            val app = OpenCodeSettingsState.getInstance()
            legacyPortMode = app.portModeValue()
            if (portImportedFromApplication) return
            if (
                portModeValue() == OpenCodePortMode.AUTO &&
                    OpenCodeSettingsState.sanitizePort(fixedPort) ==
                        OpenCodeSettingsState.DEFAULT_FIXED_PORT
            ) {
                portMode = app.portMode
                fixedPort = OpenCodeSettingsState.sanitizePort(app.fixedPort)
            }
            portImportedFromApplication = true
        }
    }

    fun effectiveProjectDirectory(ideProjectBasePath: String?): String? {
        return when (projectDirectoryModeValue()) {
            OpenCodeProjectDirectoryMode.AUTO -> autoDetectedProjectDirectory(ideProjectBasePath)
            OpenCodeProjectDirectoryMode.CUSTOM ->
                openCodeProjectDirectory
                    .ifBlank { autoDetectedProjectDirectory(ideProjectBasePath).orEmpty() }
                    .ifBlank { null }
        }
    }

    companion object {
        fun getInstance(project: Project): OpenCodeProjectSettingsState {
            val state = project.getService(OpenCodeProjectSettingsState::class.java)
            state.importLegacyApplicationPortIfNeeded()
            return state
        }

        fun sanitizeProjectDirectory(directory: String?): String {
            return portablePathSeparators(directory?.trim().orEmpty())
        }

        fun autoDetectedProjectDirectory(ideProjectBasePath: String?): String? {
            return ideProjectBasePath?.ifBlank { null }
        }
    }
}

enum class OpenCodeProjectDirectoryMode {
    AUTO,
    CUSTOM;

    companion object {
        fun fromStorageValue(value: String?): OpenCodeProjectDirectoryMode {
            return entries.firstOrNull { it.name == value } ?: AUTO
        }
    }
}
