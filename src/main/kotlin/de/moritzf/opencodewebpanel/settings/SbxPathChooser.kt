package de.moritzf.opencodewebpanel.settings

import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.options.ConfigurationException
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths
import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxExtraMount
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

/** A modal chooser can outlive a workspace link. Verify the same root before and after it. */
internal class SbxPathChooser(
    private val project: Project,
    private val workspace: OpenCodeSettingsWorkspace,
    private val choose: (FileChooserDescriptor, VirtualFile) -> List<Path>,
) {
    private val root = workspace.root
    private val directory = root.toString()

    private fun <T> checked(action: () -> T) =
        project.withSettingsProgress("Checking Sandbox Paths", cancellable = true) {
            workspace.checkCurrent()
            action()
        }

    /**
     * Refresh outside the EDT and any read action. A missing selection falls back to the project.
     */
    private fun initialFile(path: Path): VirtualFile {
        val fs = LocalFileSystem.getInstance()
        return fs.refreshAndFindFileByNioFile(path)
            ?: (if (path != root) fs.refreshAndFindFileByNioFile(root) else null)
            ?: throw ConfigurationException("Cannot open the OpenCode directory: $root")
    }

    private fun portablePath(path: Path): String {
        val value =
            SbxCli.portableHostPath(
                path.toString(),
                directory,
                realPath = path.toRealPath().toString(),
            )
        if ('\n' in value || '\r' in value)
            throw ConfigurationException("Choose a path without line breaks.")
        return value
    }

    fun hosts(current: String, multiple: Boolean): List<String> {
        val host = SbxCli.withoutReadOnlySuffix(current)
        val start = checked {
            val path =
                try {
                    if (host.isBlank()) root else resolveHostPath(host, directory)
                } catch (_: IllegalArgumentException) {
                    // An invalid variable or path in the cell should still be replaceable.
                    root
                }
            initialFile(path)
        }
        val descriptor =
            FileChooserDescriptor(true, true, true, true, false, multiple)
                .withTitle(if (multiple) "Select Files or Folders to Mount" else "Select Host Path")
                .withDescription("Files and folders the sandbox may use besides the project.")
                .withShowHiddenFiles(true)
                .apply { isForcedToUseIdeaFileChooser = true }
        val chosen = choose(descriptor, start)
        if (chosen.isEmpty()) return emptyList()
        return checked {
            chosen.map {
                val path = portablePath(it)
                if (SbxCli.withoutReadOnlySuffix(path) != path)
                    throw ConfigurationException("Choose a path without the reserved :ro suffix.")
                if (host == current) path else "$path:ro"
            }
        }
    }

    fun kit(current: String): String? {
        val start = checked {
            val path =
                SbxCli.localKitPath(current, directory)?.takeIf { current.isNotBlank() }
                    ?: SbxLaunchSpec.projectControlDir(directory).takeIf { Files.isDirectory(it) }
                    ?: root
            initialFile(path)
        }
        val descriptor =
            object : FileChooserDescriptor(true, true, true, true, false, false) {
                    override fun validateSelectedFiles(files: Array<VirtualFile>) {
                        val paths = files.map { it.toNioPath() }
                        checked {
                            for (path in paths) {
                                val kit = SbxCli.kitPathForChosenFile(path)
                                if (SbxCli.localKitProblem(kit.toString(), directory) != null)
                                    throw ConfigurationException(
                                        "${path.fileName} is not a kit. Choose a kit folder, its spec.yaml or " +
                                            "spec.yml, or a kit ZIP file.",
                                    )
                            }
                        }
                    }
                }
                .withTitle("Select Kit")
                .withDescription(
                    "Choose a kit folder, its spec.yaml or spec.yml, or a kit ZIP file.",
                )
                .withShowHiddenFiles(true)
                .apply { isForcedToUseIdeaFileChooser = true }
        val chosen = choose(descriptor, start).firstOrNull() ?: return null
        return checked {
            val ref = portablePath(SbxCli.kitPathForChosenFile(chosen))
            if (SbxCli.parseLineList(ref) != listOf(ref))
                throw ConfigurationException("Choose a kit path without trailing whitespace.")
            SbxCli.localKitProblem(ref, directory)?.let { throw ConfigurationException(it) }
            ref
        }
    }

    fun workingDirectory(current: String): String? {
        val (folder, start) =
            checked {
                val folder = initialFile(root)
                val path = workingDirectoryOrNull(current)
                folder to if (path == null || path == root) folder else initialFile(path)
            }
        val descriptor =
            object : FileChooserDescriptor(false, true, false, false, false, false) {
                    override fun validateSelectedFiles(files: Array<VirtualFile>) {
                        val paths = files.map { it.toNioPath() }
                        checked { paths.forEach { relativeDirectory(it) } }
                    }
                }
                .withTitle("Select Working Directory")
                .withDescription(
                    "A folder inside the OpenCode directory. OpenCode starts there; the whole " +
                        "project stays mounted.",
                )
                .withShowHiddenFiles(true)
                .apply { isForcedToUseIdeaFileChooser = true }
        descriptor.withRoots(folder).withTreeRootVisible(true)
        val chosen = choose(descriptor, start).firstOrNull() ?: return null
        return checked {
            val relative = relativeDirectory(chosen)
            // Even setting the same text sends a remove/insert pair to the approval listener.
            if (
                OpenCodeHostPaths.relativeWorkingDirectory(current)?.normalize() ==
                    Path.of(relative).normalize() &&
                    workingDirectoryOrNull(current) == chosen.toRealPath()
            )
                null
            else relative
        }
    }

    private fun workingDirectoryOrNull(relative: String): Path? =
        try {
            OpenCodeHostPaths.workingDirectory(root, relative)
        } catch (_: IOException) {
            null
        }

    private fun relativeDirectory(chosen: Path): String {
        val relative = SbxCli.portableHostPath(chosen.toString(), directory, home = "")
        if (
            relative.startsWith("./") &&
                '\n' !in relative &&
                '\r' !in relative &&
                workingDirectoryOrNull(relative) == chosen.toRealPath()
        )
            return relative
        throw ConfigurationException("Choose an existing folder inside $directory.")
    }
}

internal fun resolveHostPath(host: String, directory: String): Path =
    Path.of(
        SbxCli.resolveExtraMounts(listOf(SbxExtraMount(host, "", false)), directory)
            .single()
            .hostPath,
    )
