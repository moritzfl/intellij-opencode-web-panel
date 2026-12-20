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
        assertEquals("call-1", OpenCodeDiffNavigation.parseTarget(tool)?.partID)
        assertNull(OpenCodeDiffNavigation.parseTarget(tool.replace("msg_answer", "msg_../file")))
        assertNull(OpenCodeDiffNavigation.parseTarget(tool.replace("messageByPart", "other")))
        for (invalid in
            listOf("", "call-1,", "call-1,,call-2", " call-1", "call-1,call-2", "bad id")) {
            assertNull(OpenCodeDiffNavigation.parseTarget(tool.replace("call-1", invalid)))
        }
    }

    @Test
    fun runeTimelineDisclosuresAndChangedFilesUseDifferentOwners() {
        val group =
            """{"messageID":"msg_turn","filePath":"","partID":"call-1,call-2","vcsMode":"","frontend":"rune-summary","messageByPart":{"call-1":"msg_a","call-2":"msg_b"}}"""
        assertEquals("call-1,call-2", OpenCodeDiffNavigation.parseTarget(group)?.partID)
        assertEquals(
            mapOf("call-1" to "msg_a", "call-2" to "msg_b"),
            OpenCodeDiffNavigation.parseTarget(group)?.messageByPart,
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
        assertEquals(listOf("src/A.kt", "file\n100%20 #?:.md"), target.scriptFiles["call_1"])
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
    fun groupedPartIdsPreserveOrderAndIgnoreBlankEntries() {
        assertEquals(
            listOf("call-edit-0", "call-write-1", "call-patch-2"),
            OpenCodeDiffNavigation.partIds(" call-edit-0, ,call-write-1,call-patch-2 "),
        )
        assertEquals(emptyList<String>(), OpenCodeDiffNavigation.partIds(null))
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
}
