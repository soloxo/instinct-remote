package com.instinct.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * AccessibilityService used for UI tree inspection, gesture dispatch (tap, swipe),
 * navigation key actions, and setting text into editable nodes.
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

    // -------------------------------------------------------------------------
    // UI Tree Inspection & Node Matching
    // -------------------------------------------------------------------------

    fun dumpUiTree(): JSONObject {
        val root = rootInActiveWindow
            ?: throw IllegalStateException("No active window available for UI dump")

        var nodeCount = 0
        var estimatedBytes = 0
        var truncated = false

        fun buildNode(node: AccessibilityNodeInfo): JSONObject? {
            if (nodeCount >= MAX_UI_NODES || estimatedBytes >= MAX_UI_BYTES) {
                truncated = true
                return null
            }
            nodeCount++

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val boundsObj = JSONObject().apply {
                put("l", rect.left)
                put("t", rect.top)
                put("r", rect.right)
                put("b", rect.bottom)
            }

            val text = node.text?.toString() ?: ""
            val desc = node.contentDescription?.toString() ?: ""
            val cls = node.className?.toString() ?: ""
            val resId = node.viewIdResourceName ?: ""

            val obj = JSONObject().apply {
                put("text", text)
                put("contentDescription", desc)
                put("className", cls)
                put("viewIdResourceName", resId)
                put("bounds", boundsObj)
                put("clickable", node.isClickable)
                put("editable", node.isEditable)
                put("enabled", node.isEnabled)
                put("focused", node.isFocused)
            }

            // Approximate UTF-8 byte footprint to enforce the 200 KB cap cleanly.
            estimatedBytes += 160 + text.length + desc.length + cls.length + resId.length

            val childrenArr = JSONArray()
            for (i in 0 until node.childCount) {
                if (nodeCount >= MAX_UI_NODES || estimatedBytes >= MAX_UI_BYTES) {
                    truncated = true
                    break
                }
                val child = node.getChild(i) ?: continue
                try {
                    val childJson = buildNode(child)
                    if (childJson != null) {
                        childrenArr.put(childJson)
                    }
                } finally {
                    @Suppress("DEPRECATION")
                    child.recycle()
                }
            }
            obj.put("children", childrenArr)
            return obj
        }

        return try {
            val tree = buildNode(root) ?: JSONObject()
            JSONObject().apply {
                put("nodeCount", nodeCount)
                put("truncated", truncated)
                put("tree", tree)
            }
        } finally {
            @Suppress("DEPRECATION")
            root.recycle()
        }
    }

    /**
     * Finds a node matching [query] by priority:
     * 1. Exact text match
     * 2. Exact contentDescription match
     * 3. Prefix match on text or contentDescription
     */
    private fun collectAllNodes(root: AccessibilityNodeInfo): MutableList<AccessibilityNodeInfo> {
        val list = mutableListOf<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo) {
            if (list.size >= MAX_UI_NODES * 2) return
            list.add(node)
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child)
            }
        }
        walk(root)
        return list
    }

    private fun matchNode(
        nodes: List<AccessibilityNodeInfo>,
        query: String,
        requireEditable: Boolean = false
    ): AccessibilityNodeInfo? {
        val q = query.trim()
        if (q.isEmpty()) return null

        fun eligible(n: AccessibilityNodeInfo): Boolean = !requireEditable || n.isEditable

        // 1. Exact text
        nodes.firstOrNull { eligible(it) && (it.text?.toString()?.trim() == q) }?.let { return it }
        nodes.firstOrNull { eligible(it) && (it.text?.toString()?.trim()?.equals(q, ignoreCase = true) == true) }?.let { return it }

        // 2. Exact contentDescription
        nodes.firstOrNull { eligible(it) && (it.contentDescription?.toString()?.trim() == q) }?.let { return it }
        nodes.firstOrNull { eligible(it) && (it.contentDescription?.toString()?.trim()?.equals(q, ignoreCase = true) == true) }?.let { return it }

        // 3. Prefix match on text or contentDescription (or hintText if editable)
        nodes.firstOrNull {
            eligible(it) && (
                it.text?.toString()?.trim()?.startsWith(q, ignoreCase = true) == true ||
                    it.contentDescription?.toString()?.trim()?.startsWith(q, ignoreCase = true) == true ||
                    (requireEditable && it.hintText?.toString()?.trim()?.startsWith(q, ignoreCase = true) == true)
                )
        }?.let { return it }

        return null
    }

    fun isTextPresent(query: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val nodes = collectAllNodes(root)
        return try {
            matchNode(nodes, query, requireEditable = false) != null
        } finally {
            nodes.forEach {
                @Suppress("DEPRECATION")
                it.recycle()
            }
        }
    }

    suspend fun tapText(query: String): Result<JSONObject> {
        val root = rootInActiveWindow
            ?: return Result.failure(IllegalStateException("No active window"))
        val nodes = collectAllNodes(root)
        try {
            val target = matchNode(nodes, query, requireEditable = false)
                ?: return Result.failure(IllegalStateException("No UI node matching '$query'"))

            val rect = Rect()
            target.getBoundsInScreen(rect)
            val cx = rect.centerX()
            val cy = rect.centerY()

            // Try clicking the node itself or its nearest clickable ancestor first.
            var clicked = false
            if (target.isClickable) {
                clicked = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } else {
                var parent = target.parent
                while (parent != null) {
                    if (parent.isClickable) {
                        clicked = parent.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        @Suppress("DEPRECATION")
                        parent.recycle()
                        break
                    }
                    val next = parent.parent
                    @Suppress("DEPRECATION")
                    parent.recycle()
                    parent = next
                }
            }

            if (!clicked) {
                if (cx >= 0 && cy >= 0) {
                    performTap(cx, cy).getOrThrow()
                } else {
                    return Result.failure(IllegalStateException("Matched node '$query' is not clickable and has invalid bounds"))
                }
            }

            return Result.success(JSONObject().apply {
                put("matchedText", target.text?.toString() ?: "")
                put("matchedDescription", target.contentDescription?.toString() ?: "")
                put("x", cx)
                put("y", cy)
            })
        } finally {
            nodes.forEach {
                @Suppress("DEPRECATION")
                it.recycle()
            }
        }
    }

    fun setTextByLabel(label: String, value: String): Result<Unit> {
        val root = rootInActiveWindow
            ?: return Result.failure(IllegalStateException("No active window"))
        val nodes = collectAllNodes(root)
        try {
            // First try matching an editable node directly by text/contentDescription/hint.
            var editableTarget = matchNode(nodes, label, requireEditable = true)

            // Fallback: find a label node and locate the nearest editable sibling/child or next editable node.
            if (editableTarget == null) {
                val labelNode = matchNode(nodes, label, requireEditable = false)
                if (labelNode != null) {
                    val idx = nodes.indexOf(labelNode)
                    editableTarget = nodes.drop(idx + 1).firstOrNull { it.isEditable }
                        ?: nodes.firstOrNull { it.isEditable }
                }
            }

            if (editableTarget == null) {
                return Result.failure(IllegalStateException("No editable node found for label '$label'"))
            }

            editableTarget.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            val ok = editableTarget.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            return if (ok) Result.success(Unit)
            else Result.failure(IllegalStateException("ACTION_SET_TEXT failed for label '$label'"))
        } finally {
            nodes.forEach {
                @Suppress("DEPRECATION")
                it.recycle()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Gestures, Text, and Navigation Keys
    // -------------------------------------------------------------------------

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
        private const val MAX_UI_NODES = 400
        private const val MAX_UI_BYTES = 200 * 1024

        @Volatile
        var instance: InputAccessibilityService? = null
            private set

        @Volatile
        var currentForegroundPackage: String = ""
            private set

        fun isEnabled(): Boolean = instance != null
    }
}
