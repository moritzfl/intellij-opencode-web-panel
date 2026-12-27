package de.moritzf.opencodewebpanel.browser.shared

import de.moritzf.opencodewebpanel.browser.shared.OpenCodeBrowserScriptSupport.escapeJavaScript
import de.moritzf.opencodewebpanel.server.OpenCodeServerProtocol
import de.moritzf.opencodewebpanel.server.OpenCodeWireProtocol
import org.intellij.lang.annotations.Language

// A busy renderer can take longer to answer than it should be allowed to edit the draft.
internal const val DRAFT_ACK_TIMEOUT_MILLIS = 10_000
private const val DRAFT_ATTEMPT_MILLIS = 3_000

/**
 * Batch delivery, route checks and acknowledgement are shared. Each frontend resolves the paste
 * field, the node receiving drops and the on-screen drop area. Only IDE-initiated text can request
 * activation. Clipboard paste always stays with the captured field.
 */
internal abstract class OpenCodeClipboardScripts {
    @get:Language("JavaScript") protected abstract val composerTarget: String
    @get:Language("JavaScript") protected abstract val appendDraft: String

    @Language("JavaScript")
    protected open fun openDraftFromHome(protocol: OpenCodeWireProtocol): String? = null

    /**
     * Defines draftOwner(): return the tab ID, an empty string while restoring, or null on
     * mismatch.
     */
    @Language("JavaScript")
    protected abstract fun draftDirectoryGuard(
        directory: String,
        projectRoot: String?,
        projectID: String?,
    ): String

    @get:Language("JavaScript") protected abstract val draftBusy: String

    /**
     * A new chat can change projects without changing its URL. Keep only the time of the last
     * interaction, including IDE shortcuts dispatched as key events. A pending action cannot follow
     * a tab or checkout switch while the frontend is still persisting its selection.
     */
    fun buildDraftActivityScript(enabled: Boolean): String? {
        if (!enabled) return null
        @Language("JavaScript")
        val script =
            """
            (() => {
              if (window.__ocwpDraftActivity) return;
              const activity = window.__ocwpDraftActivity = {last: 0, changed: performance.now()};
              const mark = event => {
                if (!event.isTrusted && event.type !== 'keydown') return;
                activity.last = Date.now();
                if (event.type !== 'beforeinput') activity.changed = performance.now();
              };
              for (const type of ['pointerdown', 'click', 'keydown', 'beforeinput', 'popstate']) {
                window.addEventListener(type, mark, {capture:true, passive:true});
              }
            })();
            """
        return script.trimIndent()
    }

    // A frontend may reuse one DOM node for different logical inputs. Compare its semantics
    // without depending on any particular translated label or retaining the field's contents.
    @Language("JavaScript")
    private val pasteIdentity =
        """
        const pasteIdentity = target => target && JSON.stringify([
          target.type, target.isContentEditable, target.inert, target.readOnly, target.disabled,
          target.enterKeyHint, target.getAttribute('role'), target.getAttribute('aria-label'),
        ]);
        """
            .trimIndent()

    @Language("JavaScript")
    protected val dropEvent =
        """
        const sendDrop = ({ dropTarget, area }, transfer, current) => {
          const rect = area.getBoundingClientRect();
          const options = { bubbles: true, cancelable: true, dataTransfer: transfer,
            clientX: rect.left + rect.width / 2, clientY: rect.top + Math.min(20, rect.height / 2) };
          dropTarget.dispatchEvent(new DragEvent('dragover', options));
          if (!current()) return false;
          const event = new DragEvent('drop', options);
          dropTarget.dispatchEvent(event);
          return event.defaultPrevented;
        };
        """
            .trimIndent()

