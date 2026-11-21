package de.moritzf.opencodewebpanel.settings

import de.moritzf.opencodewebpanel.server.OpenCodeLogPaths
import de.moritzf.opencodewebpanel.server.OpenCodeServerBackend
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeLogPathButtonsTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun serverPathUsesOnlyTheSelectedBackendsOwnLog() {
        val own = temp.newFile("own.log").toPath()
        assertEquals(own, OpenCodeLogPaths.serverPath(backend(own)))
        assertEquals(OpenCodeLogPaths.serverDirectory(), OpenCodeLogPaths.serverPath(backend(null)))
        assertEquals(OpenCodeLogPaths.serverDirectory(), OpenCodeLogPaths.serverPath(null))
    }

    @Test
    fun revealSelectsTheFileOrOpensItsFolderWithoutFileSelectionSupport() {
        val file = temp.newFile("navigation log.jsonl").toPath()
        val selected = mutableListOf<Path>()
        val opened = mutableListOf<Path>()

        revealLogPath(file, { selected.add(it) }, { opened.add(it) })
        revealLogPath(file, null, { opened.add(it) })

        assertEquals(listOf(file), selected)
        assertEquals(listOf(file.parent), opened)
    }

    @Test
    fun revealOpensTheClosestExistingFolderWithoutCreatingTheLog() {
        val root = temp.root.toPath()
        val folder = Files.createDirectory(root.resolve("server"))
        val missing = root.resolve("navigation").resolve("missing.jsonl")
        val opened = mutableListOf<Path>()

        for (path in listOf(folder, folder.resolve("missing.log"), missing)) {
            revealLogPath(path, { error("No file should be selected") }, { opened.add(it) })
        }

        assertEquals(listOf(folder, folder, root), opened)
        assertFalse(Files.exists(missing.parent))
    }

    private fun backend(currentFile: Path?): OpenCodeServerBackend =
        Proxy.newProxyInstance(
            OpenCodeServerBackend::class.java.classLoader,
            arrayOf(OpenCodeServerBackend::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "getCurrentServerLogFile" -> currentFile
                else -> error("Unexpected backend call: ${method.name}")
            }
        } as OpenCodeServerBackend
}
