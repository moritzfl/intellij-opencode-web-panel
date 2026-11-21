package de.moritzf.opencodewebpanel.server

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.testFramework.ApplicationRule
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SbxLaunchSpecIdeRefreshTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val temp = TemporaryFolder()

    @Test
    fun aSandboxStartDoesNotWaitForTheEdtToShowItsFiles() {
        val root = temp.root.toPath().toRealPath()
        val folder = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(root)!!
        // Like a Project view that has listed the folder: new entries need a refresh.
        folder.children
        val control = Files.createDirectories(root.resolve("opencode-sbx"))
        Files.writeString(control.resolve("opencode-sbx.yaml"), "schemaVersion: 1\n")
        assertNull(folder.findChild("opencode-sbx"))

        // An open Settings dialog keeps a worker's VFS events waiting; here the EDT is busy.
        val busy = CountDownLatch(1)
        val release = CountDownLatch(1)
        ApplicationManager.getApplication().invokeLater {
            busy.countDown()
            release.await(30, TimeUnit.SECONDS)
        }
        try {
            assertTrue(busy.await(10, TimeUnit.SECONDS))
            CompletableFuture.runAsync { SbxLaunchSpec.refreshIdeFiles(root.toString()) }
                .get(5, TimeUnit.SECONDS)
        } finally {
            release.countDown()
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (folder.findChild("opencode-sbx") == null && System.nanoTime() < deadline) {
            Thread.sleep(50)
        }
        assertTrue(
            "The IDE never saw opencode-sbx/",
            folder.findChild("opencode-sbx") != null,
        )
    }
}