    /**
     * IDE actions append to the draft. Ordinary clipboard paste replaces the current selection and
     * drag-and-drop uses the pointer position. Keep these gestures independent.
     *
     * Remember only identifiers and the latest result in this document. Losing a JCEF
     * acknowledgement must not insert the same context twice, even while a picker is open.
     */
    fun buildAddToDraftScript(
        text: String,
        batchId: String,
        attemptId: String,
        resultCallback: String?,
        requiredPageUrl: String,
        enabled: Boolean,
        startedAtMillis: Long,
        validForMillis: Int,
        preparedAtMillis: Long = System.currentTimeMillis(),
        draftDirectory: String? = null,
        projectRoot: String? = null,
        invocationId: String,
        projectID: String? = null,
        homeProtocol: OpenCodeWireProtocol? = null,
    ): String? {
        if (!enabled || text.isBlank() || resultCallback == null || validForMillis <= 0) return null
        @Language("JavaScript")
        val preamble =
            """
              const batchId = '${escapeJavaScript(batchId)}';
              const attemptId = '${escapeJavaScript(attemptId)}';
              const invocationId = '${escapeJavaScript(invocationId)}';
              const route = '${escapeJavaScript(requiredPageUrl)}';
              const startedAt = $startedAtMillis;
              const preparedAt = $preparedAtMillis;
              const report = result => { try { $resultCallback; } catch (_) {} };
              if (location.href !== route) return report('retry');
              const last = window.__ocwpLastDraft;
              if (last?.batchId === batchId) return report(last.result);
              // A stalled renderer may receive an attempt after the IDE timed out, or after a
              // reload at the same address. A cold action can predate the page; this attempt cannot.
              const deadline = preparedAt + $validForMillis;
              if (performance.timeOrigin > preparedAt || Date.now() >= deadline) return report('interrupted');
              $composerTarget
              if ($draftBusy) return report('busy');
              const activity = window.__ocwpDraftActivity;
              if (!activity) return report('retry');
              if (activity.last >= startedAt) return report('interrupted');
              // No click, focus change or edit has occurred. Ask the IDE to recheck the same
              // destination on a fresh attempt. Never retry a partially completed insertion.
              const editDeadline = Math.min(deadline, preparedAt + $DRAFT_ATTEMPT_MILLIS);
              const fresh = () => Date.now() < editDeadline;
              if (!fresh()) return report('retry');
            """
        // Home only receives the native activation request. No editor contents leave the IDE
        // until the new tab has its own route and the workspace has been checked again.
        if (homeProtocol != null) {
            val open = openDraftFromHome(homeProtocol) ?: return null
            return """
                (() => {
                  $preamble
                  $open
                })();
                """
                .trimIndent()
        }
        val directoryGuard =
            draftDirectory?.let { draftDirectoryGuard(it, projectRoot, projectID) }
                ?: "const draftOwner = () => 'session';"
        @Language("JavaScript")
        val script =
            """
            (async () => {
              $preamble
              $directoryGuard
              const owner = draftOwner();
              if (owner === '') return report('retry');
              if (!owner || (last?.invocationId === invocationId && last.owner !== owner)) return report('foreign');
              const destination = resolveComposer(true);
              if (!destination?.target || typeof DataTransfer !== 'function' ||
                  typeof ClipboardEvent !== 'function') return report('retry');
              const {target, area, dropTarget} = destination;
              const current = () => {
                if (!fresh() || location.href !== route || document.activeElement !== target || activity.last >= startedAt) return false;
                const now = resolveComposer();
                return now?.target === target && now.area === area && now.dropTarget === dropTarget;
              };
              const record = result => { window.__ocwpLastDraft = {batchId, invocationId, owner, result}; };
              const finish = result => {
                if (result !== 'retry') record(result);
                report(result);
              };
              const paste = value => {
                if (!current() || draftOwner() !== owner) return false;
                const transfer = new DataTransfer();
                transfer.setData('text/plain', value);
                const event = new ClipboardEvent('paste', {bubbles:true, cancelable:true, clipboardData:transfer});
                target.dispatchEvent(event);
                return event.defaultPrevented;
              };
              const text = '${escapeJavaScript(text)}';
              const reference = ${isReference(text)};
              const multiline = ${'\n' in text};
              try {
                $appendDraft
              } catch (_) {
                finish('interrupted');
              }
            })();
            """
        return script.trimIndent()
    }

    private fun isReference(text: String) =
        text.startsWith("file:") && !text.contains('\n') && !text.contains('\r')

