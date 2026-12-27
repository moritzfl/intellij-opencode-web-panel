package de.moritzf.opencodewebpanel.features

import com.intellij.openapi.actionSystem.ActionGroup
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.CommonDataKeys
import com.intellij.openapi.actionSystem.DataKey
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.util.Key
import com.intellij.openapi.vfs.VirtualFile
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandContext
import de.moritzf.opencodewebpanel.server.OpenCodeSessionCommand
import java.io.File

/** One popup owns the same selection and conversation for shortcuts and the full chooser. */
internal class OpenCodeCommandInvocation(
    val target: OpenCodePromptTargetSnapshot,
    val contexts: Set<String>,
    val arguments: String,
    val file: OpenCodeProjectFile? = null,
)

internal class OpenCodeContextCustomCommandActionGroup :
    ActionGroup("OpenCode Custom Commands", true), DumbAware {
    override fun update(e: AnActionEvent) {
        e.presentation.isHideGroupIfEmpty = true
        e.presentation.isEnabledAndVisible = getChildren(e).isNotEmpty()
    }

    override fun getChildren(e: AnActionEvent?): Array<AnAction> {
        val project = e?.project ?: return emptyArray()
        val target = e.commandMenuTarget() ?: return emptyArray()
        return e.updateSession.sharedData(CHILDREN) {
            val sources = target.commandSources(project) ?: return@sharedData emptyArray()
            val invocation =
                invocation(e, target, sources.directory.toString())
                    ?: return@sharedData emptyArray()
            // Read only until we know the menu overflows. The dialog offers speed search over
            // every eligible command and loads its own fresh definitions on the worker.
            sources
                .approvedCommands(project, invocation.contexts)
                .take(MAX_SHORTCUTS + 1)
                .mapIndexed { index, command ->
                    OpenCodeRunCustomCommandAction(
                        invocation,
                        command.takeIf { index < MAX_SHORTCUTS },
                    )
                }
                .toList()
                .toTypedArray<AnAction>()
        }
    }

    override fun getActionUpdateThread() = ActionUpdateThread.BGT

    private fun invocation(
        e: AnActionEvent,
        target: OpenCodePromptTargetSnapshot,
        directory: String,
    ): OpenCodeCommandInvocation? {
        if (e.place != ActionPlaces.EDITOR_POPUP) {
            val hashes = vcsCommitArguments(e, directory) ?: return null
            return OpenCodeCommandInvocation(
                target,
                setOf(OpenCodeCustomCommandContext.VCS_HISTORY),
                hashes,
            )
        }
        val editor = e.getData(CommonDataKeys.EDITOR) ?: return null
        val file = e.openCodeEditorFile(editor) ?: return null
        val source =
            OpenCodeProjectFile.capture(
                File(file.path),
                directory,
                target.connection.sandboxShadowedRoots,
            ) ?: return null
        val arguments =
            if (editor.selectionModel.hasSelection(true)) {
                editor.boundedSelection(OpenCodeSessionCommand.MAX_ARGUMENT_CHARS) ?: return null
            } else source.reference
        val contexts = buildSet {
            add(OpenCodeCustomCommandContext.EDITOR)
            if (file.extension.equals("md", true) || file.extension.equals("markdown", true)) {
                add(OpenCodeCustomCommandContext.EDITOR_MARKDOWN)
            }
        }
        return OpenCodeCommandInvocation(target, contexts, arguments, source)
    }

    /**
     * VCS Log is optional. Invoke its public interfaces, even for private selection
     * implementations.
     */
    @Suppress("UNCHECKED_CAST")
    private fun vcsCommitArguments(e: AnActionEvent, directory: String): String? {
        return try {
            val keys = Class.forName("com.intellij.vcs.log.VcsLogDataKeys")
            val key = keys.getField("VCS_LOG_COMMIT_SELECTION").get(null) as DataKey<Any>
            val selection = e.getData(key) ?: return null
            val api = Class.forName("com.intellij.vcs.log.VcsLogCommitSelection")
            val rows = api.getMethod("getRows").invoke(selection) as? IntArray ?: return null
            if (rows.size !in 1..MAX_COMMITS) return null
            val commits = api.getMethod("getCommits").invoke(selection) as? List<*> ?: return null
            if (commits.size != rows.size) return null
            val commitId = Class.forName("com.intellij.vcs.log.CommitId")
            val getHash = commitId.getMethod("getHash")
            val getRoot = commitId.getMethod("getRoot")
            val asString = Class.forName("com.intellij.vcs.log.Hash").getMethod("asString")
            val selected = commits.map { commit ->
                val root = getRoot.invoke(commit) as? VirtualFile ?: return null
                if (!root.isValid || !root.isDirectory || !root.isInLocalFileSystem) return null
                val hash = asString.invoke(getHash.invoke(commit)) as? String ?: return null
                root.path to hash
            }
            vcsCustomCommandArguments(selected, directory)
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    private companion object {
        const val MAX_SHORTCUTS = 8
        const val MAX_COMMITS = 100
        val CHILDREN = Key.create<Array<AnAction>>("OpenCodeWebPanel.contextCommands")
    }
}

private val COMMIT_HASH = Regex("[0-9a-fA-F]{4,64}")

internal fun vcsCustomCommandArguments(
    commits: List<Pair<String, String>>,
    directory: String,
): String? {
    val root = commits.firstOrNull()?.first ?: return null
    if (
        root.isBlank() || commits.any { (path, hash) -> path != root || !COMMIT_HASH.matches(hash) }
    )
        return null
    if (OpenCodeForeignSessionPolicy.isForeign(root, directory)) return null
    return commits.joinToString(" ") { it.second }
}
