package com.instinct.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * AccessibilityService used strictly for gesture dispatch (tap, swipe),
 * navigation key actions, and setting text into the focused editable node.
 */
class InputAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()
            if (!pkg.isNullOrBlank()) {
                currentForegroundPackage = pkg
            }
        }
    }

    override fun onInterrupt() {
        // Required override; no-op.
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    suspend fun performTap(x: Int, y: Int): Result<Unit> {
        if (x < 0 || y < 0) {
            return Result.failure(IllegalArgumentException("Tap coordinates must be non-negative"))
        }
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 50L)
        return dispatchSingleStroke(stroke, 5_000L)
    }

    suspend fun performSwipe(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): Result<Unit> {
        val duration = ms.coerceIn(10, 9_000).toLong()
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        return dispatchSingleStroke(stroke, duration + 3_000L)
    }

    private suspend fun dispatchSingleStroke(
        stroke: GestureDescription.StrokeDescription,
        timeoutMs: Long
    ): Result<Unit> {
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val deferred = CompletableDeferred<Boolean>()
        val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                deferred.complete(true)
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                deferred.complete(false)
            }
        }, null)

        if (!dispatched) {
            return Result.failure(IllegalStateException("dispatchGesture returned false"))
        }
        val ok = withTimeoutOrNull(timeoutMs) { deferred.await() }
            ?: return Result.failure(IllegalStateException("Gesture timed out"))
        return if (ok) Result.success(Unit)
        else Result.failure(IllegalStateException("Gesture was cancelled"))
    }

    fun setFocusedText(text: String): Result<Unit> {
        val node = findFocusedEditableNode()
            ?: return Result.failure(IllegalStateException("No focused editable node found"))
        return try {
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (ok) Result.success(Unit)
            else Result.failure(IllegalStateException("ACTION_SET_TEXT failed on focused node"))
        } finally {
            @Suppress("DEPRECATION")
            node.recycle()
        }
    }

    fun performKey(name: String): Result<Unit> {
        return when (name.lowercase()) {
            "back" -> if (performGlobalAction(GLOBAL_ACTION_BACK)) Result.success(Unit)
            else Result.failure(IllegalStateException("GLOBAL_ACTION_BACK failed"))

            "home" -> if (performGlobalAction(GLOBAL_ACTION_HOME)) Result.success(Unit)
            else Result.failure(IllegalStateException("GLOBAL_ACTION_HOME failed"))

            "recents" -> if (performGlobalAction(GLOBAL_ACTION_RECENTS)) Result.success(Unit)
            else Result.failure(IllegalStateException("GLOBAL_ACTION_RECENTS failed"))

            "enter" -> {
                val node = findFocusedEditableNode() ?: findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (node == null) {
                    Result.failure(IllegalStateException("No focused node for enter key"))
                } else {
                    try {
                        val ok = node.performAction(
                            AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
                        )
                        if (ok) Result.success(Unit)
                        else Result.failure(IllegalStateException("ACTION_IME_ENTER failed"))
                    } finally {
                        @Suppress("DEPRECATION")
                        node.recycle()
                    }
                }
            }

            "delete" -> {
                val node = findFocusedEditableNode()
                    ?: return Result.failure(IllegalStateException("No focused editable node for delete"))
                try {
                    val existing = node.text?.toString() ?: ""
                    if (existing.isEmpty()) {
                        return Result.success(Unit)
                    }
                    val selStart = node.textSelectionStart
                    val selEnd = node.textSelectionEnd
                    val newText = if (selStart >= 0 && selEnd >= selStart && selEnd <= existing.length) {
                        if (selStart != selEnd) {
                            existing.removeRange(selStart, selEnd)
                        } else if (selStart > 0) {
                            existing.removeRange(selStart - 1, selStart)
                        } else {
                            existing
                        }
                    } else {
                        existing.dropLast(1)
                    }
                    val args = Bundle().apply {
                        putCharSequence(
                            AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                            newText
                        )
                    }
                    val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    if (ok) Result.success(Unit)
                    else Result.failure(IllegalStateException("Failed to delete text"))
                } finally {
                    @Suppress("DEPRECATION")
                    node.recycle()
                }
            }

            else -> Result.failure(IllegalArgumentException("Unsupported key: $name"))
        }
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val focused = findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null) {
            if (focused.isEditable) return focused
            @Suppress("DEPRECATION")
            focused.recycle()
        }
        val root = rootInActiveWindow ?: return null
        return findEditableFocusedRecursive(root).also { found ->
            if (found !== root) {
                @Suppress("DEPRECATION")
                root.recycle()
            }
        }
    }

    private fun findEditableFocusedRecursive(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isFocused && node.isEditable) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findEditableFocusedRecursive(child)
            if (match != null) {
                if (match !== child) {
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
                return match
            }
            @Suppress("DEPRECATION")
            child.recycle()
        }
        return null
    }

    companion object {
        @Volatile
        var instance: InputAccessibilityService? = null
            private set

        @Volatile
        var currentForegroundPackage: String = ""
            private set

        fun isEnabled(): Boolean = instance != null
    }
}
