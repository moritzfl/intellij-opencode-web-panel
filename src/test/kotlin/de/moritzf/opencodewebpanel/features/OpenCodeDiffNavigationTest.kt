package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeSnapshotFileDiff
import de.moritzf.opencodewebpanel.server.OpenCodeToolPartChange
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeDiffNavigationTest {

    private fun diff(file: String) =
        OpenCodeSnapshotFileDiff(
            file = file,
            patch = "--- a/$file\n+++ b/$file\n@@ -1 +1 @@\n-old\n+new\n",
            additions = 1,
            deletions = 1,
            status = "modified",
        )

    @Test
    fun lastTurnReviewRequiresTheVisibleUserOnlyOnClassicSolid() {
        val turn =
            """{"messageID":"msg_last","filePath":"readme.md","partID":"","vcsMode":"","frontend":"solid-review",
            "reviewLocation":{"sessionID":"ses_first","directory":"/project"}}"""
        val latest = turn.replace("msg_last", "")
        val git = latest.replace("\"vcsMode\":\"\"", "\"vcsMode\":\"working\"")
        for (protocol in
            listOf(OpenCodeWireProtocol.V1_18, OpenCodeWireProtocol.V1_18_EMBEDDED_V2)) {
            assertEquals("msg_last", OpenCodeDiffNavigation.parseTarget(turn, protocol)?.messageID)
            assertNull(OpenCodeDiffNavigation.parseTarget(latest, protocol))
            assertNull(
                OpenCodeDiffNavigation.parseTarget(
                    turn.replace("solid-review", "rune-review"),
                    protocol,
                ),
            )
            assertEquals("working", OpenCodeDiffNavigation.parseTarget(git, protocol)?.vcsMode)
        }
        assertNull(OpenCodeDiffNavigation.parseTarget(turn, OpenCodeWireProtocol.V2_CLI))
        assertNull(OpenCodeDiffNavigation.parseTarget(latest, OpenCodeWireProtocol.UNKNOWN))
    }

    @Test
    fun structuredReviewTargetsKeepLiteralPathsAndRejectMalformedOrConflictingFields() {
        val json =
            """{"messageID":"","filePath":"  dir/\n100%20 #?:.md:42 ","partID":"","vcsMode":"working","frontend":"rune-review",
              "reviewLocation":{"sessionID":"ses_first","directory":"/actual "}}"""
        val target = checkNotNull(OpenCodeDiffNavigation.parseTarget(json))
        assertEquals("  dir/\n100%20 #?:.md:42 ", target.filePath)
        assertEquals("working", target.vcsMode)
        assertTrue(target.matchesLocation("ses_first", "/actual "))
        assertTrue(!target.matchesLocation("ses_first", "/actual"))
        assertTrue(!target.matchesLocation("ses_second", "/actual "))
        assertTrue(!target.matchesLocation(null, "/actual "))
        assertNull(OpenCodeDiffNavigation.parseTarget(json.replace("reviewLocation", "unused")))
        assertNull(OpenCodeDiffNavigation.parseTarget(json.replace("ses_first", "bad")))
        assertNull(OpenCodeDiffNavigation.parseTarget(json.replace("/actual ", "relative")))
        val solid = json.replace("rune-review", "solid-review")
        for (mode in listOf("working", "branch", "")) {
            val review =
                checkNotNull(OpenCodeDiffNavigation.parseTarget(solid.replace("working", mode)))
            assertEquals(mode.ifEmpty { null }, review.vcsMode)
            assertTrue(review.matchesLocation("ses_first", "/actual "))
            assertTrue(!review.matchesLocation("ses_second", "/actual "))
            assertTrue(!review.matchesLocation("ses_first", "/actual"))
        }
        assertNull(OpenCodeDiffNavigation.parseTarget(solid.replace("reviewLocation", "unused")))
        assertNull(OpenCodeDiffNavigation.parseTarget(solid.replace("solid-review", "")))
        assertNull(
            OpenCodeDiffNavigation.parseTarget(
                """{"messageID":"","filePath":"README.md","partID":"","vcsMode":"branch","frontend":""}""",
            ),
        )
        assertNull(OpenCodeDiffNavigation.parseTarget(json.replace("working", "unknown")))
        assertNull(
            OpenCodeDiffNavigation.parseTarget(
                json.replace(""""messageID":""", """"messageID":"msg_other"""),
            ),
        )
        assertNull(
            OpenCodeDiffNavigation.parseTarget(json.replace(""""partID":""""", """"partID":[]""")),
        )
        assertNull(OpenCodeDiffNavigation.parseTarget("msg_x\nfile\n\n\nrune"))
        assertNull(OpenCodeDiffNavigation.parseTarget(json.replace("rune-review", "rune-summary")))
        assertNull(OpenCodeDiffNavigation.parseTarget(json.replace("rune-review", "other")))
        val tool =
            """{"messageID":"msg_turn","filePath":"src/Main.kt","partID":"call-1","vcsMode":"","frontend":"rune","messageByPart":{"call-1":"msg_answer"}}"""
        assertEquals(
            "call-1",
            OpenCodeDiffNavigation.parseTarget(tool)?.tool?.messageByPart?.keys?.single(),
        )
        assertNull(OpenCodeDiffNavigation.parseTarget(tool.replace("msg_answer", "msg_../file")))
        assertNull(OpenCodeDiffNavigation.parseTarget(tool.replace("messageByPart", "other")))
        assertEquals(
            "call-1.a:b|c+=d",
            OpenCodeDiffNavigation.parseTarget(tool.replace("call-1", "call-1.a:b|c+=d"))
                ?.tool
                ?.messageByPart
                ?.keys
                ?.single(),
        )
        for (invalid in
            listOf(
                "",
                "call-1,",
                "call-1,,call-2",
                " call-1",
                "call-1,call-2",
                "bad id",
                "exec:file:1:src/A.kt",
                "call#1",
            )) {
            assertNull(OpenCodeDiffNavigation.parseTarget(tool.replace("call-1", invalid)))
        }
    }

    @Test
    fun solidTimelineRequiresAnAssistantForEveryChangeButNoneForTheTurn() {
        val row =
            """{"messageID":"msg_turn","filePath":"A.kt","partID":"edit,write","vcsMode":"","frontend":"solid",
            "messageByPart":{"write":"msg_b","edit":"msg_a"}}"""
        val summary = row.replace("A.kt", "").replace("solid", "solid-summary")
        for (payload in listOf(row, summary)) {
            val target = checkNotNull(OpenCodeDiffNavigation.parseTarget(payload))
            assertEquals(listOf("edit", "write"), target.tool?.messageByPart?.keys?.toList())
            assertNull(
                OpenCodeDiffNavigation.parseTarget(payload.replace("messageByPart", "other")),
            )
            assertNull(OpenCodeDiffNavigation.parseTarget(payload.replace("msg_turn", "")))
            assertNull(
                OpenCodeDiffNavigation.parseTarget(payload.replace("edit,write", "edit,edit")),
            )
            assertNull(OpenCodeDiffNavigation.parseTarget(payload.replace("solid", "")))
            assertNull(OpenCodeDiffNavigation.parseTarget(payload, OpenCodeWireProtocol.V1_18))
            val classic = payload.replace("edit", "prt_edit").replace("write", "prt_write")
            assertEquals(
                listOf("prt_edit", "prt_write"),
                OpenCodeDiffNavigation.parseTarget(classic, OpenCodeWireProtocol.V1_18)
                    ?.tool
                    ?.messageByPart
                    ?.keys
                    ?.toList(),
            )
        }
        val turn =
            """{"messageID":"msg_turn","filePath":"A.kt","partID":"","vcsMode":"","frontend":"solid-turn"}"""
        assertEquals("msg_turn", OpenCodeDiffNavigation.parseTarget(turn)?.messageID)
        assertNull(OpenCodeDiffNavigation.parseTarget(turn.replace("msg_turn", "")))
        assertNull(OpenCodeDiffNavigation.parseTarget(row.replace("solid", "solid-turn")))
    }

    @Test
    fun runeTimelineDisclosuresAndChangedFilesUseDifferentOwners() {
        val group =
            """{"messageID":"msg_turn","filePath":"","partID":"call-1,call-2","vcsMode":"","frontend":"rune-summary","messageByPart":{"call-1":"msg_a","call-2":"msg_b"}}"""
        assertEquals(
            mapOf("call-1" to "msg_a", "call-2" to "msg_b"),
            OpenCodeDiffNavigation.parseTarget(group)?.tool?.messageByPart,
        )
        assertNull(
            OpenCodeDiffNavigation.parseTarget(group.replace(""""call-2":""", """"other":""")),
        )
        assertNull(OpenCodeDiffNavigation.parseTarget(group.replace(""","call-2":"msg_b"""", "")))
        assertNull(OpenCodeDiffNavigation.parseTarget(group.replace(""""msg_b"""", "null")))
        for (invalid in listOf("", "call-1,call-1", "call-1, call-2", "call-1,\\u0000")) {
            assertNull(OpenCodeDiffNavigation.parseTarget(group.replace("call-1,call-2", invalid)))
        }
        val turn =
            """{"messageID":"msg_turn","filePath":"Makefile","partID":"","vcsMode":"","frontend":"rune-turn"}"""
        assertEquals("Makefile", OpenCodeDiffNavigation.parseTarget(turn)?.filePath)
        assertNull(OpenCodeDiffNavigation.parseTarget(turn.replace("msg_turn", "")))
        assertNull(OpenCodeDiffNavigation.parseTarget(turn.replace("rune-turn", "rune-review")))
        assertNull(OpenCodeDiffNavigation.parseTarget(turn.replace("rune-turn", "rune-summary")))
    }

    @Test
    fun aMergedScriptCardRequiresAnOrderedFileListForEveryAssistantBoundPart() {
        val payload =
            """{"messageID":"msg_turn","filePath":"src/A.kt","partID":"call_1,call_2","vcsMode":"","frontend":"rune",
                "messageByPart":{"call_1":"msg_a","call_2":"msg_b"},
                "scriptFiles":{"call_1":["src/A.kt","file\n100%20 #?:.md"],"call_2":["src/A.kt"]}}"""
        val target = checkNotNull(OpenCodeDiffNavigation.parseTarget(payload))
        assertEquals(
            listOf("src/A.kt", "file\n100%20 #?:.md"),
            target.tool?.scriptFiles?.get("call_1"),
        )
        for (invalid in listOf("null", "[]", "[1]", """[""]""", """["\u0000"]""")) {
            assertNull(
                OpenCodeDiffNavigation.parseTarget(payload.replace("""["src/A.kt"]""", invalid)),
            )
        }
        assertNull(
            OpenCodeDiffNavigation.parseTarget(payload.replace(""""call_2":[""", """"call_3":[""")),
        )
        assertNull(
            OpenCodeDiffNavigation.parseTarget(payload.replace(""","call_2":["src/A.kt"]""", "")),
        )
        assertNull(OpenCodeDiffNavigation.parseTarget(payload.replace("scriptFiles", "ignored")))
    }

    @Test
    fun exactReviewDoesNotSelectAWhitespaceSiblingOrAUniqueSuffix() {
        val file = diff("src/File.kt")
        val spaced = diff("src/File.kt ")
        val other = diff("SRC/FILE.KT")
        val all = listOf(file, spaced, other)
        assertEquals(
            listOf(spaced),
            OpenCodeDiffNavigation.selectDiffs(all, spaced.file, false),
        )
        assertEquals(listOf(file), OpenCodeDiffNavigation.selectDiffs(all, file.file, false))
        assertNull(OpenCodeDiffNavigation.selectDiffs(all, "src/file.kt", false))
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.selectDiffs(listOf(file), "File.kt", true),
        )
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.selectDiffs(listOf(file), spaced.file, true),
        )
    }

    @Test
    fun absoluteAndRelativePathsAreOnlyEquivalentUnderTheClickedDirectory() {
        val change = diff("/workspace/src/Main.kt")
        fun matching(path: String, caseSensitive: Boolean = true) =
            checkNotNull(
                OpenCodeDiffNavigation.selectDiffs(
                    listOf(change),
                    path,
                    caseSensitive,
                    "/workspace/",
                ),
            )
        assertEquals(listOf(change), matching("src/Main.kt"))
        assertEquals(listOf(change), matching("./src/Main.kt"))
        assertEquals(listOf(change), matching("src/main.kt", false))
        assertTrue(matching("src/main.kt").isEmpty())
        assertTrue(matching("Main.kt").isEmpty())
        assertTrue(matching("/other/src/Main.kt").isEmpty())
        assertTrue(matching("/src/Main.kt").isEmpty())
        assertTrue(matching("workspace/src/Main.kt").isEmpty())
    }

    @Test
    fun conflictingAliasesAreNeitherAnUntrackedFileNorAPartialTurn() {
        val changes = listOf(diff("/workspace/src/New.kt"), diff("./src/New.kt"))
        val file = "src/New.kt"
        assertNull(OpenCodeDiffNavigation.selectDiffs(changes, file, true, "/workspace"))
        assertNull(
            OpenCodeDiffNavigation.resolveToolDiffs(
                listOf(OpenCodeToolPartChange(emptyList(), file)),
                file,
                "/workspace",
                true,
            ) {
                changes
            },
        )
        val exact = diff(file)
        assertEquals(
            listOf(exact),
            OpenCodeDiffNavigation.selectDiffs(changes + exact, file, true, "/workspace"),
        )
    }

    @Test
    fun selectDiffsDoesNotFallBackToWholeTurnOnMismatch() {
        val diffs = listOf(diff("src/a/Main.kt"), diff("src/b/Main.kt"))
        assertEquals(
            listOf(diffs[0]),
            OpenCodeDiffNavigation.selectDiffs(diffs, "src/a/Main.kt", caseSensitive = true),
        )
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.selectDiffs(diffs, "src/c/Main.kt", caseSensitive = true),
        )
        assertEquals(diffs, OpenCodeDiffNavigation.selectDiffs(diffs, null))
    }

    @Test
    fun exactMatchWinsAndAmbiguousSuffixIsRejected() {
        val exact = diff("src/Main.kt")
        val nested = diff("packages/app/src/Main.kt")
        assertEquals(
            listOf(exact),
            OpenCodeDiffNavigation.selectDiffs(
                listOf(exact, nested),
                "src/Main.kt",
                caseSensitive = true,
            ),
        )
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.selectDiffs(
                listOf(diff("src/a/Main.kt"), diff("src/b/Main.kt")),
                "Main.kt",
                caseSensitive = true,
            ),
        )
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.selectDiffs(
                listOf(diff("Foo.kt"), diff("foo.kt")),
                "FOO.kt",
                caseSensitive = true,
            ),
        )
    }

    @Test
    fun missingWorkingTreeDiffOpensTheWorkspaceFileButOtherModesStayDiffs() {
        assertEquals(
            "src/New.kt",
            OpenCodeDiffNavigation.workspaceFileFallback("working", "src/New.kt", emptyList()),
        )
        assertNull(
            OpenCodeDiffNavigation.workspaceFileFallback(
                "working",
                "src/Main.kt",
                listOf(diff("src/Main.kt")),
            ),
        )
        assertNull(
            OpenCodeDiffNavigation.workspaceFileFallback(
                "working",
                "src/Broken.kt",
                listOf(diff("src/Broken.kt").copy(patch = "not a unified diff")),
            ),
        )
        assertNull(
            OpenCodeDiffNavigation.workspaceFileFallback("branch", "src/New.kt", emptyList()),
        )
        assertNull(OpenCodeDiffNavigation.workspaceFileFallback(null, "src/New.kt", emptyList()))
        assertNull(OpenCodeDiffNavigation.workspaceFileFallback("working", null, emptyList()))
    }

    @Test
    fun sourceNeedsTheExactToolPathEvenWhenTheEditorNeedsNoLineHint() {
        val patch = diff("/workspace/src/A.kt")
        val recorded = diff("no patch.kt").copy(patch = null)
        val changes =
            listOf(
                OpenCodeToolPartChange(listOf(patch)),
                OpenCodeToolPartChange(listOf(recorded), recordedScript = true),
                OpenCodeToolPartChange(emptyList(), "/workspace/src/B.kt"),
            )
        fun source(path: String) =
            OpenCodeDiffNavigation.selectToolSource(changes, path, "/workspace", true)
        assertEquals(listOf(patch), source("src/A.kt"))
        assertEquals(listOf(recorded), source("no patch.kt"))
        assertEquals(emptyList<OpenCodeSnapshotFileDiff>(), source("src/B.kt"))
        assertNull(source("src/a.kt"))
        assertNull(source("B.kt"))
        assertNull(source("other/no patch.kt"))
        assertNull(source("stale.kt"))
        assertNull(
            OpenCodeDiffNavigation.selectToolSource(
                changes + OpenCodeToolPartChange(listOf(diff("./src/A.kt"))),
                "src/A.kt",
                "/workspace",
                true,
            ),
        )
        val aliases = changes + OpenCodeToolPartChange(emptyList(), "./src/A.kt")
        assertNull(OpenCodeDiffNavigation.selectToolSource(aliases, "src/A.kt", "/workspace", true))
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.selectToolSource(aliases, "./src/A.kt", "/workspace", true),
        )
    }

    @Test
    fun groupedPartDiffsFilterGloballyAndPreserveRepeatedPathOrder() {
        val first = diff("src/A.kt").copy(patch = "first")
        val second = diff("src/A.kt").copy(patch = "second")
        val other = diff("src/B.kt")
        val changes =
            listOf(
                OpenCodeToolPartChange(listOf(first)),
                OpenCodeToolPartChange(listOf(other, second)),
            )

        assertEquals(
            listOf(first, other, second),
            OpenCodeDiffNavigation.resolveToolDiffs(
                changes,
                null,
                "/workspace",
                caseSensitive = true,
            ),
        )
        assertEquals(
            listOf(first, second),
            OpenCodeDiffNavigation.resolveToolDiffs(
                changes,
                "src/A.kt",
                "/workspace",
                caseSensitive = true,
            ),
        )
        assertEquals(
            listOf(other),
            OpenCodeDiffNavigation.resolveToolDiffs(
                changes,
                "src/B.kt",
                "/workspace",
                caseSensitive = true,
            ),
        )
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.resolveToolDiffs(
                listOf(OpenCodeToolPartChange(listOf(first))),
                "src/missing.kt",
                "/workspace",
                caseSensitive = true,
            ),
        )
    }

    @Test
    fun groupedSnapshotFallbackRequiresAnOwnedWriteAndPreservesToolOrder() {
        val a = diff("src/A.kt")
        val b = diff("src/B.kt")
        val snapshot = listOf(a, b)
        val writes = listOf(OpenCodeToolPartChange(emptyList(), fileHint = "/workspace/src/B.kt"))
        val direct = diff("src/C.kt")
        val mixed = listOf(OpenCodeToolPartChange(listOf(direct))) + writes
        var loads = 0
        fun resolve(changes: List<OpenCodeToolPartChange>, path: String?) =
            OpenCodeDiffNavigation.resolveToolDiffs(changes, path, "/workspace", true) {
                loads++
                snapshot
            }
        assertEquals(emptyList<OpenCodeSnapshotFileDiff>(), resolve(emptyList(), a.file))
        assertEquals(emptyList<OpenCodeSnapshotFileDiff>(), resolve(mixed, a.file))
        assertEquals(emptyList<OpenCodeSnapshotFileDiff>(), resolve(writes, "B.kt"))
        assertEquals(listOf(direct), resolve(mixed, direct.file))
        assertEquals(0, loads)
        assertEquals(listOf(b), resolve(mixed, b.file))
        assertEquals(listOf(direct, b), resolve(mixed + writes, null))
        assertEquals(2, loads)
        assertNull(OpenCodeDiffNavigation.resolveToolDiffs(writes, null, "/workspace") { null })
    }

    @Test
    fun aScriptMayMixInlinePatchesWithExactTurnFilesButCannotClaimTheWholeTurn() {
        val a = diff("src/A.kt")
        val b = diff("src/B.kt")
        val c = diff("removed.kt").copy(status = "deleted")
        val raw =
            listOf(a.copy(file = "/workspace/src/A.kt", patch = null), b, c.copy(patch = null))
        val change = OpenCodeToolPartChange(raw, recordedScript = true)
        var loads = 0
        fun resolve(path: String?) =
            OpenCodeDiffNavigation.resolveToolDiffs(listOf(change), path, "/workspace", true) {
                loads++
                listOf(diff("A.kt"), c, b.copy(patch = "wrong patch"), a)
            }
        assertEquals(listOf(b), resolve(b.file))
        assertEquals(emptyList<OpenCodeSnapshotFileDiff>(), resolve("A.kt"))
        assertEquals(0, loads)
        assertEquals(listOf(a, b, c), resolve(null))
        assertEquals(1, loads)
        assertEquals(listOf(a), resolve(a.file))
        assertEquals(listOf(c), resolve(c.file))
        assertEquals(3, loads)
        assertNull(
            OpenCodeDiffNavigation.resolveToolDiffs(listOf(change), a.file, "/workspace") { null },
        )
        assertEquals(
            raw,
            OpenCodeDiffNavigation.resolveToolDiffs(
                listOf(OpenCodeToolPartChange(raw)),
                null,
                "/workspace",
            ) {
                error("Unverified metadata must never claim a turn patch")
            },
        )
    }

    @Test
    fun aSingleToolPatchCannotProvideALineOrADiffForADifferentFile() {
        val a = diff("src/A.kt")
        val b = diff("src/B.kt")
        val tool = listOf(OpenCodeToolPartChange(listOf(a)))
        assertEquals(listOf(a), OpenCodeDiffNavigation.resolveToolDiffs(tool, null, "/workspace"))
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.resolveToolDiffs(tool, b.file, "/workspace") { listOf(b) },
        )
    }

    @Test
    fun toolDiffFailureDistinguishesSnapshotFailureFromAmbiguousAliases() {
        val write = OpenCodeToolPartChange(emptyList(), fileHint = "src/A.kt")
        var ambiguous = false
        assertNull(
            OpenCodeDiffNavigation.resolveToolDiffs(
                listOf(write),
                "src/A.kt",
                "/workspace",
                onAmbiguous = { ambiguous = true },
            ) {
                null
            },
        )
        assertEquals(false, ambiguous)

        val aliases =
            OpenCodeToolPartChange(
                listOf(diff("/workspace/src/A.kt"), diff("./src/A.kt")),
            )
        assertNull(
            OpenCodeDiffNavigation.resolveToolDiffs(
                listOf(aliases),
                "src/A.kt",
                "/workspace",
                onAmbiguous = { ambiguous = true },
            ),
        )
        assertEquals(true, ambiguous)
    }

    @Test
    fun diffFailureFallbackKeepsTheVerifiedFileAndApproximateLine() {
        val target =
            OpenCodeDiffNavigation.Target(
                messageID = "msg_turn",
                filePath = "docs/validation-limitations.md",
                tool = null,
                vcsMode = null,
                reviewLocation = null,
            )
        val patch =
            diff("docs/validation-limitations.md").copy(patch = "@@ -10,1 +10,1 @@\n-old\n+new\n")
        val planned = OpenCodeDiffNavigation.planFileFallback(target, listOf(patch), "/workspace")
        assertEquals("docs/validation-limitations.md", planned?.filePath)
        assertEquals(9, planned?.line)

        val unloaded = OpenCodeDiffNavigation.planFileFallback(target, null, "/workspace")
        assertEquals("docs/validation-limitations.md", unloaded?.filePath)
        assertNull(unloaded?.line)
        val absent =
            OpenCodeDiffNavigation.planFileFallback(
                target,
                listOf(diff("docs/other.md")),
                "/workspace",
            )
        assertEquals("docs/validation-limitations.md", absent?.filePath)
        assertNull(absent?.line)
        assertNull(
            OpenCodeDiffNavigation.planFileFallback(
                target,
                listOf(
                    diff("/workspace/docs/validation-limitations.md"),
                    diff("./docs/validation-limitations.md"),
                ),
                "/workspace",
            ),
        )
        assertNull(
            OpenCodeDiffNavigation.planFileFallback(
                target.copy(filePath = null),
                null,
                "/workspace",
            ),
        )
    }
}
