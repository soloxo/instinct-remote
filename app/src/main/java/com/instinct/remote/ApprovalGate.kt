package com.instinct.remote

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * On-device human approval gate.
 * Holds a local-only token (never sent over the relay) and resolves ONLY when a
 * user physically taps Approve or Deny in ApprovalActivity or the Home Approval Inbox.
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
    private val pendingMap = LinkedHashMap<String, PendingRequest>()

    private val _pendingRequests = MutableStateFlow<List<PendingRequest>>(emptyList())
    val pendingRequests: StateFlow<List<PendingRequest>> = _pendingRequests.asStateFlow()

    val currentRequest: PendingRequest?
        get() = synchronized(lock) { pendingMap.values.lastOrNull() }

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
        val req = PendingRequest(token, summary, actionPreview, deadlineMs, deferred)

        synchronized(lock) {
            pendingMap[token] = req
            _pendingRequests.value = pendingMap.values.toList()
        }

        AppState.logCommand("APPROVAL_REQUEST: $summary (${clampedTimeout}s)")

        val intent = Intent(context, ApprovalActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(ApprovalActivity.EXTRA_TOKEN, token)
        }
        try {
            context.startActivity(intent)
        } catch (_: Throwable) {
            // Even if background activity start is restricted, the item stays in the Approval Inbox.
        }

        val result = try {
            withTimeoutOrNull(clampedTimeout * 1000L) {
                deferred.await()
            }
        } finally {
            synchronized(lock) {
                pendingMap.remove(token)
                _pendingRequests.value = pendingMap.values.toList()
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
     * Called exclusively by ApprovalActivity or MainActivity's Approval Inbox on a physical tap.
     */
    fun resolveFromUi(localToken: String, approved: Boolean) {
        synchronized(lock) {
            val req = pendingMap[localToken] ?: return
            if (!req.deferred.isCompleted) {
                req.deferred.complete(approved)
            }
        }
    }
}
