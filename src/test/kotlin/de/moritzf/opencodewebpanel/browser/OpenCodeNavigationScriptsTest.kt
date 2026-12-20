package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Builder safeguards and external contracts; DOM behavior lives in scripts/browser-contract.js. */
class OpenCodeNavigationScriptsTest {
    @Test
    fun buildFileLinkHandlerScriptInterceptsLocalFileLinks() {
        val script =
            OpenCodeBrowserSnippets.buildFileLinkHandlerScript("/tmp/project", enabled = true)!!

        // DOM markers/callbacks are contracts; real-page behavior is exercised by the browser gate.
        assertTrue(script.contains("session-review-view-button"))
        assertTrue(script.contains("opencode-intellij-open-file"))
        assertTrue(script.contains("data-file"))
        assertTrue(script.contains("data-local-link"))
    }

    @Test
    fun buildFileLinkHandlerScriptSupportsRedesignedReviewPanelPreviewHeader() {
        val script =
            OpenCodeBrowserSnippets.buildFileLinkHandlerScript("/tmp/project", enabled = true)!!

        // Files previews expose their path as separate title spans.
        assertTrue(script.contains("reviewV2FileLink(target)"))
        assertTrue(script.contains("session-review-v2-file-title"))
        assertTrue(script.contains("session-review-v2-file-name"))
        assertTrue(script.contains("session-review-v2-file-path"))
        assertTrue(script.contains("session-review-v2-file-header"))
        assertTrue(script.contains("file-tree-container"))
        assertTrue(script.contains("data-item-path"))
        assertTrue(script.contains("data-item-type"))
        assertTrue(script.contains("search-list-results"))
        assertTrue(script.contains("event.composedPath()"))
    }

    @Test
    fun buildFileLinkHandlerScriptIsMissingWhenDisabled() {
        assertNull(
            OpenCodeBrowserSnippets.buildFileLinkHandlerScript("/tmp/project", enabled = false),
        )
    }

    @Test
    fun buildFileLinkHandlerScriptCanUseDirectCallback() {
        val script =
            OpenCodeBrowserSnippets.buildFileLinkHandlerScript(
                "/tmp/project",
                enabled = true,
                openFileCallback = "window.intellijOpenFile(rawHref + '\\n' + directory)",
            )!!

        assertTrue(script.contains("window.intellijOpenFile(rawHref + '\\n' + directory)"))
        assertTrue(script.contains("Failed to forward file link to IntelliJ"))
        assertTrue(
            script.contains(
                "${OpenCodeServerProtocol.OPEN_FILE_LINK_SCHEME}://${OpenCodeServerProtocol.OPEN_FILE_LINK_HOST}",
            ),
        )
        assertFalse(script.contains("window.location.assign(target)"))
    }

    @Test
    fun buildExternalLinkHandlerScriptInterceptsOnlyExternalHttpLinks() {
        val script =
            OpenCodeBrowserSnippets.buildExternalLinkHandlerScript(
                enabled = true,
                openExternalCallback = "window.intellijOpenExternal(href)",
            )!!

        assertTrue(script.contains("window.__opencodeIntellijExternalLinksInstalled"))
        assertTrue(script.contains("event.target.closest('a')"))
        assertTrue(script.contains("url.protocol !== 'http:' && url.protocol !== 'https:'"))
        assertTrue(script.contains("url.origin === window.location.origin"))
        assertTrue(script.contains("window.__opencodeIntellijNativeWindowOpen"))
        assertTrue(script.contains("window.open = function(url, target, features)"))
        assertTrue(script.contains("event.preventDefault()"))
        assertTrue(script.contains("event.stopImmediatePropagation()"))
        assertTrue(script.contains("window.intellijOpenExternal(href)"))
    }

    @Test
    fun buildExternalLinkHandlerScriptIsMissingWhenDisabled() {
        assertNull(
            OpenCodeBrowserSnippets.buildExternalLinkHandlerScript(
                enabled = false,
                openExternalCallback = "callback(href)",
            ),
        )
    }

    @Test
    fun buildExternalLinkHandlerScriptIsMissingWithoutCallback() {
        assertNull(
            OpenCodeBrowserSnippets.buildExternalLinkHandlerScript(
                enabled = true,
                openExternalCallback = null,
            ),
        )
    }

