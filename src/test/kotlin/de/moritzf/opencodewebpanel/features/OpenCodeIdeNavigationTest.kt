package de.moritzf.opencodewebpanel.features

import com.intellij.ide.projectView.ProjectView
import com.intellij.ide.projectView.impl.ProjectViewToolWindowFactory
import com.intellij.openapi.wm.RegisterToolWindowTask
import com.intellij.openapi.wm.ToolWindowAnchor
import com.intellij.openapi.wm.ToolWindowId
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.psi.PsiManager
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.ProjectViewTestUtil
import de.moritzf.opencodewebpanel.server.OpenCodeHostPaths

class OpenCodeIdeNavigationTest : HeavyPlatformTestCase() {
    fun testIndexFallbackIsScopedToTheVerifiedLocationInsideTheProject() {
        val content = createTestProjectStructure()
        val selected = createChildDirectory(content, "selected")
        val sibling = createChildDirectory(content, "sibling")
        val first = createChildData(createChildDirectory(selected, "src"), "Main.kt")
        val other = createChildData(sibling, "Main.kt")
        val scope = codeReferenceScope(project, selected.path)
        assertTrue(scope.contains(first))
        assertFalse(scope.contains(other))
        assertFalse(codeReferenceScope(project, content.path + "/missing").contains(other))
        assertTrue(codeReferenceScope(project, null).contains(other))
    }

    fun testIndexFallbackSkipsHostFilesHiddenByGuestMounts() {
        val content = createTestProjectStructure()
        val plain = createChildData(content, "Plain.kt")
        val maskedFile = createChildData(content, "Masked.kt")
        val maskedChild = createChildData(createChildDirectory(content, "docs"), "Doc.kt")
        val hidden =
            OpenCodeHostPaths.shadowedRoots(
                listOf(
                    "/workspace" to content.path,
                    "/workspace/docs" to "/outside/docs",
                    "/workspace/Masked.kt" to "/outside/Other.kt",
                ),
            )
        for (location in listOf(content.path, null)) {
            val scope = codeReferenceScope(project, location, hidden)
            assertTrue(scope.contains(plain))
            assertFalse(scope.contains(maskedFile))
            assertFalse(scope.contains(maskedChild))
        }
    }

    fun testDirectoryRevealInitializesAndSelectsProjectView() {
        val manager = ToolWindowManager.getInstance(project)
        val window =
            manager.getToolWindow(ToolWindowId.PROJECT_VIEW)
                ?: manager.registerToolWindow(
                    RegisterToolWindowTask.notClosable(
                        ToolWindowId.PROJECT_VIEW,
                        ToolWindowAnchor.LEFT,
                    ),
                )
        // The headless manager skips the platform content factory on activation.
        ProjectViewToolWindowFactory().createToolWindowContent(project, window)
        val contentRoot = createTestProjectStructure()
        val directory = createChildDirectory(contentRoot, "toolkit")
        contentRoot.refresh(false, true)

        val callback = revealDirectoryInProjectView(project, directory)
        PlatformTestUtil.waitForCallback(callback)

        val pane = requireNotNull(ProjectView.getInstance(project).currentProjectViewPane)
        val actualPaths = pane.selectionPaths.orEmpty().toList()
        val expectedPath =
            requireNotNull(
                ProjectViewTestUtil.getVisiblePath(
                    requireNotNull(PsiManager.getInstance(project).findDirectory(directory)),
                    pane,
                ),
            )
        requireNotNull(manager.getToolWindow(ToolWindowId.PROJECT_VIEW))
        assertTrue(
            "Directory was not selected in Project View",
            actualPaths.any { it == expectedPath },
        )
        // The headless ToolWindowManager always reports a null activeToolWindowId.
    }
}
