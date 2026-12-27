package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.configuration.OpenCodeCommandShell
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommand
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApproval
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandApprovalStore
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandContext
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSendResult
import de.moritzf.opencodewebpanel.configuration.OpenCodeCustomCommandSource
import de.moritzf.opencodewebpanel.configuration.approval
import de.moritzf.opencodewebpanel.configuration.preview
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OpenCodeCustomCommandTrustTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun shellConfirmationCoversBlocksAndDelimitersJoinedBySubstitution() {
        fun confirm(template: String, arguments: String) =
            OpenCodeCommandShell.inspect(template).requiresConfirmation(arguments)
        assertTrue(confirm("Review !`git diff`", ""))
        assertTrue(confirm("Review !`git show $1`", "HEAD"))
        assertTrue(confirm("Review !\$ARGUMENTS", "`git status`"))
        assertTrue(confirm("Review \$ARGUMENTS`git status`", "!"))
        assertTrue(confirm("Review !$2`git status`", "one"))
        assertTrue(confirm("Review $1$2", "'!' '`git status`'"))
        assertTrue(confirm("Review \$ARGUMENTS\$ARGUMENTS", "`git status`!"))
        assertTrue(confirm("Review $1", "`git status` !\$ARGUMENTS"))
        assertTrue(confirm("Review !\$ARGU$2", "`git status` MENTS"))
        assertTrue(confirm("Review $1ARGUMENTS`git status` $2", "$ !"))
        assertFalse(confirm("Review", "Use `example` here!"))
        assertFalse(confirm("Review \$ARGUMENTS", "Use `example` here!"))
        assertFalse(confirm("Review $1 and $2", "Use `example` here!"))
        assertFalse(confirm("Review $1! See `README.md` for details.", "HEAD"))
        assertFalse(confirm("Review `$1`!", "HEAD"))
        assertFalse(confirm("Review !\$ARGUMENTS", "example"))
        assertFalse(confirm("Review `\$ARGUMENTS`", "example"))
    }

    @Test
    fun markdownConfirmationInspectsTheBodyAndApprovalCoversTheWholeFile() {
        val root = temp.newFolder("repo").toPath().toRealPath()
        val file = Files.createDirectories(root.resolve(".opencode/commands")).resolve("check.md")
        fun command(text: String): OpenCodeCustomCommand {
            Files.writeString(file, text)
            return OpenCodeCustomCommandSource.read(root.toString(), "check")!!
        }
        val plain = command("---\ndescription: 'Explain !`git diff`'\n---\nReview \$ARGUMENTS")
        assertFalse(plain.shell.requiresConfirmation(""))
        val renamed = command("---\ndescription: Review\n---\nReview \$ARGUMENTS")
        assertNotEquals(plain.fingerprint, renamed.fingerprint)
        val shell = command("\uFEFF---\r\ndescription: Review\r\n---\r\nReview !`git diff`")
        assertTrue(shell.shell.requiresConfirmation(""))
        assertTrue(command("Review !`git diff`\n---\nDetails").shell.requiresConfirmation(""))
        assertTrue(command("----\nReview !`git diff`\n---\nDetails").shell.requiresConfirmation(""))
        val tagged = command("---yaml\ndescription: 'Explain !`git diff`'\n---\nReview")
        assertFalse(tagged.shell.requiresConfirmation(""))
    }

    @Test
    fun offlineReviewOmitsSkippedOrAmbiguousCommandsWithoutFallingBackToLegacyFiles() {
        val root = temp.root.toPath().toRealPath()
        val project = Files.createDirectories(root.resolve(".opencode/commands"))
        val legacy = Files.createDirectories(root.resolve(".opencode/command"))
        Files.writeString(legacy.resolve("check.md"), "Other command")
        Files.writeString(project.resolve("review.md"), "---\nagent: on\n---\nReview")
        for (invalid in
            listOf(
                "---\nsubagent: yes\n---\nSkipped",
                "---yaml\nsubtask: off\n---\nSkipped",
                "---yaml\ndescription: Check: a change\n---\nSkipped",
                "---\ndescription: [Unclosed: tag\n---\nSkipped",
                "---\ndescription: [Team] Review: code\n---\nSkipped",
                "---\nother: !!null invalid\n---\nSkipped",
                "---unknown\nagent: build\n---\nUnsupported",
                "---\nmodel: invalid\n---\nSkipped",
                "---\ndescription: Missing body\n---\n  ",
                "---\ndescription: Unclosed\n",
            )) {
            Files.writeString(project.resolve("check.md"), invalid)
            assertNull(invalid, OpenCodeCustomCommandSource.read(root.toString(), "check"))
            assertEquals(
                invalid,
                listOf("review"),
                OpenCodeCustomCommandSource.discover(root.toString())!!.map { it.name },
            )
        }
    }

    @Test
    fun vcsHistoryArgumentsRequireValidHashesFromOneMatchingRepository() {
        val root = temp.newFolder("repo")
        Files.createDirectory(root.toPath().resolve(".git"))
        val subdirectory = Files.createDirectory(root.toPath().resolve("app")).toString()
        val other = temp.newFolder("other").path
        val commits = listOf(root.path to "abc123", root.path to "def456")
        assertEquals(
            "abc123 def456",
            vcsCustomCommandArguments(commits, subdirectory),
        )
        assertNull(vcsCustomCommandArguments(emptyList(), root.path))
        assertNull(vcsCustomCommandArguments(commits, other))
        assertNull(vcsCustomCommandArguments(commits + (other to "abc123"), root.path))
        assertNull(vcsCustomCommandArguments(commits + (root.path to "bad hash"), root.path))
    }

    @Test
    fun discoversOnlyBoundedRegularMarkdownCommandsInProjectCommandsDirectory() {
        val root = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(root.resolve(".opencode/commands"))
        Files.writeString(commands.resolve("safe.md"), "Explain $1")
        Files.writeString(commands.resolve("ignored.txt"), "ignored")
        Files.createSymbolicLink(commands.resolve("linked.md"), commands.resolve("safe.md"))
        Files.writeString(commands.resolve("large.md"), "x".repeat(64 * 1024 + 1))
        Files.writeString(commands.resolve("a".repeat(129) + ".md"), "Too long to run")
        Files.writeString(commands.resolve("blank.md"), " \n")
        Files.write(commands.resolve("binary.md"), byteArrayOf(0xc3.toByte(), 0x28))

        val found = OpenCodeCustomCommandSource.discover(root.toString())!!

        assertEquals(listOf("safe"), found.map { it.name })
        assertEquals(64, found.single().fingerprint.length)
        assertEquals(
            OpenCodeCustomCommandSource.read(root.toString(), "safe")!!.preview(),
            found.single(),
        )
        assertNull(OpenCodeCustomCommandSource.read(root.toString(), "../safe"))
        assertNull(OpenCodeCustomCommandSource.read(temp.newFolder("missing").path, "safe"))

        val external = Files.createDirectories(root.resolve("external"))
        Files.writeString(external.resolve("outside.md"), "Outside")
        val linkedRoot = temp.newFolder("linked-root").toPath().toRealPath()
        Files.createDirectories(linkedRoot.resolve(".opencode"))
        Files.createSymbolicLink(linkedRoot.resolve(".opencode/commands"), external)
        assertTrue(OpenCodeCustomCommandSource.discover(linkedRoot.toString())!!.isEmpty())
    }

    @Test
    fun offlineDiscoveryFollowsNestedCommandNamesAndPrefersThePluralDirectory() {
        val root = temp.newFolder("repo").toPath().toRealPath()
        val commands = Files.createDirectories(root.resolve(".opencode/commands/team"))
        val legacy = Files.createDirectories(root.resolve(".opencode/command/team"))
        val preferred = Files.writeString(commands.resolve("review.md"), "Preferred")
        val fallback = Files.writeString(legacy.resolve("review.md"), "Legacy")
        Files.writeString(legacy.resolve("audit.md"), "Audit changes")
        Files.writeString(legacy.resolve("audit.ocwp.json"), """{"contexts":["tools"]}""")
        Files.writeString(commands.resolve(".private.md"), "Hidden name")
        Files.writeString(commands.resolve("notes.txt"), "Other file")
        val outside = temp.newFolder("outside").toPath()
        Files.writeString(outside.resolve("other.md"), "External")
        Files.createSymbolicLink(commands.resolve("linked"), outside)
        fun discover() =
            OpenCodeCustomCommandSource.discover(root.toString())!!.associateBy { it.name }
        fun review() = OpenCodeCustomCommandSource.read(root.toString(), "team/review")

        val found = discover()
        assertEquals(listOf("team/audit", "team/review"), found.keys.toList())
        assertEquals(setOf("tools"), found.getValue("team/audit").presentation.contexts)
        assertEquals(preferred, found.getValue("team/review").origin.path)
        assertEquals(review()!!.preview(), found["team/review"])
        Files.writeString(preferred, " ")
        assertNull(review())
        assertFalse("team/review" in discover())
        Files.delete(preferred)
        Files.createSymbolicLink(preferred, fallback)
        assertNull(review())
        assertFalse("team/review" in discover())
        Files.delete(preferred)
        assertEquals(fallback, review()!!.sourcePath)
        assertEquals(review()!!.preview(), discover()["team/review"])
        if (java.io.File.separatorChar != '\\') {
            Files.writeString(commands.parent.resolve("team\\review.md"), "Literal backslash")
            assertNull(review())
            assertEquals(setOf("team/audit"), discover().keys)
        }
    }

    @Test
    fun offlineDiscoveryDiscardsAnIncompleteScan() {
        val root = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(root.resolve(".opencode/commands"))
        Files.writeString(commands.resolve("one.md"), "First")
        Files.writeString(commands.resolve("two.md"), "Second")
        var checks = 0
        assertNull(OpenCodeCustomCommandSource.discover(root.toString()) { ++checks < 3 })
        assertEquals(3, checks)
        assertEquals(2, OpenCodeCustomCommandSource.discover(root.toString())!!.size)
    }

    @Test
    fun integrationPlacementDefaultsToEverywhereAndSupportsLocalSidecar() {
        val root = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(root.resolve(".opencode/commands"))
        Files.writeString(commands.resolve("everywhere.md"), "Explain $1")
        Files.writeString(commands.resolve("review.md"), "Review $1")
        Files.writeString(
            commands.resolve("review.ocwp.json"),
            """{"contexts":["vcs-history","tools"]}""",
        )
        Files.writeString(commands.resolve("hidden.md"), "Hidden $1")
        Files.writeString(commands.resolve("hidden.ocwp.json"), """{"hidden":true}""")

        val found = OpenCodeCustomCommandSource.discover(root.toString())!!.associateBy { it.name }
        assertTrue(
            found
                .getValue("everywhere")
                .presentation
                .visibleIn(OpenCodeCustomCommandContext.EDITOR),
        )
        assertTrue(
            found
                .getValue("everywhere")
                .presentation
                .visibleIn(OpenCodeCustomCommandContext.VCS_HISTORY),
        )
        assertTrue(
            found.getValue("everywhere").presentation.visibleIn(OpenCodeCustomCommandContext.TOOLS),
        )
        assertTrue(
            found
                .getValue("review")
                .presentation
                .visibleIn(OpenCodeCustomCommandContext.VCS_HISTORY),
        )
        assertFalse(
            found.getValue("review").presentation.visibleIn(OpenCodeCustomCommandContext.EDITOR),
        )
        assertFalse(
            found.getValue("hidden").presentation.visibleIn(OpenCodeCustomCommandContext.TOOLS),
        )

        Files.writeString(commands.resolve("hidden.ocwp.json"), "not-json")
        val invalid = OpenCodeCustomCommandSource.read(root.toString(), "hidden")!!
        assertFalse(invalid.presentation.visibleIn(OpenCodeCustomCommandContext.TOOLS))
    }

    @Test
    fun malformedMenuRestrictionsCannotMakeACommandVisibleEverywhere() {
        val root = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(root.resolve(".opencode/commands"))
        Files.writeString(commands.resolve("review.md"), "Review $1")
        val placement = commands.resolve("review.ocwp.json")
        fun read(json: String): Set<String> {
            Files.writeString(placement, json)
            val presentation =
                OpenCodeCustomCommandSource.read(root.toString(), "review")!!.presentation
            return OpenCodeCustomCommandContext.all.filterTo(linkedSetOf(), presentation::visibleIn)
        }
        assertEquals(OpenCodeCustomCommandContext.all, read("""{"hidden":false}"""))
        assertEquals(setOf("vcs-history"), read("""{"contexts":["vcs-history"]}"""))
        assertEquals(OpenCodeCustomCommandContext.all, read("""{"contexts":["*"]}"""))
        for (invalid in
            listOf(
                """{"context":["vcs-history"]}""",
                """{"hidden":true,"hidden":false}""",
                """{"contexts":[],"contexts":["*"]}""",
                """{"contexts":["tools","tools"]}""",
                """{"contexts":["tools","edtor"]}""",
                """{contexts:['tools']}""",
                """{"contexts":[7]}""",
                """{"hidden":null}""",
                """{"hidden":false} {}""",
            )) {
            assertTrue(invalid, read(invalid).isEmpty())
        }
    }

    @Test
    fun discoveryKeepsOnlyNameFingerprintAndMenuPlacement() {
        val root = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(root.resolve(".opencode/commands"))
        Files.writeString(commands.resolve("safe.md"), "SAFE SOURCE")
        val command = OpenCodeCustomCommandSource.read(root.toString(), "safe")!!
        val preview = OpenCodeCustomCommandSource.discover(root.toString())!!.single()

        assertEquals(command.preview(), preview)
        assertEquals("safe", preview.name)
        assertEquals(command.fingerprint, preview.fingerprint)
        assertFalse(preview.toString().contains("SAFE SOURCE"))
    }

    @Test
    fun sourceAndProjectChangesInvalidateFingerprintsAndApprovalKeys() {
        val root = temp.root.toPath().toRealPath()
        val commands = Files.createDirectories(root.resolve(".opencode/commands"))
        val source = commands.resolve("review.md")
        Files.writeString(source, "Review $1")
        val first = OpenCodeCustomCommandSource.read(root.toString(), "review")!!
        Files.writeString(source, "Review deeply: $1")
        val changed = OpenCodeCustomCommandSource.read(root.toString(), "review")!!

        assertNotEquals(first.fingerprint, changed.fingerprint)
        assertNotNull(first.approval(root.toString()))
        assertNotEquals(
            first.approval(root.toString())!!.key,
            first.copy(name = "other").approval(root.toString())!!.key,
        )
    }

    @Test
    fun auditRetainsEachCommandOutcomeAndDiscardsUnknownValues() {
        val store = OpenCodeCustomCommandApprovalStore()
        val results =
            listOf(OpenCodeCustomCommandSendResult.Sent) +
                OpenCodeCustomCommandSendResult.Failure.entries
        for (result in results) store.recordAudit(null, "a".repeat(64), "review", result)
        val saved = store.state
        saved.audit.add(saved.audit.first().copy().apply { outcome = "unknown" })
        store.loadState(saved)
        assertEquals(
            listOf("SENT") + OpenCodeCustomCommandSendResult.Failure.entries.map { it.name },
            store.audit.map { it.outcome },
        )
    }

    @Test
    fun approvalPersistsOnlyHashAndChangedFingerprintRequiresNewApproval() {
        val store = OpenCodeCustomCommandApprovalStore()
        val approval = OpenCodeCustomCommandApproval("b".repeat(64), "review", "a".repeat(64))
        assertFalse(store.isApproved(approval))

        store.approve(approval)
        assertTrue(store.isApproved(approval))
        assertEquals(listOf(approval), store.approvedAt(approval.locationKey))
        assertTrue(store.approvedAt("c".repeat(64)).isEmpty())
        val snapshot = store.state
        assertEquals(mapOf(approval.key to approval.fingerprint), snapshot.approvals)
        assertFalse(store.isApproved(approval.copy(fingerprint = "b".repeat(64))))

        val longName =
            OpenCodeCustomCommandApproval("b".repeat(64), "n".repeat(240), "c".repeat(64))
        store.approve(longName)
        val longSnapshot = store.state
        store.loadState(longSnapshot)
        assertTrue(store.isApproved(longName))

        repeat(105) { index ->
            store.recordAudit(
                approval,
                approval.locationKey,
                approval.name,
                OpenCodeCustomCommandSendResult.Sent,
                index.toLong() + 1,
            )
        }
        assertEquals(100, store.audit.size)
        assertTrue(store.audit.none { it.locationKey.contains("/") })
        assertTrue(store.audit.none { it.fingerprint.length != 64 })

        val beforeInvalid = store.audit.size
        store.recordAudit(
            approval,
            "/private/project-with-token",
            "secret\ncommand",
            OpenCodeCustomCommandSendResult.Failure.PROMPT_NOT_CONFIRMED,
        )
        assertEquals(beforeInvalid, store.audit.size)

        store.revoke(approval.locationKey, approval.name)
        assertFalse(store.isApproved(approval))
    }
}