    @Test
    fun buildCodeNavigationScriptIsMissingWhenDisabled() {
        assertNull(
            OpenCodeBrowserSnippets.buildCodeNavigationScript(
                enabled = false,
                openCodeCallback = "callback(ref)",
            ),
        )
    }

    @Test
    fun buildCodeNavigationScriptIsMissingWithoutCallback() {
        assertNull(
            OpenCodeBrowserSnippets.buildCodeNavigationScript(
                enabled = true,
                openCodeCallback = null,
            ),
        )
    }

    @Test
    fun buildCodeNavigationScriptInstallsClickListenerOnCodeElements() {
        val script =
            OpenCodeBrowserSnippets.buildCodeNavigationScript(
                enabled = true,
                openCodeCallback = "window.intellijOpenCodeRef(ref)",
            )!!

        // DOM markers/callbacks are contracts; real-page behavior is exercised by the browser gate.
        assertTrue(script.contains("data-inline-code-kind"))
        assertTrue(script.contains("bash-pre"))
        assertTrue(script.contains("tool-output"))
        // En/em dash ranges are as common as hyphen ranges in model and review output.
        assertTrue(script.contains("[-\\u2013\\u2014]"))
        assertTrue(script.contains("window.intellijOpenCodeRef(ref)"))
    }

    @Test
    fun buildFileLinkHandlerScriptStopsAlreadyHandledClicks() {
        val script =
            OpenCodeBrowserSnippets.buildFileLinkHandlerScript(
                "/tmp/project",
                enabled = true,
                openFileCallback = "window.intellijOpenFile(rawHref)",
            )!!

        assertTrue(script.contains("if (event.defaultPrevented ||"))
        assertTrue(script.contains("event.stopImmediatePropagation()"))
    }

    @Test
    fun buildDiffNavigationScriptIsMissingWhenDisabled() {
        assertNull(
            OpenCodeBrowserSnippets.buildDiffNavigationScript(
                enabled = false,
                openDiffCallback = "cb(payload)",
            ),
        )
    }

