package dev.nanochat.code.agent

data class PendingEditApproval(
    val requestId: String,
    val path: String,
    /** "CREATE", "EDIT", or "DELETE". */
    val operation: String,
    val diff: String,
    val summary: String,
)

enum class EditApprovalDecision {
    APPROVE,
    APPROVE_ALL_TURN,
    REJECT,
}

interface EditApprovalHandler {
    suspend fun requestApproval(pending: PendingEditApproval): EditApprovalDecision
}
