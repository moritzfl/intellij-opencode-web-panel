package de.moritzf.opencodewebpanel.server

import com.google.gson.JsonArray
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandContext
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.preview
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeCommandSourcesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun fixture(test: OpenCodeCommandTestServer.() -> Unit) {
        val directory = temp.newFolder("repo", "inner & test").toPath().toRealPath()
        OpenCodeCommandTestServer(directory).use { it.test() }
    }

    private fun Path.write(name: String, text: String): Path {
        val path = resolve(name)
        Files.createDirectories(path.parent)
        return Files.writeString(path, text)
    }

    @Test
    fun registryControlsNamesAndConfigOrderControlsOverridesIncludingNestedAndLegacyCommands() =
        fixture {
            val project = directory.resolve(".opencode")
            val ancestor = directory.parent.resolve(".opencode")
            global.write("commands/team/audit.md", "Audit changes")
            global.write("commands/team/audit.ocwp.json", """{"contexts":["vcs-history"]}""")
            global.write("commands/legacy.md", "Global")
            global.write("command/legacy.md", "Older global")
            ancestor.write("command/ancestor.md", "Ancestor")
            project.write("commands/not-registered.md", "Not registered")
            project.write("commands/legacy.md", "Project")
            project.write("commands/json.md", "Markdown beats JSON")
            registry =
                listOf("team/audit", "ancestor", "legacy", "json", "init", "plugin").associateWith {
                    null
                }
            config =
                JsonArray().apply {
                    add(folder(global))
                    add(folder(ancestor))
                    add(document(project.resolve("opencode.jsonc"), "json", "Overridden JSON"))
                    add(folder(project))
                }
            val sources = sources()
            val found = sources.discover()!!
            assertEquals(setOf("team/audit", "ancestor", "legacy", "json"), found.keys)
            assertEquals(listOf("/api/command", "/api/config"), requests.toList())
            val audit = found.getValue("team/audit")
            assertTrue(audit.origin.global)
            assertTrue(audit.presentation.visibleIn(OpenCodeCustomCommandContext.VCS_HISTORY))
            assertFalse(audit.presentation.visibleIn(OpenCodeCustomCommandContext.TOOLS))
            assertFalse(found.getValue("legacy").origin.global)
            assertEquals("Project", sources.read("legacy")!!.source)
            assertEquals("Ancestor", sources.read("ancestor")!!.source)
            assertEquals("Markdown beats JSON", sources.read("json")!!.source)
            assertEquals(
                listOf("legacy"),
                sources.discover(setOf("legacy", "plugin"))!!.keys.toList(),
            )
            Files.delete(project.resolve("commands/legacy.md"))
            assertEquals("Global", sources.read("legacy")!!.source)
            val globalRevision = sources.read("team/audit")!!
            project.write("commands/team/audit.md", globalRevision.source)
            val override = sources.read("team/audit")!!
            assertNotEquals(globalRevision.fingerprint, override.fingerprint)
            assertFalse(override.origin.global)
            assertNotEquals(audit, override.preview())
        }

    @Test
    fun configReviewUsesOnlyTheRegisteredDefinitionAndBindsItToItsSource() = fixture {
        val globalDoc = global.resolve("opencode.json")
        val projectDoc = directory.resolve("opencode.jsonc")
        config = JsonArray().apply { add(document(globalDoc, "review", "Private template")) }
        val sources = sources()
        val first = sources.read("review")!!
        assertTrue(first.origin.global)
        assertEquals(globalDoc, first.sourcePath)
        assertEquals("Private template", parseJsonObject(first.source)!!.stringMember("template"))
        assertFalse(first.source.contains("private configuration"))
        assertFalse(first.toString().contains("Private template"))
        assertFalse(sources.discover().toString().contains("Private template"))
        assertFalse(sources.discover().toString().contains(directory.toString()))
        config.add(document(projectDoc, "review", "Private template"))
        val second = sources.read("review")!!
        assertNotEquals(first.fingerprint, second.fingerprint)
        assertFalse(second.origin.global)
        assertEquals(projectDoc, second.sourcePath)
        config.add(document(projectDoc, "review", "New revision"))
        assertNotEquals(second.fingerprint, sources.read("review")!!.fingerprint)
        config.add(document(null, "review", "Inline override without a file"))
        assertNull(sources.read("review"))
    }

    @Test
    fun anUnreviewableHigherPriorityLayerNeverFallsThroughToAnApprovedCommand() = fixture {
        val project = directory.resolve(".opencode")
        val other = directory.resolve("unexpected")
        val source = global.write("commands/review.md", "Original")
        val sources = sources()
        config =
            JsonArray().apply {
                add(folder(global))
                add(folder(project))
            }
        assertEquals("Original", sources.read("review")!!.source)
        val metadata = project.write("commands/review.md", "x".repeat(65_537))
        assertNull(sources.read("review"))
        Files.delete(metadata)
        Files.createSymbolicLink(metadata, source)
        assertNull(sources.read("review"))
        Files.delete(metadata)
        other.write("commands/review.md", "Guest or plugin-controlled path")
        config.add(folder(other))
        assertNull(sources.read("review"))
        assertTrue(sources.discover()!!.isEmpty())
        config =
            JsonArray().apply {
                add(folder(global))
                add(document(other.resolve("opencode.json"), "review", "Unexpected override"))
            }
        assertNull(sources.read("review"))
    }

    @Test
    fun sandboxStopsAtWorkspaceAndOnlySeesSharedConfigWhenItIsMountedAndListed() = fixture {
        val project = directory.resolve(".opencode")
        val ancestor = directory.parent.resolve(".opencode")
        val unrelated = directory.parent.parent.resolve(".opencode")
        unrelated.write("commands/review.md", "Host only")
        global.write("commands/review.md", "Shared")
        ancestor.write("commands/nested.md", "Mounted ancestor")
        project.write("commands/project.md", "Working directory")
        registry = listOf("review", "nested", "project").associateWith { null }
        config =
            JsonArray().apply {
                add(folder(global))
                add(folder(ancestor))
                add(folder(project))
            }
        val isolated = OpenCodeCommandSources("sbx:test", connection, directory, directory.parent)
        assertEquals(setOf("nested", "project"), isolated.discover()!!.keys)
        val shared = isolated.copy(globalConfig = OpenCodeCommandConfig(global))
        val command = checkNotNull(shared.read("review"))
        assertEquals("Shared", command.source)
        assertEquals(command, shared.rereadMarkdown("review", command.origin))
        assertNull(isolated.rereadMarkdown("review", command.origin))
        val hidden = shared.copy(shadowed = listOf(global.resolve("commands/review.ocwp.json")))
        assertNull(hidden.read("review"))
        assertNull(hidden.rereadMarkdown("review", command.origin))
        assertNull(shared.copy(shadowed = listOf(project.resolve("commands"))).read("project"))
        config =
            JsonArray().apply {
                add(folder(unrelated))
                add(folder(project))
            }
        assertNull(shared.read("review"))
        assertNull(isolated.read("review"))
    }

    @Test
    fun aLocationChangeDuringDiscoveryCancelsTheLocalRead() = fixture {
        val sources = sources()
        directory.resolve(".opencode").write("commands/review.md", "Project")
        var current = true
        beforeGet = { if (it == "/api/config") current = false }
        assertNull(sources.discover { current })
        current = true
        assertNull(sources.read("review") { current })
    }

    @Test
    fun missingOrPartialRegistryAndInvalidSourceEvidenceFailClosedWithoutLocalDiscovery() =
        fixture {
            val project = directory.resolve(".opencode")
            val source = project.write("commands/review.md", "Not yet registered")
            val sources = sources()
            registry = emptyMap()
            assertTrue(sources.discover()!!.isEmpty())
            assertEquals(listOf("/api/command"), requests.toList())
            registry = mapOf("review" to "built-in description")
            assertNull(sources.read("review"))
            Files.writeString(source, "---\ndescription: \"built-in description\"\n---\nOverride")
            assertNotNull(sources.read("review"))
            registry = mapOf("review" to "changed")
            assertNull(sources.read("review"))
            config = JsonArray().apply { add("unexpected") }
            assertNull(sources.discover())
            unavailable = true
            assertNull(sources.discover())
            requests.clear()
            assertNull(
                sources
                    .copy(connection = connection.copy(wireProtocol = OpenCodeWireProtocol.V1_18))
                    .discover(),
            )
            assertTrue(requests.isEmpty())
        }

    @Test
    fun descriptionsMatchYamlAndInvalidOverridesDoNotExposeAnotherDefinition() = fixture {
        val source = directory.write(".opencode/commands/review.md", "Override")
        global.write("commands/review.md", "Fallback")
        config =
            JsonArray().apply {
                add(folder(global))
                add(folder(directory.resolve(".opencode")))
            }
        val sources = sources()
        fun checkHeader(header: String, description: String?, expected: Boolean) {
            registry = mapOf("review" to description)
            Files.writeString(
                source,
                "\uFEFF---\r\n${header.replace("\n", "\r\n")}\r\n---\r\nOverride",
            )
            assertEquals(header, expected, sources.read("review") != null)
        }
        checkHeader("description: 'Read it''s #1' # a note", "Read it's #1", true)
        checkHeader("description: >-\n  Check a\n  change", "Check a change", true)
        checkHeader("description: |\n  First\n  Second", "First\nSecond\n", true)
        checkHeader("description: Check: a change", "Check: a change", true)
        checkHeader("description: [Team] Check", "[Team] Check", true)
        checkHeader("model: provider/model#variant\nagent: build\nsubtask: true", null, true)
        checkHeader("description: First\ndescription: Second", "Second", false)
        checkHeader("description: [broken", null, false)
        checkHeader("description: null", null, false)
        checkHeader("model: bad", null, false)
        checkHeader("agent: [bad]", null, false)
        checkHeader("subtask: \"true\"", null, false)
        checkHeader("subagent: [bad]", null, false)
        checkHeader("other: !!java.lang.String [bad]", null, false)
        checkHeader("other: &a [value]\ncopy: *a", null, false)
        Files.writeString(source, "---\nagent: build\n---\n")
        assertNull(sources.read("review"))
    }

    @Test
    fun globalAliasesAndPersonalOverlaysRequireTheConfiguredRootAndProjectIdentity() = fixture {
        val alias = directory.resolve("alias")
        val file = global.write("commands/review.md", "Global")
        Files.createSymbolicLink(alias, global)
        val sources = sources(alias)
        config = JsonArray().apply { add(folder(alias)) }
        assertEquals(file, sources.read("review")!!.sourcePath)
        config = JsonArray().apply { add(folder(global)) }
        assertEquals(file, sources.read("review")!!.sourcePath)
        config.add(document(alias.resolve("opencode.jsonc"), "review", "Global config"))
        assertEquals(global.resolve("opencode.jsonc"), sources.read("review")!!.sourcePath)
        val overlay = global.resolve("project/project")
        overlay.write("commands/review.md", "Personal")
        config.add(folder(overlay))
        val override = checkNotNull(sources.read("review"))
        assertFalse(override.origin.global)
        assertEquals("Personal", override.source)
        for (id in listOf(null, "global", "other", "../project")) {
            assertNull(sources.copy(connection = connection.copy(projectID = id)).read("review"))
        }
        config.add(document(Path.of("opencode.json"), "review", "Relative"))
        assertNull(sources.read("review"))
    }

    @Test
    fun globalConfigAliasChangesInvalidateTheCatalogAndPreparedCommands() = fixture {
        val alias = directory.resolve("alias")
        val other = directory.resolve("other")
        global.write("commands/review.md", "Global")
        other.write("commands/review.md", "Other")
        Files.createSymbolicLink(alias, global)
        config = JsonArray().apply { add(folder(alias)) }
        fun current() = sources(alias)
        val before = current()
        val command = checkNotNull(before.read("review"))
        val resolve = checkNotNull(before.prepareRegistered("review", null))
        Files.delete(alias)
        Files.createSymbolicLink(alias, other)
        assertNotEquals(before.key, current().key)
        assertNull(before.rereadMarkdown("review", command.origin))
        assertNull(resolve())
        assertEquals("Other", current().read("review")?.source)
    }

    @Test
    fun nestedNamesStayRelativeAndCannotCrossLinkedDirectories() = fixture {
        for (invalid in
            listOf(
                "",
                "/",
                "../file",
                "x/../y",
                "x//y",
                "./x",
                "/x",
                "x/",
                "x\\y",
                "a/%2e",
                "x:drive",
                "x\n",
                "a".repeat(129),
            )) {
            assertFalse(invalid, OpenCodeCustomCommandSource.validName(invalid))
        }
        val project = directory.resolve(".opencode")
        val linked = Files.createDirectories(project.resolve("commands")).resolve("team")
        global.write("commands/review.md", "External")
        Files.createSymbolicLink(linked, global.resolve("commands"))
        registry = mapOf("team/review" to null)
        assertNull(sources().read("team/review"))
        assertFalse(OpenCodeCustomCommandSource.validName("team/.hidden/review"))
        assertTrue(OpenCodeCustomCommandSource.validName("team/build-2.0/review_all"))
    }
}
