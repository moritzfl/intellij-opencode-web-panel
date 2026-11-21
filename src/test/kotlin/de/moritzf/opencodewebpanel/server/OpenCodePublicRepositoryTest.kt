package de.moritzf.opencodewebpanel.server

import com.intellij.testFramework.ApplicationRule
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.ClassRule
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodePublicRepositoryTest {
    companion object {
        @ClassRule @JvmField val application = ApplicationRule()
    }

    @get:Rule val temp = TemporaryFolder()

    @Test
    fun remoteFormatsBecomeCredentialFreeHttpsUrls() {
        val github = "https://github.com/org/repo"
        assertEquals(
            github,
            OpenCodePublicRepository.parseRemote("git@github.com:org/repo.git")?.url,
        )
        assertEquals(
            github,
            OpenCodePublicRepository.parseRemote("https://local-user@GITHUB.COM/org/repo.git")?.url,
        )
        val gitlab =
            OpenCodePublicRepository.parseRemote("ssh://git@gitlab.com:22/org/sub/repo.git")
        assertEquals("https://gitlab.com/org/sub/repo", gitlab?.url)
        assertEquals("https://gitlab.com/api/v4/projects/org%2Fsub%2Frepo", gitlab?.api)
        for (remote in
            listOf(
                "https://github.com.evil.example/org/repo",
                "https://github.com:444/org/repo",
                "https://github.com/org/%2E%2E",
                "https://github.com/org/repo?token=ignored",
                "https://github.com/org/repo/other",
                "file:///tmp/org/repo",
            )) assertNull(remote, OpenCodePublicRepository.parseRemote(remote))
    }

    @Test
    fun onlyAnExactExplicitPublicResponseQualifies() {
        val github =
            checkNotNull(OpenCodePublicRepository.parseRemote("git@github.com:org/repo.git"))
        assertTrue(
            github.isPublic("""{"full_name":"Org/Repo","private":false,"visibility":"public"}"""),
        )
        for (response in
            listOf(
                """{"full_name":"org/repo","private":false,"visibility":"internal"}""",
                """{"full_name":"org/repo","private":true,"visibility":"private"}""",
                """{"full_name":"other/repo","private":false,"visibility":"public"}""",
                """{"full_name":"org/repo","private":false}""",
                "<html>Not found</html>",
            )) assertFalse(github.isPublic(response))
        val gitlab =
            checkNotNull(OpenCodePublicRepository.parseRemote("git@gitlab.com:org/sub/repo.git"))
        assertTrue(
            gitlab.isPublic("""{"path_with_namespace":"org/sub/repo","visibility":"public"}"""),
        )
        assertFalse(
            gitlab.isPublic("""{"path_with_namespace":"org/sub/repo","visibility":"internal"}"""),
        )
    }

    @Test
    fun externalPathsAndForeignWorktreesNeverTriggerAForgeRequest() {
        val git = OpenCodeProcessLaunch.detectExecutablePath("git")
        assumeNotNull(git)
        val root = temp.newFolder("worktree").toPath().toRealPath()
        val nested = Files.createDirectory(root.resolve("sandbox-cwd"))
        val foreign = Files.createDirectory(root.resolve("nested-worktree"))
        runGit(checkNotNull(git), root, "init", "-q")
        runGit(git, root, "config", "--local", "remote.origin.url", "git@github.com:org/repo.git")
        runGit(git, foreign, "init", "-q")
        val lookups = mutableListOf<String>()
        fun verify(base: Path, vararg paths: Path): String? =
            OpenCodePublicRepository.verify(nested.toString(), base.toString(), paths.toList()) {
                lookups.add(it)
                """{"full_name":"org/repo","private":false,"visibility":"public"}"""
            }
        assertNull(verify(nested, root.parent.resolve("elsewhere.kt")))
        assertNull(verify(nested, Path.of("../../Elsewhere.kt")))
        assertNull(verify(foreign, Path.of("Missing.kt")))
        assertNull(verify(nested, Path.of("../nested-worktree/Missing.kt")))
        assertTrue(lookups.isEmpty())
        assertEquals("https://github.com/org/repo", verify(nested, Path.of("src/Missing.kt")))
        assertEquals(listOf("https://api.github.com/repos/org/repo"), lookups)
    }

    private fun runGit(git: String, directory: Path, vararg args: String) {
        val process = ProcessBuilder(listOf(git) + args).directory(directory.toFile()).start()
        assertEquals(0, process.waitFor())
    }
}
