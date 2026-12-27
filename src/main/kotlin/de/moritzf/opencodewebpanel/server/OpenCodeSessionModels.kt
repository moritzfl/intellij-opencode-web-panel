package de.moritzf.opencodewebpanel.server

internal data class OpenCodeSessionInfo(
    val title: String,
    val parentID: String?,
    val id: String = "",
    val directory: String? = null,
    /** CLI 2.x project ID; absent on 1.x and on sessions outside a project. */
    val projectID: String? = null,
    val archived: Boolean = false,
    val hasRevert: Boolean = false,
    val interruptedByUser: Boolean = false,
)

/** One file's diff returned by `GET /session/{id}/diff`; [patch] is a unified diff string. */
internal data class OpenCodeSnapshotFileDiff(
    val file: String,
    val patch: String?,
    val additions: Long,
    val deletions: Long,
    val status: String?,
)

/**
 * [diffs] holds a tool's changes in wire order. A write has just a [fileHint]. A verified
 * [recordedScript] can mix inline patches and changed paths without patch text in the same list.
 */
internal data class OpenCodeToolPartChange(
    val diffs: List<OpenCodeSnapshotFileDiff>,
    val fileHint: String? = null,
    val recordedScript: Boolean = false,
)

internal data class OpenCodePendingRequestSummary(val id: String, val sessionID: String)

internal data class OpenCodeSessionSummary(
    val id: String,
    val updatedMillis: Long,
    val parentID: String? = null,
    val directory: String? = null,
    val title: String? = null,
)

internal enum class OpenCodePermissionResponse(val jsonValue: String) {
    ONCE("once"),
    ALWAYS("always"),
    REJECT("reject"),
}
