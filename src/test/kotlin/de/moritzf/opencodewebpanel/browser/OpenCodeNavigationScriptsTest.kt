package de.moritzf.opencodewebpanel.browser

import de.moritzf.opencodewebpanel.browser.rune.OpenCodeRuneFrontend
import de.moritzf.opencodewebpanel.browser.solid.OpenCodeSolidFrontend
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Builder safeguards and external contracts; DOM behavior lives in scripts/browser-contract.js. */
class OpenCodeNavigationScriptsTest {
    @Test
    fun selectFrontendByVersionEvenOnTheSameWireProtocol() {
        assertSame(OpenCodeSolidFrontend, OpenCodeBrowserSnippets.frontend("1.18.0"))
        assertSame(OpenCodeSolidFrontend, OpenCodeBrowserSnippets.frontend("2.5.1"))
        assertSame(OpenCodeRuneFrontend, OpenCodeBrowserSnippets.frontend("2.6.0"))
        assertSame(OpenCodeRuneFrontend, OpenCodeBrowserSnippets.frontend("v2.6.4"))
    }

    @Test
    fun buildFileLinkHandlerScriptInterceptsLocalFileLinks() {
        val script =
            OpenCodeSolidFrontend.buildFileLinkHandlerScript("/tmp/project", enabled = true)!!

        // DOM markers/callbacks are contracts; real-page behavior is exercised by the browser gate.
        assertTrue(script.contains("session-review-view-button"))
        assertTrue(script.contains("opencode-intellij-open-file"))
        assertTrue(script.contains("data-file"))
        assertTrue(script.contains("data-local-link"))
    }

