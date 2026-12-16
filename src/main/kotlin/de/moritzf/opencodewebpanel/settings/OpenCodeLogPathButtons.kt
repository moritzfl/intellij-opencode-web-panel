package de.moritzf.opencodewebpanel.settings

import com.intellij.icons.AllIcons
import com.intellij.ide.DataManager
import com.intellij.ide.actions.RevealFileAction
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.SystemInfo
import de.moritzf.opencodewebpanel.server.OpenCodeLogPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackendRegistry
import de.moritzf.opencodewebpanel.ui.OpenCodeCopyButton
import java.awt.datatransfer.StringSelection
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import javax.swing.JButton

internal class OpenCodeLogPathButtons(
    name: String,
    private val project: Project?,
    private val resolvePath: (Project?) -> Path,
) {
    val copyButton: JButton =
        OpenCodeCopyButton("Copy $name path").apply {
            toolTipText = "Copy the $name file path, or the log folder if no file path is available"
            addActionListener {
                val modality = ModalityState.stateForComponent(this)
                withLogPath(this) { path ->
                    ApplicationManager.getApplication()
                        .invokeLater(
                            {
                                CopyPasteManager.getInstance()
                                    .setContents(StringSelection(path.toString()))
                                copied()
                            },
                            modality,
                        )
                }
            }
        }

    private val fileManager =
        when {
            SystemInfo.isMac -> "Finder"
            SystemInfo.isWindows -> "File Explorer"
            else -> "File Manager"
        }

    val revealButton =
        JButton("Reveal in $fileManager", AllIcons.Nodes.Folder).apply {
            toolTipText = "Show the $name in $fileManager, or open the nearest existing folder"
            accessibleContext.accessibleName = "Reveal $name in $fileManager"
            addActionListener {
                withLogPath(this) { path ->
                    val selectFile: ((Path) -> Unit)? =
                        if (RevealFileAction.isSupported()) RevealFileAction::openFile else null
                    revealLogPath(path, selectFile, RevealFileAction::openDirectory)
                }
            }
        }

    private fun withLogPath(button: JButton, action: (Path) -> Unit) {
        val owner =
            project
                ?: CommonDataKeys.PROJECT.getData(DataManager.getInstance().getDataContext(button))
        ApplicationManager.getApplication().executeOnPooledThread {
            action(resolvePath(owner?.takeUnless { it.isDisposed || it.isDefault }))
        }
    }

    companion object {
        fun server(project: Project? = null): OpenCodeLogPathButtons =
            OpenCodeLogPathButtons("server log", project) { owner ->
                val backend = owner?.let {
                    OpenCodeServerBackendRegistry.getInstance().backendFor(it)
                }
                OpenCodeLogPaths.serverPath(backend)
            }

        fun navigation(): OpenCodeLogPathButtons =
            OpenCodeLogPathButtons("navigation log", null) { owner ->
                owner?.let(OpenCodeLogPaths::navigationFile)
                    ?: OpenCodeLogPaths.navigationDirectory()
            }
    }
}

internal fun revealLogPath(
    path: Path,
    selectFile: ((Path) -> Unit)?,
    openDirectory: (Path) -> Unit,
) {
    if (selectFile != null && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
        selectFile(path)
    } else {
        // Logs and their folders are created lazily. Don't create either just to reveal them.
        generateSequence(path) { it.parent }
            .firstOrNull { Files.isDirectory(it) }
            ?.let(openDirectory)
    }
}
