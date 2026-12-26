package com.callmind.ai.sales

data class SalesLead(
    val id: String,
    val name: String,
    val number: String,
    val matchKey: String,
    val note: String = "",
    val status: String = STATUS_PENDING,
    val callId: String? = null,
    val summary: String? = null,
    val attempts: Int = 0,
    val position: Int = 0,
    val createdAt: String,
    val updatedAt: String,
) {
    val displayTitle: String get() = name.ifBlank { number }

    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_CALLING = "calling"
        const val STATUS_INTERESTED = "interested"
        const val STATUS_CALLBACK = "callback_requested"
        const val STATUS_COMPLETED = "completed"
        const val STATUS_NO_ANSWER = "no_answer"
        const val STATUS_NOT_INTERESTED = "not_interested"
        const val STATUS_DO_NOT_CALL = "do_not_call"
        const val STATUS_VOICEMAIL = "voicemail"
        const val STATUS_FAILED = "failed"
        const val STATUS_SKIPPED = "skipped"

        fun statusLabel(status: String): String = when (status) {
            STATUS_PENDING -> "Queued"
            STATUS_CALLING -> "Calling"
            STATUS_INTERESTED -> "Interested"
            STATUS_CALLBACK -> "Callback"
            STATUS_COMPLETED -> "Completed"
            STATUS_NO_ANSWER -> "No answer"
            STATUS_NOT_INTERESTED -> "Not interested"
            STATUS_DO_NOT_CALL -> "Do not call"
            STATUS_VOICEMAIL -> "Voicemail"
            STATUS_FAILED -> "Failed"
            STATUS_SKIPPED -> "Skipped"
            else -> status.replace('_', ' ').replaceFirstChar { it.uppercase() }
        }

        fun isRetryable(status: String): Boolean =
            status == STATUS_NO_ANSWER || status == STATUS_FAILED || status == STATUS_VOICEMAIL || status == STATUS_SKIPPED
    }
}

data class SalesQueueSnapshot(
    val state: String = STATE_IDLE, // idle | running | waiting | paused | done
    val currentLeadId: String? = null,
    val currentLeadLabel: String? = null,
    val nextCallInSec: Int = 0,
    val lastMessage: String? = null,
    val leads: List<SalesLead> = emptyList(),
) {
    val totalCount: Int get() = leads.size
    val pendingCount: Int get() = leads.count { it.status == SalesLead.STATUS_PENDING }
    val doneCount: Int get() = leads.count { it.status != SalesLead.STATUS_PENDING && it.status != SalesLead.STATUS_CALLING }
    val interestedCount: Int get() = leads.count { it.status == SalesLead.STATUS_INTERESTED }

    companion object {
        const val STATE_IDLE = "idle"
        const val STATE_RUNNING = "running"
        const val STATE_WAITING = "waiting"
        const val STATE_PAUSED = "paused"
        const val STATE_DONE = "done"
    }
}
