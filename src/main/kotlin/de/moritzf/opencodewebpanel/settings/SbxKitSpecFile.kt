package de.moritzf.opencodewebpanel.settings

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.ReadonlyStatusHandler
import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.attribute.PosixFileAttributeView

/** One modal edit. Both the disk revision and any unsaved IDE document belong to this dialog. */
internal class SbxKitSpecFile(
    val project: Project,
    private val workspace: OpenCodeSettingsWorkspace,
    private val folder: Path,
    val adding: Boolean = false,
) {
    private data class Revision(
        val path: Path,
        val raw: String?,
        val document: Document? = null,
        val draft: String? = null,
    )

    val template =
        if (folder == SbxLaunchSpec.networkKitSpecPath(workspace.root.toString()).parent)
            SbxCli.networkKitTemplateYaml()
        else null
    private val original =
        project.withSettingsProgress("Opening Sandbox Kit", cancellable = true) { read() }
    val path = original.path
    val shownPath =
        SbxCli.portableHostPath(path.toString(), workspace.root.toString()).removePrefix("./")
    val text =
        original.draft
            ?: original.raw?.let { StringUtil.convertLineSeparators(it) }
            ?: checkNotNull(template)

    private fun read(): Revision {
        workspace.checkCurrent()
        val directory = SbxCli.resolvedMountPath(folder)
        if (template != null)
            check(directory == folder) {
                "Choose a project network kit folder without symbolic links."
            }
        // Re-evaluate both names: a new spec.yaml takes precedence over an edited spec.yml.
        val file =
            SbxCli.KIT_SPEC_NAMES.map(directory::resolve).firstOrNull {
                !Files.notExists(it, NOFOLLOW_LINKS)
            }
        if (file == null) {
            check(adding && template != null) { "No spec.yaml or spec.yml in $folder." }
            return Revision(directory.resolve(SbxCli.KIT_SPEC_NAMES.first()), null)
        }
        check(Files.isRegularFile(file, NOFOLLOW_LINKS)) {
            "Choose a regular kit descriptor without symbolic links: $file"
        }
        val raw = SbxLaunchSpec.readSpec(file) ?: error(SIZE_ERROR)
        val documents = FileDocumentManager.getInstance()
        val open =
            documents.unsavedDocuments.filter { document ->
                val tab = documents.getFile(document) ?: return@filter false
                if (!tab.isInLocalFileSystem || !tab.name.equals(file.fileName.toString(), true))
                    return@filter false
                try {
                    Files.isSameFile(tab.toNioPath(), file)
                } catch (_: NoSuchFileException) {
                    // An unrelated kit's unsaved tab may outlive its folder.
                    false
                }
            }
        check(open.size <= 1) { "Save the editor tabs for $file before editing the kit." }
        val document = open.singleOrNull()
        val draft =
            document?.immutableCharSequence?.let {
                check(it.length <= SbxLaunchSpec.MAX_SPEC_BYTES) { SIZE_ERROR }
                it.toString().also { text -> diskText(text, raw) }
            }
        return Revision(file, raw, document, draft)
    }

    private fun checkUnchanged() {
        check(!project.isDisposed && read() == original) {
            "The kit changed. Copy your edits, then reopen the kit to review the changes."
        }
    }

    private fun diskText(edited: String, original: String?): String {
        check(edited.length <= SbxLaunchSpec.MAX_SPEC_BYTES) { SIZE_ERROR }
        val raw =
            if (original?.contains("\r\n") == true) StringUtil.convertLineSeparators(edited, "\r\n")
            else edited
        check(raw.toByteArray().size <= SbxLaunchSpec.MAX_SPEC_BYTES) { SIZE_ERROR }
        return raw
    }

    fun save(edited: String) {
        val document = original.document
        if (document != null) {
            check(ReadonlyStatusHandler.ensureDocumentWritable(project, document)) {
                "The kit is read-only."
            }
        }
        project.withSettingsProgress("Saving Sandbox Kit") {
            checkUnchanged()
            val raw = diskText(edited, original.raw)
            if (document != null) return@withSettingsProgress
            if (original.raw == null) {
                Files.createDirectories(path.parent)
                checkUnchanged()
                Files.writeString(path, raw, CREATE_NEW)
            } else if (raw != original.raw) {
                check(Files.isWritable(path)) { "The kit is read-only." }
                SbxLaunchSpec.replaceFile(path, raw) { temporary ->
                    Files.getFileAttributeView(
                            path,
                            PosixFileAttributeView::class.java,
                            NOFOLLOW_LINKS,
                        )
                        ?.readAttributes()
                        ?.permissions()
                        ?.let { Files.setPosixFilePermissions(temporary, it) }
                    checkUnchanged()
                }
            }
        }
        if (document != null) {
            // Only the platform's document write and save need to run on the EDT.
            val documents = FileDocumentManager.getInstance()
            WriteCommandAction.runWriteCommandAction(project) {
                check(documents.isDocumentUnsaved(document) && document.text == text) {
                    "The editor changed. Copy your edits and reopen the kit."
                }
                document.setText(edited)
                documents.saveDocumentAsIs(document)
            }
            check(!documents.isDocumentUnsaved(document)) {
                "Check the open editor tab. The IDE could not save the kit."
            }
        } else if (original.raw == null) {
            SbxLaunchSpec.refreshIdeFiles(workspace.root.toString())
        } else {
            SbxLaunchSpec.refreshIdePaths(
                listOf(path, folder.resolve(path.fileName)).distinct(),
                recursive = false,
            )
        }
    }

    companion object {
        private const val SIZE_ERROR =
            "The kit descriptor exceeds 1 MiB. Shorten it or edit it outside Settings."

        /** sbx refuses to combine Docker's v3 OpenCode kits with v1/v2 mixins. */
        fun schemaProblem(text: CharSequence): String? =
            if (SCHEMA_V3.containsMatchIn(text)) null
            else "Docker's OpenCode kits only combine with kits of schemaVersion: \"3\"."

        private val SCHEMA_V3 = Regex("""(?m)^schemaVersion:\s*["']?3["']?\s*(#.*)?$""")
    }
}
