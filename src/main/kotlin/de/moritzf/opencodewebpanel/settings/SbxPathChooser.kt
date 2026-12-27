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
import java.nio.file.Files
import java.nio.file.Path

/** A modal chooser can outlive a workspace link. Verify the same root before and after it. */
internal class SbxPathChooser(
    private val project: Project,
    private val workspace: OpenCodeSettingsWorkspace,
    private val choose: (FileChooserDescriptor, Path?) -> List<Path>,
) {
    private val root = workspace.root
    private val directory = root.toString()

    private fun <T> checked(action: () -> T) =
        project.withSettingsProgress("Checking Sandbox Paths", cancellable = true) {
            workspace.checkCurrent()
            action()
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
            if (host.isBlank()) root
            else
                runCatching {
                        Path.of(
                            SbxCli.resolveExtraMounts(
                                    listOf(SbxExtraMount(host, "", false)),
                                    directory,
                                )
                                .single()
                                .hostPath,
                        )
                    }
                    .getOrDefault(root)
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
            SbxCli.localKitPath(current, directory)?.takeIf { current.isNotBlank() }
                ?: SbxLaunchSpec.projectControlDir(directory).takeIf { Files.isDirectory(it) }
                ?: root
        }
        val descriptor =
            object : FileChooserDescriptor(true, true, true, true, false, false) {
                    override fun validateSelectedFiles(files: Array<VirtualFile>) {
                        for (file in files) {
                            val usable =
                                if (file.isDirectory)
                                    SbxCli.KIT_SPEC_NAMES.any {
                                        file.findChild(it)?.isDirectory == false
                                    }
                                else
                                    file.name in SbxCli.KIT_SPEC_NAMES ||
                                        SbxCli.isKitArchive(file.toNioPath())
                            if (!usable)
                                throw ConfigurationException(
                                    "${file.name} is not a kit. Choose a kit folder, its spec.yaml or " +
                                        "spec.yml, or a kit ZIP file.",
                                )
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
        val start = checked {
            runCatching { OpenCodeHostPaths.workingDirectory(root, current) }.getOrNull()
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
        val folder =
            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)
                ?: throw ConfigurationException("Cannot open the OpenCode directory: $root")
        descriptor.withRoots(folder).withTreeRootVisible(true)
        val chosen = choose(descriptor, start ?: root).firstOrNull() ?: return null
        return checked {
            val relative = relativeDirectory(chosen)
            // Even setting the same text sends a remove/insert pair to the approval listener.
            if (
                start != null &&
                    chosen.toRealPath() == start &&
                    Path.of(current).normalize() == Path.of(relative).normalize()
            )
                null
            else relative
        }
    }

    private fun relativeDirectory(chosen: Path): String {
        val relative = SbxCli.portableHostPath(chosen.toString(), directory, home = "")
        if (
            relative.startsWith("./") &&
                '\n' !in relative &&
                '\r' !in relative &&
                runCatching {
                        OpenCodeHostPaths.workingDirectory(root, relative) == chosen.toRealPath()
                    }
                    .getOrDefault(false)
        )
            return relative
        throw ConfigurationException("Choose an existing folder inside $directory.")
    }
}
