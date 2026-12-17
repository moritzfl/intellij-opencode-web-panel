package de.moritzf.opencodewebpanel.features

import de.moritzf.opencodewebpanel.server.OpenCodeSnapshotFileDiff
import de.moritzf.opencodewebpanel.server.OpenCodeToolPartChange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
    fun matchesSuffixPathsUsingPlatformCaseSemantics() {
        assertTrue(
            OpenCodeDiffNavigation.matchesFile(
                "packages/app/src/Main.kt",
                "src/Main.kt",
                caseSensitive = true,
            ),
        )
        assertFalse(
            OpenCodeDiffNavigation.matchesFile(
                "packages/Src/Main.kt",
                "src/main.kt",
                caseSensitive = true,
            ),
        )
        assertTrue(
            OpenCodeDiffNavigation.matchesFile(
                "packages/Src/Main.kt",
                "src/main.kt",
                caseSensitive = false,
            ),
        )
        assertFalse(
            OpenCodeDiffNavigation.matchesFile(
                "src/a/Main.kt",
                "src/b/Main.kt",
                caseSensitive = true,
            ),
        )
        assertFalse(
            OpenCodeDiffNavigation.matchesFile("src/Other.kt", "Main.kt", caseSensitive = true),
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
            OpenCodeDiffNavigation.resolveGroupedPartDiffs(changes, null, caseSensitive = true),
        )
        assertEquals(
            listOf(first, second),
            OpenCodeDiffNavigation.resolveGroupedPartDiffs(
                changes,
                "src/A.kt",
                caseSensitive = true,
            ),
        )
        assertEquals(
            listOf(other),
            OpenCodeDiffNavigation.resolveGroupedPartDiffs(
                changes,
                "src/B.kt",
                caseSensitive = true,
            ),
        )
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.resolveGroupedPartDiffs(
                listOf(OpenCodeToolPartChange(listOf(first))),
                "src/missing.kt",
                caseSensitive = true,
            ),
        )
    }

    @Test
    fun groupedSnapshotFallbackUsesOnlyClickedPathOrWriteHints() {
        val a = diff("src/A.kt")
        val b = diff("src/B.kt")
        val snapshot = listOf(a, b)
        val writes = listOf(OpenCodeToolPartChange(emptyList(), fileHint = "src/B.kt"))

        assertEquals(
            listOf(b),
            OpenCodeDiffNavigation.resolveGroupedSnapshotDiffs(
                snapshot,
                writes,
                null,
                caseSensitive = true,
            ),
        )
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.resolveGroupedSnapshotDiffs(
                snapshot,
                writes,
                "src/missing.kt",
                caseSensitive = true,
            ),
        )
    }

    @Test
    fun resolvePartDiffsKeepsSingleFileAndFiltersMultiFile() {
        val a = diff("src/A.kt")
        val b = diff("src/B.kt")
        assertEquals(
            listOf(a),
            OpenCodeDiffNavigation.resolvePartDiffs(
                listOf(a),
                "src/other.kt",
                caseSensitive = true,
            ),
        )
        assertEquals(
            listOf(a, b),
            OpenCodeDiffNavigation.resolvePartDiffs(listOf(a, b), null, caseSensitive = true),
        )
        assertEquals(
            listOf(b),
            OpenCodeDiffNavigation.resolvePartDiffs(listOf(a, b), "src/B.kt", caseSensitive = true),
        )
        assertEquals(
            emptyList<OpenCodeSnapshotFileDiff>(),
            OpenCodeDiffNavigation.resolvePartDiffs(listOf(a, b), "src/C.kt", caseSensitive = true),
        )
    }
}
