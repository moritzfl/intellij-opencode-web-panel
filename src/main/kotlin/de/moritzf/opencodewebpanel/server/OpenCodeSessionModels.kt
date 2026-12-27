package de.moritzf.opencodewebpanel.server

internal data class OpenCodeSessionInfo(
    val title: String,
    val parentID: String?,
    val id: String = "",
    val directory: String? = null,
    /** A missing ID is valid on 1.x. Only the literal "global" identifies a global session. */
    val projectID: String? = null,
    val archived: Boolean = false,
    val hasRevert: Boolean = false,
    val interruptedByUser: Boolean = false,
) {
    val hasProject: Boolean
        get() = !projectID.isNullOrBlank() && projectID != "global"
}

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

internal data class OpenCodePendingRequestSummary(
    val id: String,
    val sessionID: String,
    val permission: OpenCodePermissionScope? = null,
    val required: Boolean = false,
)

/** A saved rule can be substantially broader than the resources in the current request. */
internal data class OpenCodePermissionScope(
    val action: String,
    val resources: List<String>,
    val save: List<String>,
) {
    // Commands and paths can contain secrets. Never include them in diagnostic output.
    override fun toString() =
        "OpenCodePermissionScope(resources=${resources.size}, save=${save.size})"
}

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
