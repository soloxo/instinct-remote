package com.instinct.remote

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * On-device human approval gate.
 * Holds a local-only token (never sent over the relay) and resolves ONLY when a
 * user physically taps Approve or Deny in ApprovalActivity.
 */
object ApprovalGate {

    data class PendingRequest(
        val localToken: String,
        val summary: String,
        val actionPreview: String,
        val deadlineMs: Long,
        val deferred: CompletableDeferred<Boolean>
    )

    data class Outcome(
        val approved: Boolean,
        val timedOut: Boolean
    )

    private val lock = Any()
    @Volatile
    var currentRequest: PendingRequest? = null
        private set

    suspend fun requestHumanApproval(
        context: Context,
        summary: String,
        actionPreview: String,
        timeoutSec: Int
    ): Outcome {
        val clampedTimeout = timeoutSec.coerceIn(5, 300)
        val token = UUID.randomUUID().toString()
        val deferred = CompletableDeferred<Boolean>()
        val deadlineMs = System.currentTimeMillis() + clampedTimeout * 1000L

        synchronized(lock) {
            if (currentRequest != null) {
                throw IllegalStateException("Another approval dialog is already active on the device")
            }
            currentRequest = PendingRequest(token, summary, actionPreview, deadlineMs, deferred)
        }

        AppState.logCommand("APPROVAL_REQUEST: $summary (${clampedTimeout}s)")

        val intent = Intent(context, ApprovalActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ApprovalActivity.EXTRA_TOKEN, token)
        }
        context.startActivity(intent)

        val result = try {
            withTimeoutOrNull(clampedTimeout * 1000L) {
                deferred.await()
            }
        } finally {
            synchronized(lock) {
                if (currentRequest?.localToken == token) {
                    currentRequest = null
                }
            }
        }

        return when (result) {
            true -> {
                AppState.logCommand("APPROVAL_OUTCOME: APPROVED ($summary)")
                Outcome(approved = true, timedOut = false)
            }
            false -> {
                AppState.logCommand("APPROVAL_OUTCOME: DENIED ($summary)")
                Outcome(approved = false, timedOut = false)
            }
            null -> {
                AppState.logCommand("APPROVAL_OUTCOME: TIMED_OUT ($summary)")
                Outcome(approved = false, timedOut = true)
            }
        }
    }

    /**
     * Called exclusively by ApprovalActivity on a physical button tap.
     */
    fun resolveFromUi(localToken: String, approved: Boolean) {
        synchronized(lock) {
            val req = currentRequest ?: return
            if (req.localToken == localToken && !req.deferred.isCompleted) {
                req.deferred.complete(approved)
            }
        }
    }
}
