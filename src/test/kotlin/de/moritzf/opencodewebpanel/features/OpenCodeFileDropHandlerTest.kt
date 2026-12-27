package de.moritzf.opencodewebpanel.features

import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class OpenCodeFileDropHandlerTest {
    @Test
    fun dropsThroughProjectAliasesKeepLiteralNamesAndEnforceMountVisibility() {
        val root = Files.createTempDirectory("opencode-drop").toRealPath()
        try {
            val workspace = Files.createDirectory(root.resolve("workspace"))
            val alias = root.resolve("alias")
            assumeTrue(
                "Symbolic links are required",
                runCatching { Files.createSymbolicLink(alias, workspace) }.isSuccess,
            )
            val original = Files.writeString(workspace.resolve("Example.kt"), "example")
            val link = Files.createSymbolicLink(workspace.resolve("Name #1.kt"), original)
            val aliased = alias.resolve(link.fileName)
            val nested = Files.createSymbolicLink(workspace.resolve("current"), workspace)
            val nestedFile = alias.resolve("current/Example.kt").toFile()
            assertEquals(
                "file:current/Example.kt",
                OpenCodeProjectFile.capture(nestedFile, workspace.toString())?.reference,
            )
            assertNull(
                OpenCodeProjectFile.capture(nestedFile, workspace.toString(), listOf(nested)),
            )
            for ((directory, file) in
                listOf(workspace to aliased, alias to link, alias to aliased)) {
                val captured = OpenCodeProjectFile.capture(file.toFile(), directory.toString())
                assertEquals("file:Name #1.kt", captured?.reference)
                assertTrue(captured!!.isCurrent(workspace, emptyList()))
                val files = listOf(file.toFile())
                val dropped =
                    OpenCodeFileDropHandler.classifyDroppedFiles(
                        files,
                        directory.toString(),
                        emptyList(),
                    )
                assertEquals(
                    captured.reference,
                    (dropped?.single() as? OpenCodeProjectFile)?.reference,
                )
                for (hidden in listOf(link, original)) {
                    assertNull(
                        OpenCodeFileDropHandler.classifyDroppedFiles(
                            files,
                            directory.toString(),
                            listOf(hidden),
                        ),
                    )
                }
            }
            val external = Files.writeString(root.resolve("outside.kt"), "external")
            Files.createSymbolicLink(workspace.resolve("escape.kt"), external)
            val intoProject = Files.createSymbolicLink(root.resolve("another.kt"), original)
            for (file in listOf(aliased, alias.resolve("escape.kt"), intoProject)) {
                val files = listOf(file.toFile())
                if (file != aliased) {
                    assertNull(
                        OpenCodeFileDropHandler.classifyDroppedFiles(
                            files,
                            workspace.toString(),
                            emptyList(),
                        ),
                    )
                }
                assertNull(OpenCodeFileDropHandler.classifyDroppedFiles(files, null, emptyList()))
                assertNull(
                    OpenCodeFileDropHandler.classifyDroppedFiles(
                        files,
                        root.resolve("missing").toString(),
                        emptyList(),
                    ),
                )
            }
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
            }
        }
    }

    @Test
    fun servingASubdirectoryDoesNotTurnWorkspaceFilesIntoUploads() {
        val root = Files.createTempDirectory("opencode-drop").toRealPath()
        try {
            val workspace = Files.createDirectory(root.resolve("workspace"))
            val app = Files.createDirectory(workspace.resolve("app"))
            val source = Files.writeString(app.resolve("Main.kt"), "example")
            val sibling = Files.writeString(workspace.resolve("config.json"), "{}")
            val outside = Files.writeString(root.resolve("external.png"), "image")
            fun drop(vararg files: java.nio.file.Path) =
                OpenCodeFileDropHandler.classifyDroppedFiles(
                    files.map { it.toFile() },
                    app.toString(),
                    emptyList(),
                    workspace,
                )
            assertTrue(drop(source)?.single() is OpenCodeProjectFile)
            assertNull(drop(sibling))
            assertNull(drop(outside, sibling))
            assertNull(drop(app))
            assertNull(drop(root))
            val image = drop(outside)!!.single() as OpenCodeChatFile.Attachment
            assertTrue(image.isCurrent())
            assertNull(image.readBytes(4))
            assertArrayEquals("image".toByteArray(), image.readBytes(5))
            Files.writeString(outside, "image grew")
            assertNull(image.readBytes(20))
            Files.writeString(outside, "edit")
            assertNull(image.readBytes(20))
            Files.move(outside, root.resolve("old.png"))
            Files.writeString(outside, "other")
            assertFalse(image.isCurrent())
            assertNull(image.readBytes(20))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun retargetingAnAttachmentParentCannotUploadAProjectFile() {
        val root = Files.createTempDirectory("opencode-drop").toRealPath()
        try {
            val workspace = Files.createDirectory(root.resolve("workspace"))
            val external = Files.createDirectory(root.resolve("external"))
            val file = Files.writeString(external.resolve("image.png"), "external")
            Files.writeString(workspace.resolve("image.png"), "project")
            val attachment =
                OpenCodeProjectFile.classify(file.toFile(), workspace.toString(), emptyList())
                    as OpenCodeChatFile.Attachment
            Files.move(external, root.resolve("original"))
            assumeTrue(
                "Symbolic links are required",
                runCatching { Files.createSymbolicLink(external, workspace) }.isSuccess,
            )
            assertFalse(attachment.isCurrent())
            assertNull(attachment.readBytes(20))
        } finally {
            Files.walk(root).use { paths ->
                paths.sorted(Comparator.reverseOrder()).forEach(Files::delete)
            }
        }
    }

    @Test
    fun hiddenProjectFilesAreNeverUploadedAsExternalAttachments() {
        val root = Files.createTempDirectory("opencode-drop").toRealPath()
        try {
            val workspace = Files.createDirectory(root.resolve("workspace"))
            val file = Files.writeString(workspace.resolve("sample.txt"), "example")
            val external = Files.writeString(root.resolve("attachment.txt"), "other")
            val files = listOf(file.toFile(), external.toFile())
            val classified =
                OpenCodeFileDropHandler.classifyDroppedFiles(
                    files,
                    workspace.toString(),
                    emptyList(),
                )!!
            assertEquals("file:sample.txt", (classified[0] as OpenCodeProjectFile).reference)
            assertEquals(external.toFile(), (classified[1] as OpenCodeChatFile.Attachment).file)
            assertNull(
                OpenCodeFileDropHandler.classifyDroppedFiles(
                    files,
                    workspace.toString(),
                    listOf(file),
                ),
            )
            Files.delete(file)
            assertNull(
                OpenCodeFileDropHandler.classifyDroppedFiles(
                    files,
                    workspace.toString(),
                    emptyList(),
                ),
            )
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test
    fun payloadBudgetCoversReferencesFilesAndImagesTogether() {
        assertArrayEquals(
            intArrayOf(32, 0, 0),
            OpenCodeFileDropHandler.payloadCounts(32, 0, 0),
        )
        assertArrayEquals(
            intArrayOf(32, 0, 0),
            OpenCodeFileDropHandler.payloadCounts(33, 0, 0),
        )
        assertArrayEquals(
            intArrayOf(30, 2, 0),
            OpenCodeFileDropHandler.payloadCounts(30, 4, 4),
        )
        assertArrayEquals(
            intArrayOf(0, 32, 0),
            OpenCodeFileDropHandler.payloadCounts(0, 33, 0),
        )
        assertArrayEquals(
            intArrayOf(0, 0, 32),
            OpenCodeFileDropHandler.payloadCounts(0, 0, 33),
        )
    }

    @Test
    fun dropPreparationExecutorPreservesSubmissionOrder() {
        val executor = createOpenCodeDropPreparationExecutor()
        val firstStarted = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val finished = CountDownLatch(2)
        val order = Collections.synchronizedList(mutableListOf<String>())
        try {
            executor.execute {
                order += "first-start"
                firstStarted.countDown()
                releaseFirst.await(5, TimeUnit.SECONDS)
                order += "first-end"
                finished.countDown()
            }
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
            executor.execute {
                order += "second"
                secondStarted.countDown()
                finished.countDown()
            }

            assertFalse(secondStarted.await(250, TimeUnit.MILLISECONDS))
            releaseFirst.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertEquals(listOf("first-start", "first-end", "second"), order)
        } finally {
            releaseFirst.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun encodeImageToPngProducesDecodablePngBytes() {
        val image = BufferedImage(4, 3, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        graphics.color = Color.RED
        graphics.fillRect(0, 0, 4, 3)
        graphics.dispose()

        val bytes = OpenCodeFileDropHandler.encodeImageToPng(image)

        assertNotNull(bytes)
        val pngSignature =
            byteArrayOf(
                0x89.toByte(),
                0x50,
                0x4E,
                0x47,
                0x0D,
                0x0A,
                0x1A,
                0x0A,
            )
        assertArrayEquals(pngSignature, bytes!!.copyOfRange(0, pngSignature.size))
        val decoded = ImageIO.read(ByteArrayInputStream(bytes))
        assertEquals(4, decoded.width)
        assertEquals(3, decoded.height)
    }

    @Test
    fun encodeImageToPngRejectsAbsurdPixelCounts() {
        // A reported size beyond the pixel cap must be rejected before any buffer allocation;
        // this image lies about its size, which is exactly the point — decoding never starts.
        val hugeImage =
            object : BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB) {
                override fun getWidth(observer: java.awt.image.ImageObserver?): Int = 100_000

                override fun getHeight(observer: java.awt.image.ImageObserver?): Int = 100_000
            }

        assertNull(OpenCodeFileDropHandler.encodeImageToPng(hugeImage))
    }

    @Test
    fun shouldNotReadIncidentalFlavorsWhenDropAlreadyHasFiles() {
        val file = Files.createTempFile("opencode-drop", ".txt").toFile()
        try {
            assertFalse(OpenCodeFileDropHandler.shouldReadNonFileDropFlavors(listOf(file)))
            assertTrue(OpenCodeFileDropHandler.shouldReadNonFileDropFlavors(emptyList()))
        } finally {
            file.delete()
        }
    }

    @Test
    fun afterDropRestoresBrowserFocusWhenDnDClearedFocusOwner() {
        assertTrue(
            OpenCodeFileDropHandler.afterDropShouldRestoreBrowserFocus(
                focusInsideBrowser = false,
                focusOwnerMissing = true,
            ),
        )
        assertTrue(
            OpenCodeFileDropHandler.afterDropShouldRestoreBrowserFocus(
                focusInsideBrowser = true,
                focusOwnerMissing = false,
            ),
        )
        assertFalse(
            OpenCodeFileDropHandler.afterDropShouldRestoreBrowserFocus(
                focusInsideBrowser = false,
                focusOwnerMissing = false,
            ),
        )
    }

    @Test
    fun shouldUseDroppedImageFlavorWhenDropHasNoFiles() {
        assertTrue(OpenCodeFileDropHandler.shouldUseDroppedImageFlavor(emptyList(), null))
    }

    @Test
    fun shouldUseDroppedImageFlavorForNonFileDropWithoutProjectReference() {
        val directory = Files.createTempDirectory("opencode-drop-test")
        try {
            assertTrue(
                OpenCodeFileDropHandler.shouldUseDroppedImageFlavor(
                    listOf(directory.toFile()),
                    null,
                ),
            )
        } finally {
            Files.deleteIfExists(directory)
        }
    }

    @Test
    fun shouldNotUseDroppedImageFlavorWhenDropHasProjectFileReference() {
        val projectRoot = Files.createTempDirectory("opencode-project")
        try {
            val file = projectRoot.resolve("src/App.kt")
            Files.createDirectories(file.parent)
            Files.writeString(file, "fun main() {}")

            assertFalse(
                OpenCodeFileDropHandler.shouldUseDroppedImageFlavor(
                    listOf(file.toFile()),
                    projectRoot.toString(),
                ),
            )
        } finally {
            projectRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun shouldNotUseDroppedImageFlavorWhenDropHasAttachableFile() {
        val file = Files.createTempFile("opencode-image", ".png")
        try {
            Files.write(file, byteArrayOf(1, 2, 3))

            assertFalse(
                OpenCodeFileDropHandler.shouldUseDroppedImageFlavor(listOf(file.toFile()), null),
            )
        } finally {
            Files.deleteIfExists(file)
        }
    }

    @Test
    fun dispatchContextMustStillMatchTheInitiatingDocumentAndServer() {
        val matching =
            OpenCodeFileDropHandler.dispatchContextMatches(
                initialDocumentRevision = 4,
                currentDocumentRevision = 4,
                initialServerGeneration = 2,
                currentServerGeneration = 2,
                initialServerUrl = "http://127.0.0.1:4096",
                currentServerUrl = "http://127.0.0.1:4096",
                initialDirectory = "C:\\Source\\Project",
                currentDirectory = "c:/source/project/",
                browserUrl = "http://127.0.0.1:4096/server/key/session/ses_1",
            )
        assertTrue(matching)

        assertTrue(
            OpenCodeFileDropHandler.dispatchContextMatches(
                initialDocumentRevision = 4,
                currentDocumentRevision = 4,
                initialServerGeneration = 2,
                currentServerGeneration = 2,
                initialServerUrl = "http://127.0.0.1:4096",
                currentServerUrl = "http://127.0.0.1:4096",
                initialDirectory = null,
                currentDirectory = null,
                browserUrl = "http://127.0.0.1:4096/server/key/session/ses_1",
            ),
        )

        assertFalse(
            OpenCodeFileDropHandler.dispatchContextMatches(
                initialDocumentRevision = 4,
                currentDocumentRevision = 5,
                initialServerGeneration = 2,
                currentServerGeneration = 2,
                initialServerUrl = "http://127.0.0.1:4096",
                currentServerUrl = "http://127.0.0.1:4096",
                initialDirectory = "/project",
                currentDirectory = "/project",
                browserUrl = "http://127.0.0.1:4096/server/key/session/ses_2",
            ),
        )
    }
}