    @Test
    fun buildDiffNavigationScriptIsMissingWithoutCallback() {
        assertNull(
            OpenCodeBrowserSnippets.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = null,
            ),
        )
    }

    @Test
    fun buildDiffNavigationScriptInstallsClickHandlerForDiffTargets() {
        val script =
            OpenCodeBrowserSnippets.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = "window.__openDiff(messageID, filePath, partID)",
            )!!
        // DOM markers/callbacks are contracts; real-page behavior is exercised by the browser gate.
        assertTrue(script.contains("[data-message-id]"))
        assertTrue(script.contains("[data-timeline-part-id]"))
        assertTrue(script.contains("session-review-v2-sidebar"))
        assertTrue(script.contains("select-v2"))
        assertTrue(script.contains("window.__openDiff(messageID, filePath, partID)"))
    }

    @Test
    fun buildDiffNavigationScriptSupportsGroupedTimelineVariants() {
        val script =
            OpenCodeBrowserSnippets.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = "window.__openDiff(messageID, filePath, partID)",
            )!!

        assertTrue(script.contains("[data-timeline-part-id], [data-timeline-part-ids]"))
        assertTrue(script.contains("el.getAttribute('data-timeline-part-ids')"))
        assertTrue(script.contains("[data-component=\"collapsed-tool-group\"]"))
        assertTrue(script.contains("[data-slot=\"session-turn-diffs\"]"))
    }

    @Test
    fun buildDiffNavigationScriptSupportsRuneCanvas() {
        val script =
            OpenCodeBrowserSnippets.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = "window.__openDiff(messageID, filePath, partID)",
                rune = true,
            )!!

        assertTrue(script.contains("canvas[data-rune-canvas]"))
        assertTrue(script.contains("[data-rune-a11y]"))
        assertTrue(script.contains("rune-summary"))
        assertTrue(
            script.contains("button.parentElement?.hasAttribute('data-rune-scroll-content')"),
        )
        assertTrue(script.contains("button.parentElement?.id === 'timeline'"))
        assertTrue(script.contains("/inner/file-header"))
        assertTrue(script.contains("narrow-review-list"))
        assertTrue(script.contains("plugin.review:session@local"))
        assertTrue(script.contains("popup-item-(git|branch|turn)"))
        assertTrue(script.contains("/(?:review-mode-btn|narrow-review-scope)$/"))
        assertFalse(script.contains("button.closest('[data-rune-scroll-content]')"))
        assertFalse(script.contains("section[aria-label=\"Review\"]"))
        assertFalse(script.contains("[data-component=\"collapsed-tool-group\"]"))
    }

    @Test
    fun runeResponseOverlayUsesVisibleStructuralCopyAnchors() {
        val script =
            OpenCodeBrowserSnippets.buildResponseModelLabelScript(enabled = true, rune = true)!!

        assertTrue(script.contains("_a11yPath?.endsWith('/actions/copy')"))
        assertTrue(script.contains("current.inert"))
        assertTrue(script.contains("current = current.parentElement"))
        assertTrue(script.contains("style.visibility === 'hidden'"))
        assertTrue(script.contains("candidates.length === 1"))
    }

    @Test
    fun runePathHoverUsesNativePreviewInsteadOfDuplicateAdapter() {
        assertNull(
            OpenCodeBrowserSnippets.buildPathHoverPreviewScript(
                enabled = true,
                wireProtocol = OpenCodeWireProtocol.V2_CLI,
                rune = true,
            ),
        )
    }

    @Test
    fun runeBuildersRespectDisabledSafeguards() {
        assertNull(
            OpenCodeBrowserSnippets.buildFileLinkHandlerScript(
                "/tmp/project",
                enabled = false,
                openFileCallback = "callback(rawHref)",
                rune = true,
            ),
        )
        assertNull(
            OpenCodeBrowserSnippets.buildExternalLinkHandlerScript(
                enabled = false,
                openExternalCallback = "callback(href)",
                rune = true,
            ),
        )
        assertNull(
            OpenCodeBrowserSnippets.buildDiffNavigationScript(
                enabled = false,
                openDiffCallback = "callback(messageID)",
                rune = true,
            ),
        )
    }

    @Test
    fun navigationHandlersUsePlainIdeClicksAndModifiedNativeBehavior() {
        val script =
            OpenCodeBrowserSnippets.buildFileLinkHandlerScript("/tmp/project", enabled = true)!!
        assertTrue(script.contains("event.altKey"))
        assertTrue(script.contains("event.metaKey"))
        assertTrue(script.contains("event.ctrlKey"))
        assertTrue(script.contains("filesBrowserRow"))
        assertTrue(script.contains("file-tree-v2-row"))
        assertTrue(script.contains("event.type !== 'click' && event.type !== 'keydown'"))
        assertTrue(script.contains("if (modified) return"))
        assertTrue(script.contains("event.button !== 0"))
        assertTrue(script.contains("directory && !path.endsWith('/')"))

        val diff =
            OpenCodeBrowserSnippets.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = "callback(messageID)",
            )!!
        assertTrue(diff.contains("!hasNativeModifier(event)"))
        assertTrue(diff.contains("event.type === 'click' || event.isPrimary !== false"))
        assertTrue(diff.contains("pointer.modified || hasNativeModifier(event)"))
        assertTrue(diff.contains("window.addEventListener('click'"))
        assertTrue(diff.contains("const noteDiffPointer"))
        assertFalse(diff.contains("let handledPointer"))
        assertTrue(diff.contains("a[data-local-link], a[href], code"))

        val external =
            OpenCodeBrowserSnippets.buildExternalLinkHandlerScript(
                enabled = true,
                openExternalCallback = "callback(href)",
            )!!
        assertTrue(external.contains("if (event.defaultPrevented || modifiedClick) return"))
        assertTrue(external.contains("event.button !== 0"))

        val code =
            OpenCodeBrowserSnippets.buildCodeNavigationScript(
                enabled = true,
                openCodeCallback = "callback(ref)",
            )!!
        assertTrue(
            code.contains(
                "event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey",
            ),
        )
        assertTrue(code.contains("event.button !== 0"))
    }
}
