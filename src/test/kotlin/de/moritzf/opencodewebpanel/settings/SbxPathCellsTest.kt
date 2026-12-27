package de.moritzf.opencodewebpanel.settings

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.ApplicationRule
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.ui.EditorTextField
import de.moritzf.opencodewebpanel.server.SbxCli
import de.moritzf.opencodewebpanel.server.SbxLaunchSpec
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.Action
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.SwingUtilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SbxPathCellsTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val temp = TemporaryFolder()

    private val root
        get() = temp.root.toPath().toRealPath()

    private val networkSpec
        get() = SbxLaunchSpec.networkKitSpecPath(root.toString())

    private fun open(spec: Path, adding: Boolean = false, selected: Path = root) =
        SbxKitSpecFile(
            ProjectManager.getInstance().defaultProject,
            OpenCodeSettingsWorkspace(selected.toString(), root),
            spec.parent,
            adding,
        )

    @Test
    fun oneClickSelectsARowAndADoubleClickOrTypingEditsIt() {
        SwingUtilities.invokeAndWait {
            val editor = SbxBrowsePathCellEditor("placeholder") { null }
            val table = JTable()
            fun click(count: Int) =
                MouseEvent(table, MouseEvent.MOUSE_PRESSED, 0L, 0, 1, 1, count, false)
            assertFalse(editor.isCellEditable(click(1)))
            assertTrue(editor.isCellEditable(click(2)))
            assertTrue(
                editor.isCellEditable(
                    KeyEvent(table, KeyEvent.KEY_PRESSED, 0L, 0, KeyEvent.VK_A, 'a'),
                ),
            )
            assertTrue("A new row starts editing without an event", editor.isCellEditable(null))
        }
    }

    @Test
    fun aPickedPathIsCommittedAndWrittenWithForwardSlashes() {
        SwingUtilities.invokeAndWait {
            var asked: String? = null
            val editor =
                SbxBrowsePathCellEditor("placeholder") { current ->
                    asked = current
                    "./kits/tools"
                }
            val field =
                editor.getTableCellEditorComponent(JTable(1, 1), "./old", false, 0, 0)
                    as TextFieldWithBrowseButton
            var stopped = 0
            editor.addCellEditorListener(
                object : javax.swing.event.CellEditorListener {
                    override fun editingStopped(event: javax.swing.event.ChangeEvent) {
                        stopped++
                    }

                    override fun editingCanceled(event: javax.swing.event.ChangeEvent) = Unit
                },
            )
            field.browse()
            assertEquals("The chooser starts from the cell's text", "./old", asked)
            assertEquals("./kits/tools", editor.cellEditorValue)
            assertEquals("Picking a path ends the edit", 1, stopped)
            field.text = "C:\\kits\\tools"
            assertEquals("C:/kits/tools", editor.cellEditorValue)
            field.text = "~/kits/tools"
            assertEquals("~/kits/tools", editor.cellEditorValue)
        }
    }

    // The test peer exposes its underlying button even when the real LAF uses an inline extension.
    @Suppress("DEPRECATION") private fun TextFieldWithBrowseButton.browse() = button.doClick(0)

    @Test
    fun aChooserCannotCommitIntoAReplacementCellWithTheSameText() {
        SwingUtilities.invokeAndWait {
            val table = JTable(arrayOf(arrayOf("./old"), arrayOf("./old")), arrayOf("Host Path"))
            lateinit var editor: SbxBrowsePathCellEditor
            editor =
                SbxBrowsePathCellEditor("Host path example") {
                    editor.cancelCellEditing()
                    assertTrue(table.editCellAt(1, 0))
                    "./wrong"
                }
            table.columnModel.getColumn(0).cellEditor = editor
            assertTrue(table.editCellAt(0, 0))
            val field = table.editorComponent as TextFieldWithBrowseButton
            assertEquals("Host Path", field.textField.accessibleContext.accessibleName)
            assertEquals(
                "Host path example",
                field.textField.accessibleContext.accessibleDescription,
            )
            field.browse()
            assertEquals(1, table.editingRow)
            assertEquals("./old", field.textField.text)
            assertEquals("./old", table.getValueAt(1, 0))
            editor.cancelCellEditing()
        }
    }

    @Test
    fun missingMountsAndReadOnlyFilesAreIdentifiedBeforeApply() {
        val folder = temp.newFolder("shared").toPath().toRealPath()
        Files.createFile(folder.resolve("file.txt"))
        val workspace = root.toString()
        assertEquals(SbxPathState(), hostPathState(folder.toString(), workspace))
        assertEquals(SbxPathState(file = true), hostPathState("./shared/file.txt:ro", workspace))
        assertTrue(
            hostPathState("./not-here", workspace).problem!!.startsWith("Not on this computer:"),
        )
        assertTrue(
            hostPathState("\${OCWP_SURELY_UNSET_VARIABLE}", workspace)
                .problem!!
                .contains("is not set"),
        )
    }

    @Test
    fun clearingADiskCheckImmediatelyAllowsAFreshCheckOfTheSamePath() {
        val count = AtomicInteger()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val checks = SbxPathChecks { text, workspace ->
            check(!SwingUtilities.isEventDispatchThread())
            if (count.incrementAndGet() == 1) {
                started.countDown()
                try {
                    check(release.await(10, TimeUnit.SECONDS))
                    SbxPathState("obsolete")
                } finally {
                    finished.countDown()
                }
            } else SbxPathState("$workspace/$text")
        }
        val app = ApplicationManager.getApplication()
        app.invokeAndWait {
            val table = JTable()
            fun current() = checks.state("kit", "root", table)
            try {
                assertNull(current())
                PlatformTestUtil.waitWithEventsDispatching(
                    "Disk check never started",
                    { started.count == 0L },
                    5,
                )
                assertNull(current())
                checks.clear()
                assertNull(current())
                PlatformTestUtil.waitWithEventsDispatching(
                    "Reset waited on an obsolete check",
                    { current() != null },
                    5,
                )
                assertEquals(SbxPathState("root/kit"), current())
                assertEquals(2, count.get())
            } finally {
                release.countDown()
            }
            PlatformTestUtil.waitWithEventsDispatching(
                "Obsolete check never returned",
                { finished.count == 0L },
                5,
            )
            assertNull(checks.state("kit", "other", table))
            PlatformTestUtil.waitWithEventsDispatching(
                "Second workspace check",
                { checks.state("kit", "other", table) != null },
                5,
            )
            assertEquals(SbxPathState("other/kit"), checks.state("kit", "other", table))
            assertEquals(SbxPathState("root/kit"), current())
            assertEquals(3, count.get())
        }
    }

    @Test
    fun narrowCellsExposeTheFullPathAndProblemAndForgetThePreviousRow() {
        SwingUtilities.invokeAndWait {
            val table = JTable(3, 1)
            val problem = "Missing file: <folder> & details"
            val renderer =
                SbxPathCellRenderer(
                    state = { text, _ ->
                        if (text.startsWith("./")) SbxPathState(problem) else null
                    },
                    icon = { _, _ -> null },
                    placeholder = "Same as host path",
                )
            fun render(text: String) {
                renderer.getTableCellRendererComponent(table, text, false, false, 0, 0)
            }
            val path = "./a/really/long/path/with/a/very/specific/name.txt"
            render(path)
            assertEquals("$path. $problem", renderer.accessibleContext.accessibleName)
            assertTrue(renderer.toolTipText.contains(path))
            assertTrue(renderer.toolTipText.contains("&lt;folder&gt; &amp; details"))
            render("<html>kit")
            assertEquals("<html>kit", renderer.accessibleContext.accessibleName)
            assertTrue(renderer.toolTipText.contains("&lt;html&gt;kit"))
            render("")
            assertEquals("Same as host path", renderer.accessibleContext.accessibleName)
            assertNull(renderer.toolTipText)
        }
    }

    @Test
    fun aPathTooLongForItsColumnLosesItsMiddle() {
        val width = { text: String -> text.length * 10 }
        assertEquals("~/kit", SbxPathCellRenderer.fitMiddle("~/kit", 50, width))
        val fitted = SbxPathCellRenderer.fitMiddle("/Users/ada/projects/app/kits/tools", 200, width)
        assertEquals(20, fitted.length)
        assertTrue(fitted, fitted.startsWith("/Users/ad") && fitted.endsWith("kits/tools"))
        assertTrue(fitted.contains("…"))
        assertEquals("…", SbxPathCellRenderer.fitMiddle("/Users/ada/tools", 10, width))
        assertEquals("", SbxPathCellRenderer.fitEnd("Problem", 9, width))
    }

    @Test
    fun fittingLongPathsTakesLogarithmicMeasurementsAndPreservesSurrogatePairs() {
        var calls = 0
        val path = "📁" + "a".repeat(100_000) + "📄"
        val width = { text: String ->
            calls++
            check(text.toByteArray().toString(Charsets.UTF_8) == text)
            text.codePointCount(0, text.length)
        }
        assertEquals("📁…📄", SbxPathCellRenderer.fitMiddle(path, 3, width))
        assertEquals("📁a…", SbxPathCellRenderer.fitEnd(path, 3, width))
        assertTrue("Unexpected number of measurements: $calls", calls < 46)
    }

    @Test
    fun aKitDescriptorIsReadAndSavedLikeAnEditorWould() {
        val spec = temp.newFolder("kit").toPath().toRealPath().resolve("spec.yaml")
        Files.writeString(spec, "schemaVersion: \"3\"\r\nkind: mixin\r\n")
        val file = open(spec)
        assertEquals("schemaVersion: \"3\"\nkind: mixin\n", file.text)
        file.save("schemaVersion: \"3\"\nkind: mixin\n# edited\n")
        assertEquals(
            "A file with Windows line ends keeps them",
            "schemaVersion: \"3\"\r\nkind: mixin\r\n# edited\r\n",
            Files.readString(spec),
        )
        val unix = Files.createFile(temp.newFolder("other").toPath().resolve("spec.yml"))
        open(unix).save("kind: mixin\n")
        assertEquals("kind: mixin\n", Files.readString(unix))
    }

    @Test
    fun unsavedEditsOfAnOpenEditorTabWinAndAreWrittenThrough() {
        val spec = temp.newFolder("open-kit").toPath().toRealPath().resolve("spec.yaml")
        Files.writeString(spec, "schemaVersion: \"3\"\n")
        ApplicationManager.getApplication().invokeAndWait {
            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(spec)!!
            val documents = FileDocumentManager.getInstance()
            val document = documents.getDocument(file)!!
            // A saved tab can be older than the disk: the disk wins.
            Files.writeString(spec, "schemaVersion: \"3\"\n# from a terminal\n")
            assertEquals("schemaVersion: \"3\"\n# from a terminal\n", open(spec).text)
            file.refresh(false, false)

            WriteCommandAction.runWriteCommandAction(null) {
                document.setText("schemaVersion: \"3\"\n# typed in a tab\n")
            }
            assertTrue(documents.isDocumentUnsaved(document))
            val edit = open(spec)
            assertEquals("schemaVersion: \"3\"\n# typed in a tab\n", edit.text)
            WriteCommandAction.runWriteCommandAction(null) {
                document.setText("schemaVersion: \"3\"\n# another edit\n")
            }
            assertThrows(IllegalStateException::class.java) { edit.save("# stale\n") }
            assertEquals("schemaVersion: \"3\"\n# another edit\n", document.text)
            assertEquals("schemaVersion: \"3\"\n# from a terminal\n", Files.readString(spec))
            open(spec).save("schemaVersion: \"3\"\n# saved in Settings\n")
            assertEquals("schemaVersion: \"3\"\n# saved in Settings\n", document.text)
            assertFalse(documents.isDocumentUnsaved(document))
            assertEquals("schemaVersion: \"3\"\n# saved in Settings\n", Files.readString(spec))
        }
    }

    @Test
    fun aNewOrOversizedEditorDraftCannotBeReplacedBySettings() {
        val spec = temp.newFolder("live-kit").toPath().toRealPath().resolve("spec.yml")
        val raw = "schemaVersion: \"3\"\r\n"
        Files.writeString(spec, raw)
        ApplicationManager.getApplication().invokeAndWait {
            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(spec)!!
            val documents = FileDocumentManager.getInstance()
            val document = documents.getDocument(file)!!
            val opened = open(spec)
            try {
                WriteCommandAction.runWriteCommandAction(null) {
                    document.setText("# added in a tab\n")
                }
                assertThrows(IllegalStateException::class.java) { opened.save("# stale\n") }
                assertEquals(raw, Files.readString(spec))
                assertEquals("# added in a tab\n", document.text)
                open(spec).save("# edited in Settings  \n")
                assertEquals("# edited in Settings  \r\n", Files.readString(spec))
                WriteCommandAction.runWriteCommandAction(null) {
                    document.setText("á".repeat(512 * 1024) + "\n")
                }
                assertThrows(IllegalStateException::class.java) { open(spec) }
                assertTrue(documents.isDocumentUnsaved(document))
            } finally {
                documents.reloadFromDisk(document)
            }
        }
    }

    @Test
    fun aLongProblemLeavesRoomForThePath() {
        val width = { text: String -> text.length * 10 }
        assertEquals("Not found", SbxPathCellRenderer.fitEnd("Not found", 90, width))
        assertEquals(
            "Host environment…",
            SbxPathCellRenderer.fitEnd("Host environment variable X is not set", 170, width),
        )
    }

    @Test
    fun addingFromTheTemplateOnlyWritesOnSaveAndDoesNotReplaceAnExistingKit() {
        val spec = networkSpec
        val template = SbxCli.networkKitTemplateYaml()
        ApplicationManager.getApplication().invokeAndWait {
            fun dialog() = SbxKitSpecDialog(JPanel(), open(spec, adding = true))
            dialog().doCancelAction()
            assertFalse(Files.exists(spec.parent))
            val pending = dialog()
            val alternate = spec.resolveSibling("spec.yml")
            Files.createDirectories(alternate.parent)
            Files.writeString(alternate, "# written elsewhere")
            pending.performOKAction()
            assertFalse(pending.isOK)
            assertFalse(Files.exists(spec))
            assertEquals("# written elsewhere", Files.readString(alternate))
            pending.doCancelAction()
            Files.delete(alternate)
            val saved = dialog()
            saved.performOKAction()
            assertTrue(saved.isOK)
            assertEquals(template, Files.readString(spec))
        }
    }

    @Test
    fun changingAnExistingKitWhileTheDialogIsOpenKeepsBothEdits() {
        val spec = temp.newFolder("kit").toPath().toRealPath().resolve("spec.yaml")
        val original = "schemaVersion: \"3\"\n# original\n"
        val external = "schemaVersion: \"3\"\n# external\n"
        val edited = "schemaVersion: \"3\"\n# unsaved\n"
        Files.writeString(spec, original)
        val stamp = Files.getLastModifiedTime(spec)
        ApplicationManager.getApplication().invokeAndWait {
            val dialog = SbxKitSpecDialog(JPanel(), open(spec))
            try {
                val field = dialog.preferredFocusedComponent as EditorTextField
                field.text = edited
                Files.writeString(spec, external)
                Files.setLastModifiedTime(spec, stamp)
                dialog.performOKAction()
                assertFalse("A conflicting save must leave the dialog open", dialog.isOK)
                assertEquals(edited, field.text)
                assertEquals(external, Files.readString(spec))
                val conflict = dialog.performValidateAll().single()
                assertTrue(conflict.message.contains("reopen the kit"))
                assertTrue(conflict.okEnabled)
                field.text = "schemaVersion: \"2\"\n"
                assertTrue(dialog.performValidateAll().single().warning)
                field.text = edited
                assertTrue(dialog.performValidateAll().isEmpty())
            } finally {
                if (!dialog.isOK) dialog.doCancelAction()
            }
        }
    }

    @Test
    fun savingANetworkKitNeverFollowsAReplacedDirectory() {
        val spec = networkSpec
        Files.createDirectories(spec.parent.parent)
        val other = Files.createDirectory(root.resolve("other"))
        val link = root.resolve("link")
        org.junit.Assume.assumeTrue(runCatching { Files.createSymbolicLink(link, other) }.isSuccess)
        ApplicationManager.getApplication().invokeAndWait {
            val dialog = SbxKitSpecDialog(JPanel(), open(spec, adding = true))
            try {
                Files.move(link, spec.parent)
                dialog.performOKAction()
                assertFalse(Files.exists(other.resolve("spec.yaml")))
                assertFalse(dialog.isOK)
            } finally {
                if (!dialog.isOK) dialog.doCancelAction()
            }
        }
    }

    @Test
    fun changedKitLocationOrDescriptorCannotReceiveAStaleEdit() {
        val first = temp.newFolder("first").toPath().toRealPath()
        val second = temp.newFolder("second").toPath().toRealPath()
        val original = "schemaVersion: \"3\"\n"
        val spec = Files.writeString(first.resolve("spec.yml"), original)
        val other = Files.writeString(second.resolve("spec.yml"), original)
        val alias = root.resolve("kit")
        org.junit.Assume.assumeTrue(
            runCatching { Files.createSymbolicLink(alias, first) }.isSuccess,
        )
        val edit = open(alias.resolve("spec.yml"))
        assertEquals(spec, edit.path)
        Files.delete(alias)
        Files.createSymbolicLink(alias, second)
        assertThrows(IllegalStateException::class.java) { edit.save("# stale") }
        val alternate = open(spec)
        val preferred = Files.writeString(first.resolve("spec.yaml"), original)
        assertThrows(IllegalStateException::class.java) { alternate.save("# stale") }
        val replaced = open(preferred)
        Files.delete(preferred)
        Files.createSymbolicLink(preferred, other)
        assertThrows(IllegalStateException::class.java) { replaced.save("# stale") }
        assertEquals(original, Files.readString(spec))
        assertEquals(original, Files.readString(other))
    }

    @Test
    fun aWorkspaceLinkCannotRetargetAnOpenKitDialog() {
        val spec = networkSpec
        val alias = root.resolve("workspace")
        val other = Files.createDirectory(root.resolve("other"))
        org.junit.Assume.assumeTrue(runCatching { Files.createSymbolicLink(alias, root) }.isSuccess)
        try {
            val edit = open(spec, adding = true, selected = alias)
            Files.delete(alias)
            Files.createSymbolicLink(alias, other)
            assertThrows(com.intellij.openapi.options.ConfigurationException::class.java) {
                edit.save("# stale")
            }
            assertFalse(Files.exists(spec.parent))
            assertFalse(Files.exists(SbxLaunchSpec.projectControlDir(other.toString())))
        } finally {
            Files.deleteIfExists(alias)
        }
    }

    @Test
    fun kitEditorBoundsUtf8InputAndOutput() {
        val spec = temp.newFolder("kit").toPath().resolve("spec.yaml")
        val tooLarge = "á".repeat(512 * 1024) + "\n"
        Files.writeString(spec, tooLarge)
        assertThrows(IllegalStateException::class.java) { open(spec) }
        Files.writeString(spec, "# original")
        val file = open(spec)
        assertThrows(IllegalStateException::class.java) { file.save(tooLarge) }
        assertEquals("# original", Files.readString(spec))
    }

    @Test
    fun theKitDialogSavesItsTextAndCanRestoreTheTemplate() {
        val spec = networkSpec
        Files.createDirectories(spec.parent)
        Files.writeString(spec, "schemaVersion: \"3\"\n# - example.com\n")
        ApplicationManager.getApplication().invokeAndWait {
            val dialog = SbxKitSpecDialog(JPanel(), open(spec))
            val editor = dialog.preferredFocusedComponent as EditorTextField
            assertEquals("schemaVersion: \"3\"\n# - example.com\n", editor.text)
            assertEquals("Edit Kit: ${SbxCli.NETWORK_KIT_DIR}", dialog.title)
            val restore =
                SbxKitSpecDialog::class
                    .java
                    .getDeclaredMethod("createLeftSideActions")
                    .apply { isAccessible = true }
                    .invoke(dialog) as Array<*>
            (restore.single() as Action).actionPerformed(
                java.awt.event.ActionEvent(editor, java.awt.event.ActionEvent.ACTION_PERFORMED, ""),
            )
            assertEquals(SbxCli.networkKitTemplateYaml(), editor.text)
            assertEquals(
                "Nothing is written before Save",
                "schemaVersion: \"3\"\n# - example.com\n",
                Files.readString(spec),
            )
            editor.text = "schemaVersion: \"3\"\n- example.com\n"
            dialog.performOKAction()
            assertEquals("schemaVersion: \"3\"\n- example.com\n", Files.readString(spec))
            assertTrue(dialog.isOK)
        }
    }

    @Test
    fun aKitOfAnOlderSchemaIsFlaggedBecauseSbxWillNotCombineIt() {
        assertNull(SbxKitSpecFile.schemaProblem("schemaVersion: \"3\"\nkind: mixin\n"))
        assertNull(SbxKitSpecFile.schemaProblem("kind: mixin\nschemaVersion: 3 # v3\n"))
        assertNotNull(SbxKitSpecFile.schemaProblem("schemaVersion: \"2\"\nkind: mixin\n"))
        assertNotNull(SbxKitSpecFile.schemaProblem("# schemaVersion: \"3\"\nkind: mixin\n"))
    }
}