    fun buildDispatchDroppedFilesScript(
        files: List<OpenCodeServerProtocol.DroppedFilePayload>,
        textPlain: List<String> = emptyList(),
        enabled: Boolean = true,
        batchId: String? = null,
        resultCallback: String? = null,
        focusPrompt: Boolean = false,
        requiredPageUrl: String? = null,
    ): String? {
        val textEntries = textPlain.filter { it.isNotBlank() }
        if (!enabled || (files.isEmpty() && textEntries.isEmpty())) return null
        val fileEntries =
            files.joinToString(",\n") { file ->
                @Language("JavaScript")
                val entry =
                    "{ name: '${escapeJavaScript(file.name)}', mime: '${escapeJavaScript(file.mime)}', lastModified: ${file.lastModified}, base64: '${escapeJavaScript(file.base64)}' }"
                entry
            }
        val needsPasteTarget = textEntries.any { !isReference(it) }
        val textDrops =
            textEntries.joinToString("\n") { text ->
                val drop =
                    if (isReference(text)) {
                        "results.push(dispatchDrop((transfer) => transfer.setData('text/plain', '${escapeJavaScript(text)}')));"
                    } else {
                        "results.push(dispatchPaste('${escapeJavaScript(text)}'));"
                    }
                drop
            }
        val fileDrop =
            if (files.isNotEmpty()) {
                @Language("JavaScript")
                val drop =
                    """
                results.push(dispatchDrop((transfer) => {
                  const entries = [
                    $fileEntries
                  ];
                  for (const entry of entries) {
                    transfer.items.add(new File([decode(entry.base64)], entry.name, {
                      type: entry.mime,
                      lastModified: entry.lastModified,
                    }));
                  }
                }));
            """
                drop.trimIndent()
            } else {
                ""
            }
        val escapedBatchId = escapeJavaScript(batchId.orEmpty())
        val focusPromptLiteral = if (focusPrompt) "true" else "false"
        val reportResult =
            resultCallback
                ?.let { callback ->
                    @Language("JavaScript")
                    val report =
                        """
                try {
                  $callback;
                } catch (error) {
                  if (window.console && window.console.warn) {
                    window.console.warn('Failed to report OpenCode drop result to IntelliJ', error);
                  }
                }
            """
                    report.trimIndent()
                }
                .orEmpty()
        val routeGuard =
            requiredPageUrl
                ?.let {
                    "if (location.href !== '${escapeJavaScript(it)}') { report(false); return; }"
                }
                .orEmpty()
        @Language("JavaScript")
        val script =
            """
            (() => {
              const batchId = '$escapedBatchId';
              const focusPrompt = $focusPromptLiteral;
              const report = (accepted) => {
                $reportResult
              };
              $routeGuard
              if (typeof DataTransfer !== 'function' || typeof File !== 'function' ||
                  typeof DragEvent !== 'function' || typeof ClipboardEvent !== 'function') {
                console.warn('OpenCode Web Panel could not dispatch dropped files: browser drag APIs unavailable');
                report(false);
                return;
              }
              $composerTarget
              $dropEvent
              const route = location.href;
              const destination = resolveComposer($needsPasteTarget);
              if (!destination || ($needsPasteTarget && !destination.target)) {
                report(false);
                return;
              }
              const { target, dropTarget, area } = destination;
              const current = () => {
                if (route !== location.href) return false;
                const now = resolveComposer();
                return now?.dropTarget === dropTarget && now.area === area && (!target || now.target === target);
              };
              const decode = (base64) => {
                const binary = atob(base64);
                const bytes = new Uint8Array(binary.length);
                for (let index = 0; index < binary.length; index += 1) {
                  bytes[index] = binary.charCodeAt(index);
                }
                return bytes;
              };
              const dispatchDrop = (fill) => {
                if (!current()) return false;
                const transfer = new DataTransfer();
                fill(transfer);
                return sendDrop(destination, transfer, current);
              };
              const dispatchPaste = (text) => {
                if (!current()) return false;
                const transfer = new DataTransfer();
                transfer.setData('text/plain', text);
                const event = new ClipboardEvent('paste', {
                  bubbles: true,
                  cancelable: true,
                  clipboardData: transfer,
                });
                target.dispatchEvent(event);
                return event.defaultPrevented;
              };
              const results = [];
              $textDrops
              $fileDrop
              const accepted = results.length > 0 && results.every(Boolean);
              if (focusPrompt) {
                requestAnimationFrame(() => { if (target && current()) target.focus(); });
              }
              report(accepted);
            })();
        """
        return script.trimIndent()
    }

    fun buildCaptureClipboardPasteScript(
        batchId: String,
        enabled: Boolean,
        requiredPageUrl: String? = null,
    ): String? {
        if (!enabled) return null
        val routeGuard =
            requiredPageUrl
                ?.let { "if (location.href !== '${escapeJavaScript(it)}') return;" }
                .orEmpty()
        @Language("JavaScript")
        val script =
            """
            (() => {
              $routeGuard
              $pasteIdentity
              const id = '${escapeJavaScript(batchId)}';
              const targets = window.__opencodeIntellijPasteTargets ||= new Map();
              const target = document.activeElement;
              targets.set(id, { target, identity: pasteIdentity(target), href: location.href });
              // A navigation, rejected file, or stopped renderer may never deliver the completion.
              window.setTimeout(() => targets.delete(id), 30000);
            })();
        """
        return script.trimIndent()
    }

