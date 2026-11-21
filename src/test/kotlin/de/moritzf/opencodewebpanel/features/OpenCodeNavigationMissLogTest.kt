package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.configuration.OpenCodeSettingsState
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeNavigationMissLogTest {
    @get:Rule val temp = TemporaryFolder()
    private val home = Path.of(System.getProperty("user.home")).toAbsolutePath()
    private val ide = home.resolve("ide project").toString()
    private val openCode = home.resolve("monorepo").resolve("app").toString()

    private fun logPath() = temp.root.toPath().resolve("navigation").resolve("project.jsonl")

    @Test
    fun offByDefaultAndLocalRecordIncludesBothAbsoluteDirectoriesAndEnvironment() {
        val path = logPath()
        val log = OpenCodeNavigationMissLog(path)
        val state = OpenCodeSettingsState()
        assertFalse(state.logNavigationMisses)
        log.record(
            OpenCodeNavigationMissKind.CODE_REFERENCE,
            "pkg.Foo",
            ide,
            openCode,
            "Docker Sandbox",
            "2.3.2",
            state.logNavigationMisses,
        )
        assertTrue(log.snapshot().isEmpty())
        assertFalse(Files.exists(path.parent))

        state.loadState(OpenCodeSettingsState().apply { logNavigationMisses = true })
        log.record(
            OpenCodeNavigationMissKind.CODE_REFERENCE,
            "pkg.Foo",
            ide,
            openCode,
            "Docker Sandbox",
            "2.3.2",
            state.logNavigationMisses,
        )
        assertTrue(Files.readString(path).contains(""""runtime":"Docker Sandbox""""))
        val reopened = OpenCodeNavigationMissLog(path)
        val miss = reopened.snapshot().single()
        assertEquals(ide, miss.ideDirectory)
        assertEquals(openCode, miss.openCodeDirectory)
        assertEquals(
            "${System.getProperty("os.name")} ${System.getProperty("os.version")}",
            miss.operatingSystem,
        )
        assertTrue(miss.details().contains("pkg.Foo"))
        assertTrue(miss.details().contains("Runtime: Docker Sandbox"))
        assertTrue(miss.details().contains("OpenCode version: 2.3.2"))
        val prompt = checkNotNull(reopened.readForAnalysis(miss)).analysisPrompt()
        assertTrue(prompt.contains(""""ideProjectDirectory":"~/ide project""""))
        assertTrue(prompt.contains(""""openCodeProjectDirectory":"~/monorepo/app""""))
        assertTrue(prompt.contains(""""runtime":"Docker Sandbox""""))
        assertTrue(prompt.contains(""""openCodeVersion":"2.3.2""""))
        assertFalse(prompt.contains(home.toString().replace("\\", "\\\\")))
    }

    @Test
    fun runtimeAndVersionChangesDoNotDeduplicateTheSameReference() {
        val log = OpenCodeNavigationMissLog(logPath())
        fun record(runtime: String, version: String?) =
            log.record(
                OpenCodeNavigationMissKind.FILE_LINK,
                "Main.kt",
                ide,
                openCode,
                runtime,
                version,
                enabled = true,
            )
        record("Host CLI", null)
        record("Host CLI", "1.19.6")
        record("Docker Sandbox", "1.19.6")
        val misses = log.snapshot()
        assertEquals(listOf("Docker Sandbox", "Host CLI", "Host CLI"), misses.map { it.runtime })
        assertEquals(listOf("1.19.6", "1.19.6", null), misses.map { it.openCodeVersion })
        assertTrue(misses.last().details().contains("OpenCode version: Unavailable"))
    }

    @Test
    fun doesNotRecordExternalLinksOrOpaqueParameters() {
        val log = OpenCodeNavigationMissLog(logPath())
        fun link(target: String) =
            log.record(
                OpenCodeNavigationMissKind.FILE_LINK,
                target,
                ide,
                openCode,
                "Host CLI",
                null,
                enabled = true,
            )
        link("https://user:secret@example.org/path.kt")
        link("file://user:secret@host/path.kt")
        link("/server/key/session/ses_123")
        link("file:docs/My%20File.md?token=private&line=12#L12-L13")
        assertEquals("file:docs/My%20File.md?line=12#L12-L13", log.snapshot().single().reference)
    }

    @Test
    fun boundedNewestFirstAndClearable() {
        val log = OpenCodeNavigationMissLog(logPath())
        for (number in 1..101) {
            log.record(
                OpenCodeNavigationMissKind.FILE_LINK,
                "file$number.kt",
                ide,
                openCode,
                "Host CLI",
                null,
                enabled = true,
            )
        }
        log.record(
            OpenCodeNavigationMissKind.FILE_LINK,
            "file101.kt",
            ide,
            openCode,
            "Host CLI",
            null,
            enabled = true,
        )
        assertEquals((101 downTo 2).map { "file$it.kt" }, log.snapshot().map { it.reference })
        assertTrue(
            OpenCodeNavigationMissLog(logPath().resolveSibling("other.jsonl")).snapshot().isEmpty(),
        )
        log.clear()
        assertTrue(log.snapshot().isEmpty())
        assertFalse(Files.exists(logPath()))
    }

    @Test
    fun aVerifiedRepositoryEnrichesOnlyTheRecordedEntry() {
        val log = OpenCodeNavigationMissLog(logPath())
        log.record(
            OpenCodeNavigationMissKind.FILE_LINK,
            "src/Missing.kt",
            ide,
            openCode,
            "Host CLI",
            null,
            enabled = true,
        )
        val miss = log.snapshot().single()
        assertFalse(miss.analysisPrompt().contains("\"publicRepository\":"))
        val link = "https://github.com/org/repo"
        val updated = checkNotNull(log.attachPublicRepository(miss, link))
        val reopened = OpenCodeNavigationMissLog(logPath())
        assertEquals(updated, reopened.snapshot().single())
        assertTrue(updated.details().contains("Public project repository: $link"))
        assertTrue(checkNotNull(reopened.readForAnalysis(updated)).analysisPrompt().contains(link))
        assertNull(reopened.readForAnalysis(miss))
        Files.writeString(
            logPath(),
            Files.readString(logPath()).replace("src/Missing.kt", "src/Changed.kt"),
        )
        assertNull(reopened.readForAnalysis(updated))
        log.clear()
        assertNull(reopened.readForAnalysis(updated))
        assertNull(log.attachPublicRepository(updated, link))
    }
}