    @Test
    fun buildFileLinkHandlerScriptSupportsRedesignedReviewPanelPreviewHeader() {
        val script =
            OpenCodeSolidFrontend.buildFileLinkHandlerScript("/tmp/project", enabled = true)!!

        // Preview titles must agree with the selected file on both native trees.
        assertTrue(script.contains("previewFile(target)"))
        assertTrue(script.contains("artifact-filename"))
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
            OpenCodeSolidFrontend.buildFileLinkHandlerScript("/tmp/project", enabled = false),
        )
    }

    @Test
    fun buildFileLinkHandlerScriptCanUseDirectCallback() {
        val script =
            OpenCodeSolidFrontend.buildFileLinkHandlerScript(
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
            OpenCodeSolidFrontend.buildExternalLinkHandlerScript(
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
            OpenCodeSolidFrontend.buildExternalLinkHandlerScript(
                enabled = false,
                openExternalCallback = "callback(href)",
            ),
        )
    }

    @Test
    fun buildExternalLinkHandlerScriptIsMissingWithoutCallback() {
        assertNull(
            OpenCodeSolidFrontend.buildExternalLinkHandlerScript(
                enabled = true,
                openExternalCallback = null,
            ),
        )
    }

    @Test
    fun navigationInvalidationIsMissingWhenDisabled() {
        assertNull(OpenCodeBrowserSnippets.buildInvalidateNavigationScript(false))
    }

    @Test
    fun buildCodeNavigationScriptIsMissingWhenDisabled() {
        assertNull(
            OpenCodeSolidFrontend.buildCodeNavigationScript(
                enabled = false,
                openCodeCallback = "callback(ref)",
            ),
        )
    }

    @Test
    fun buildCodeNavigationScriptIsMissingWithoutCallback() {
        assertNull(
            OpenCodeSolidFrontend.buildCodeNavigationScript(
                enabled = true,
                openCodeCallback = null,
            ),
        )
    }

    @Test
    fun buildCodeNavigationScriptInstallsClickListenerOnCodeElements() {
        val script =
            OpenCodeSolidFrontend.buildCodeNavigationScript(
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
            OpenCodeSolidFrontend.buildFileLinkHandlerScript(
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
            OpenCodeSolidFrontend.buildDiffNavigationScript(
                enabled = false,
                openDiffCallback = "cb(payload)",
            ),
        )
    }

    @Test
    fun buildDiffNavigationScriptIsMissingWithoutCallback() {
        assertNull(
            OpenCodeSolidFrontend.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = null,
            ),
        )
    }

    @Test
    fun buildDiffNavigationScriptInstallsClickHandlerForDiffTargets() {
        val script =
            OpenCodeSolidFrontend.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = "window.__openDiff(diffTarget)",
            )!!
        // DOM markers/callbacks are contracts; real-page behavior is exercised by the browser gate.
        assertTrue(script.contains("[data-message-id]"))
        assertTrue(script.contains("[data-timeline-part-id]"))
        assertTrue(script.contains("session-review-v2-sidebar"))
        assertTrue(script.contains("select-v2"))
        assertTrue(script.contains("window.__openDiff(diffTarget)"))
    }

    @Test
    fun solidReviewStoreFollowsTheInstalledFrontend() {
        fun script(version: String?) =
            checkNotNull(
                OpenCodeSolidFrontend.buildDiffNavigationScript(true, "cb(diffTarget)", version),
            )
        for (version in listOf(null, "unknown")) {
            assertFalse(script(version).contains("readSessionDirectory"))
            assertFalse(script(version).contains("localStorage"))
        }
        for (version in listOf("1.18.0", "1.19.6")) {
            val classic = script(version)
            assertTrue(classic.contains("const reviewStore = 'layout'"))
            assertTrue(classic.contains("'/session/'"))
            assertTrue(classic.contains("'/vcs?directory='"))
            assertTrue(classic.contains("X-Next-Cursor"))
            assertFalse(classic.contains("'/api/"))
        }
        for ((version, store) in
            listOf(
                "2.0.3" to "layout",
                "2.0.21" to "layout",
                "2.0.22" to "extension",
                "v2.1.1" to "extension",
                "2.2.0" to "plugin",
                "2.5.1" to "plugin",
            )) {
            val cli = script(version)
            assertTrue(version, cli.contains("const reviewStore = '$store'"))
            assertTrue(cli.contains("readSessionDirectory"))
            assertFalse(cli.contains("classicTurn"))
        }
    }

    @Test
    fun buildDiffNavigationScriptSupportsGroupedTimelineVariants() {
        val script =
            OpenCodeSolidFrontend.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = "window.__openDiff(diffTarget)",
            )!!

        assertTrue(script.contains("[data-timeline-part-id], [data-timeline-part-ids]"))
        assertTrue(script.contains("el.getAttribute('data-timeline-part-ids')"))
        assertTrue(script.contains("[data-component=\"collapsed-tool-group\"]"))
        assertTrue(script.contains("[data-slot=\"session-turn-diffs\"]"))
    }

    @Test
    fun buildDiffNavigationScriptSupportsRuneCanvas() {
        val script =
            OpenCodeRuneFrontend.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = "window.__openDiff(diffTarget)",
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
        val script = OpenCodeRuneFrontend.buildResponseModelLabelScript(enabled = true)!!

        assertTrue(script.contains("_a11yPath?.endsWith('/actions/copy')"))
        assertTrue(script.contains("current.inert"))
        assertTrue(script.contains("current = current.parentElement"))
        assertTrue(script.contains("style.visibility === 'hidden'"))
        assertTrue(script.contains("candidates.length === 1"))
    }

    @Test
    fun runeOwnsItsCanvasLayoutAndPathPreview() {
        assertNull(OpenCodeRuneFrontend.layout)
    }

    @Test
    fun runeBuildersRespectDisabledSafeguards() {
        assertNull(
            OpenCodeRuneFrontend.buildFileLinkHandlerScript(
                "/tmp/project",
                enabled = false,
                openFileCallback = "callback(rawHref)",
            ),
        )
        assertNull(
            OpenCodeRuneFrontend.buildExternalLinkHandlerScript(
                enabled = false,
                openExternalCallback = "callback(href)",
            ),
        )
        assertNull(
            OpenCodeRuneFrontend.buildDiffNavigationScript(
                enabled = false,
                openDiffCallback = "callback(diffTarget)",
            ),
        )
        assertNull(OpenCodeRuneFrontend.buildCodeNavigationScript(false, "callback(ref)"))
        assertNull(OpenCodeRuneFrontend.buildResponseModelLabelScript(false))
        assertNull(OpenCodeRuneFrontend.buildFileLinkHandlerScript("/tmp/project", true, null))
        assertNull(OpenCodeRuneFrontend.buildFileLinkHandlerScript(null, true, "callback(payload)"))
        assertNull(OpenCodeRuneFrontend.buildExternalLinkHandlerScript(true, null))
        assertNull(OpenCodeRuneFrontend.buildCodeNavigationScript(true, null))
        assertNull(OpenCodeRuneFrontend.buildDiffNavigationScript(true, null))
    }

    @Test
    fun navigationHandlersUsePlainIdeClicksAndModifiedNativeBehavior() {
        val script =
            OpenCodeSolidFrontend.buildFileLinkHandlerScript("/tmp/project", enabled = true)!!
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
            OpenCodeSolidFrontend.buildDiffNavigationScript(
                enabled = true,
                openDiffCallback = "callback(diffTarget)",
            )!!
        assertTrue(diff.contains("window.addEventListener('click'"))
        assertTrue(diff.contains("trackLocalPointer(resolveDiffTarget, sameDiffTarget)"))
        assertTrue(diff.contains("a[data-local-link], a[href], code"))

        val external =
            OpenCodeSolidFrontend.buildExternalLinkHandlerScript(
                enabled = true,
                openExternalCallback = "callback(href)",
            )!!
        assertTrue(external.contains("if (event.defaultPrevented || modified(event)) return"))
        assertTrue(external.contains("event.button !== 0"))

        val code =
            OpenCodeSolidFrontend.buildCodeNavigationScript(
                enabled = true,
                openCodeCallback = "callback(ref)",
            )!!
        assertTrue(
            code.contains(
                "event.defaultPrevented || event.altKey || event.ctrlKey || event.metaKey",
            ),
        )
        for (handler in listOf(script, code, diff)) {
            assertTrue(handler.contains("event.button !== 0"))
            assertTrue(handler.contains("event.isPrimary === false"))
            assertTrue(handler.contains("trackLocalPointer("))
            assertTrue(handler.contains("trackSolidPointer"))
            assertTrue(handler.contains("pointercancel"))
        }
    }
}