    /** Only `native` can be replayed. A partial batch or changed input is terminal. */
    fun buildClipboardPasteScript(
        files: List<OpenCodeServerProtocol.DroppedFilePayload>,
        text: String?,
        fileReferences: List<String>,
        batchId: String,
        resultCallback: String?,
        enabled: Boolean,
        nativeFallback: Boolean = false,
        requiredPageUrl: String? = null,
    ): String? {
        if (!enabled || resultCallback == null) return null
        val entries =
            files.joinToString(",") { file ->
                "{name:'${escapeJavaScript(file.name)}',type:'${escapeJavaScript(file.mime)}',base64:'${escapeJavaScript(file.base64)}'}"
            }
        val references = fileReferences.joinToString(",") { "'${escapeJavaScript(it)}'" }
        // Native paste would read the original files from the clipboard, bypassing references.
        val unhandled = if (fileReferences.isEmpty()) "native" else "rejected"
        val textLiteral = text?.let { "'${escapeJavaScript(it)}'" } ?: "null"
        val routeGuard =
            requiredPageUrl
                ?.let {
                    "if (location.href !== '${escapeJavaScript(it)}') { report('stale'); return; }"
                }
                .orEmpty()
        @Language("JavaScript")
        val script =
            """
            (() => {
              const batchId = '${escapeJavaScript(batchId)}';
              const report = (result) => { $resultCallback; };
              const targets = window.__opencodeIntellijPasteTargets;
              const captured = targets?.get(batchId);
              targets?.delete(batchId);
              $routeGuard
              $pasteIdentity
              const target = captured?.target;
              const current = () => target?.isConnected && captured.href === location.href &&
                document.activeElement === target && captured.identity === pasteIdentity(target);
              if (!current()) {
                report('stale');
                return;
              }
              if ($nativeFallback) {
                report('$unhandled');
                return;
              }
              $composerTarget
              $dropEvent
              const destination = resolveComposer();
              const composer = target === destination?.target;
              const editable = target.isContentEditable ||
                ((target instanceof HTMLTextAreaElement ||
                  (target instanceof HTMLInputElement && /^(text|search|url|tel|email|password)$/.test(target.type))) &&
                  !target.readOnly && !target.disabled);
              const entries = [$entries];
              const references = [$references];
              const text = $textLiteral;
              if (!editable || (!composer && (entries.length || references.length)) ||
                  typeof DataTransfer !== 'function' || typeof ClipboardEvent !== 'function') {
                report('$unhandled');
                return;
              }
              // An empty prepared batch means the JVM already reported unreadable/oversized files.
              if (!entries.length && !references.length && text === null) {
                report('empty');
                return;
              }
              let handled = false;
              let rejected = false;
              const sameDestination = () => {
                if (!current()) return false;
                if (!composer) return true;
                const now = resolveComposer();
                return now?.target === target && now.dropTarget === destination.dropTarget && now.area === destination.area;
              };
              try {
                for (const reference of references) {
                  if (!sameDestination()) { report(handled ? 'rejected' : 'stale'); return; }
                  const transfer = new DataTransfer();
                  transfer.setData('text/plain', reference);
                  if (!sendDrop(destination, transfer, sameDestination)) {
                    report(handled || sameDestination() ? 'rejected' : 'stale');
                    return;
                  }
                  handled = true;
                }
                if (entries.length || text !== null) {
                  if (!sameDestination()) { report(handled ? 'rejected' : 'stale'); return; }
                  const transfer = new DataTransfer();
                  for (const entry of entries) {
                    const bytes = Uint8Array.from(atob(entry.base64), c => c.charCodeAt(0));
                    transfer.items.add(new File([bytes], entry.name, { type: entry.type }));
                  }
                  if (text !== null) transfer.setData('text/plain', text);
                  const event = new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData: transfer });
                  target.dispatchEvent(event);
                  if (event.defaultPrevented) handled = true;
                  else {
                    if (!sameDestination()) { report(handled ? 'rejected' : 'stale'); return; }
                    let textAccepted = false;
                    if (!entries.length && text !== null) {
                      textAccepted = document.execCommand('insertText', false, text);
                      handled = textAccepted || handled;
                    }
                    // A successful text fallback completes the batch. Otherwise, an earlier
                    // accepted payload makes this a rejection; with none, native paste is safe.
                    if (handled && !textAccepted) rejected = true;
                  }
                }
                report(rejected ? 'rejected' : (handled ? 'accepted' : '$unhandled'));
              } catch (_) {
                // An exception after dispatch cannot prove that nothing was inserted.
                report('rejected');
              }
            })();
        """
        return script.trimIndent()
    }
}
