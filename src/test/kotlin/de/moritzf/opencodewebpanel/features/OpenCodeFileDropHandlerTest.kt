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
import org.junit.Test

class OpenCodeFileDropHandlerTest {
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
            assertEquals("file:sample.txt", classified[0].second?.reference)
            assertNull(classified[1].second)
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
