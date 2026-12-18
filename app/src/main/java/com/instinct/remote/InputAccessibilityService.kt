package com.instinct.remote

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import kotlin.math.roundToInt

/**
 * AccessibilityService providing:
 *  - Stable-ID UI tree dump (dump_ui) & flat clickable dump (dump_clickable)
 *  - wait_for_idle, tap_node, set_text_on_node, tap_text, set_text_by_label
 *  - scroll_to_text, scroll_by, back_until, long_press, long_press_text, drag
 *  - Gesture dispatch (tap, swipe), text setting, navigation keys, foreground tracking
 */
class InputAccessibilityService : AccessibilityService() {

    private data class IndexedNode(
        val id: String,
        val indexPath: String,
        val node: AccessibilityNodeInfo
    )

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

    fun getForegroundPackage(): String {
        val rootPkg = try {
            rootInActiveWindow?.let { root ->
                val p = root.packageName?.toString()
                @Suppress("DEPRECATION")
                root.recycle()
                p
            }
        } catch (_: Throwable) {
            null
        }
        return rootPkg?.takeIf { it.isNotBlank() } ?: currentForegroundPackage
    }

    // -------------------------------------------------------------------------
    // Stable Node ID = first 12 hex chars of SHA-256(viewIdResourceName|className|indexPath)
    // -------------------------------------------------------------------------

    private fun computeStableNodeId(
        viewId: String,
        className: String,
        indexPath: String
    ): String {
        val input = "$viewId|$className|$indexPath"
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { "%02x".format(it) }
    }

    private fun collectIndexedNodes(root: AccessibilityNodeInfo): MutableList<IndexedNode> {
        val list = mutableListOf<IndexedNode>()
        fun walk(node: AccessibilityNodeInfo, path: String) {
            if (list.size >= MAX_UI_NODES * 2) return
            val viewId = node.viewIdResourceName ?: ""
            val cls = node.className?.toString() ?: ""
            val id = computeStableNodeId(viewId, cls, path)
            list.add(IndexedNode(id, path, node))
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, "$path/$i")
            }
        }
        walk(root, "0")
        return list
    }

    private fun recycleIndexed(nodes: List<IndexedNode>) {
        nodes.forEach {
            try {
                @Suppress("DEPRECATION")
                it.node.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    private fun computeTreeSignature(): String {
        val root = rootInActiveWindow ?: return "empty"
        val nodes = collectIndexedNodes(root)
        return try {
            val sb = StringBuilder(4096)
            val rect = Rect()
            for (item in nodes.take(MAX_UI_NODES)) {
                item.node.getBoundsInScreen(rect)
                sb.append(item.id).append(':')
                    .append(item.node.text?.toString() ?: "").append(':')
                    .append(rect.left).append(',').append(rect.top).append(',')
                    .append(rect.right).append(',').append(rect.bottom).append(';')
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(sb.toString().toByteArray(Charsets.UTF_8))
            digest.joinToString("") { "%02x".format(it) }
        } finally {
            recycleIndexed(nodes)
        }
    }

    suspend fun waitForIdle(quietMs: Long = 300L, maxMs: Long = 3000L): JSONObject {
        val qMs = quietMs.coerceIn(50L, 5_000L)
        val mMs = maxMs.coerceIn(qMs, 15_000L)
        val start = System.currentTimeMillis()
        var prevSig = computeTreeSignature()
        while (System.currentTimeMillis() - start < mMs) {
            delay(qMs)
            val currSig = computeTreeSignature()
            if (currSig == prevSig) {
                return JSONObject().apply {
                    put("idle", true)
                    put("waitedMs", System.currentTimeMillis() - start)
                }
            }
            prevSig = currSig
        }
        return JSONObject().apply {
            put("idle", false)
            put("waitedMs", System.currentTimeMillis() - start)
        }
    }

    // -------------------------------------------------------------------------
    // UI Tree Dump & Clickable Dump
    // -------------------------------------------------------------------------

    fun dumpUiTree(): JSONObject {
        val root = rootInActiveWindow
            ?: throw IllegalStateException("No active window available for UI dump")

        var nodeCount = 0
        var estimatedBytes = 0
        var truncated = false

        fun buildNode(node: AccessibilityNodeInfo, path: String): JSONObject? {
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
            val stableId = computeStableNodeId(resId, cls, path)

            val obj = JSONObject().apply {
                put("id", stableId)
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

            estimatedBytes += 180 + text.length + desc.length + cls.length + resId.length

            val childrenArr = JSONArray()
            for (i in 0 until node.childCount) {
                if (nodeCount >= MAX_UI_NODES || estimatedBytes >= MAX_UI_BYTES) {
                    truncated = true
                    break
                }
                val child = node.getChild(i) ?: continue
                try {
                    val childJson = buildNode(child, "$path/$i")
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
            val tree = buildNode(root, "0") ?: JSONObject()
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

    fun dumpClickable(): JSONObject {
        val root = rootInActiveWindow
            ?: throw IllegalStateException("No active window available for dump_clickable")
        val nodes = collectIndexedNodes(root)
        return try {
            val arr = JSONArray()
            val rect = Rect()
            for (item in nodes) {
                val n = item.node
                if (!n.isClickable && !n.isEditable && !n.isFocused) continue
                n.getBoundsInScreen(rect)
                arr.put(JSONObject().apply {
                    put("id", item.id)
                    put("text", n.text?.toString() ?: "")
                    put("desc", n.contentDescription?.toString() ?: "")
                    put("className", n.className?.toString() ?: "")
                    put("bounds", JSONObject().apply {
                        put("l", rect.left)
                        put("t", rect.top)
                        put("r", rect.right)
                        put("b", rect.bottom)
                    })
                    put("focused", n.isFocused)
                    put("editable", n.isEditable)
                })
                if (arr.length() >= MAX_UI_NODES) break
            }
            JSONObject().apply {
                put("count", arr.length())
                put("nodes", arr)
            }
        } finally {
            recycleIndexed(nodes)
        }
    }

    // -------------------------------------------------------------------------
    // Node-ID & Text-Based Actions (all wait for idle first)
    // -------------------------------------------------------------------------

    suspend fun tapNode(id: String): Result<JSONObject> {
        waitForIdle(200L, 1500L)
        val root = rootInActiveWindow
            ?: return Result.failure(IllegalStateException("No active window"))
        val nodes = collectIndexedNodes(root)
        return try {
            val item = nodes.firstOrNull { it.id == id }
                ?: return Result.failure(IllegalStateException("Node '$id' is no longer present in the UI tree"))
            val rect = Rect()
            item.node.getBoundsInScreen(rect)
            val cx = rect.centerX()
            val cy = rect.centerY()
            if (cx < 0 || cy < 0) {
                return Result.failure(IllegalStateException("Node '$id' has invalid bounds"))
            }
            performTap(cx, cy).getOrThrow()
            Result.success(JSONObject().apply {
                put("id", id)
                put("x", cx)
                put("y", cy)
            })
        } finally {
            recycleIndexed(nodes)
        }
    }

    suspend fun setTextOnNode(id: String, value: String): Result<JSONObject> {
        waitForIdle(200L, 1500L)
        val root = rootInActiveWindow
            ?: return Result.failure(IllegalStateException("No active window"))
        val nodes = collectIndexedNodes(root)
        return try {
            val item = nodes.firstOrNull { it.id == id }
                ?: return Result.failure(IllegalStateException("Node '$id' not found in UI tree"))
            val node = item.node
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
            val ok = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
            if (!ok) {
                return Result.failure(IllegalStateException("ACTION_SET_TEXT failed on node '$id'"))
            }
            node.refresh()
            val verified = node.text?.toString() == value
            Result.success(JSONObject().apply {
                put("set", true)
                put("verified", verified)
                put("id", id)
            })
        } finally {
            recycleIndexed(nodes)
        }
    }

    private fun matchIndexedNode(
        nodes: List<IndexedNode>,
        query: String,
        requireEditable: Boolean = false
    ): IndexedNode? {
        val q = query.trim()
        if (q.isEmpty()) return null

        fun eligible(n: AccessibilityNodeInfo): Boolean = !requireEditable || n.isEditable

        // 1. Exact text
        nodes.firstOrNull { eligible(it.node) && (it.node.text?.toString()?.trim() == q) }?.let { return it }
        nodes.firstOrNull { eligible(it.node) && (it.node.text?.toString()?.trim()?.equals(q, ignoreCase = true) == true) }?.let { return it }

        // 2. Exact contentDescription
        nodes.firstOrNull { eligible(it.node) && (it.node.contentDescription?.toString()?.trim() == q) }?.let { return it }
        nodes.firstOrNull { eligible(it.node) && (it.node.contentDescription?.toString()?.trim()?.equals(q, ignoreCase = true) == true) }?.let { return it }

        // 3. Prefix match
        nodes.firstOrNull {
            eligible(it.node) && (
                it.node.text?.toString()?.trim()?.startsWith(q, ignoreCase = true) == true ||
                    it.node.contentDescription?.toString()?.trim()?.startsWith(q, ignoreCase = true) == true ||
                    (requireEditable && it.node.hintText?.toString()?.trim()?.startsWith(q, ignoreCase = true) == true)
                )
        }?.let { return it }

        return null
    }

    fun isTextPresent(query: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val nodes = collectIndexedNodes(root)
        return try {
            matchIndexedNode(nodes, query, requireEditable = false) != null
        } finally {
            recycleIndexed(nodes)
        }
    }

    suspend fun tapText(query: String): Result<JSONObject> {
        waitForIdle(200L, 1500L)
        val root = rootInActiveWindow
            ?: return Result.failure(IllegalStateException("No active window"))
        val nodes = collectIndexedNodes(root)
        try {
            val item = matchIndexedNode(nodes, query, requireEditable = false)
                ?: return Result.failure(IllegalStateException("No UI node matching '$query'"))
            val target = item.node
            val rect = Rect()
            target.getBoundsInScreen(rect)
            val cx = rect.centerX()
            val cy = rect.centerY()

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
                put("id", item.id)
                put("matchedText", target.text?.toString() ?: "")
                put("matchedDescription", target.contentDescription?.toString() ?: "")
                put("x", cx)
                put("y", cy)
            })
        } finally {
            recycleIndexed(nodes)
        }
    }

    suspend fun setTextByLabel(label: String, value: String): Result<Unit> {
        waitForIdle(200L, 1500L)
        val root = rootInActiveWindow
            ?: return Result.failure(IllegalStateException("No active window"))
        val nodes = collectIndexedNodes(root)
        try {
            var editableTarget = matchIndexedNode(nodes, label, requireEditable = true)?.node

            if (editableTarget == null) {
                val labelItem = matchIndexedNode(nodes, label, requireEditable = false)
                if (labelItem != null) {
                    val idx = nodes.indexOf(labelItem)
                    editableTarget = nodes.drop(idx + 1).firstOrNull { it.node.isEditable }?.node
                        ?: nodes.firstOrNull { it.node.isEditable }?.node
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
            recycleIndexed(nodes)
        }
    }

    // -------------------------------------------------------------------------
    // Back Until, Scroll To Text, Scroll By, Long Press, Drag
    // -------------------------------------------------------------------------

    suspend fun backUntil(text: String, maxBacks: Int = 5): JSONObject {
        val limit = maxBacks.coerceIn(1, 20)
        if (isTextPresent(text)) {
            return JSONObject().apply {
                put("found", true)
                put("backs", 0)
            }
        }
        var backs = 0
        while (backs < limit) {
            performGlobalAction(GLOBAL_ACTION_BACK)
            backs++
            waitForIdle(250L, 1500L)
            if (isTextPresent(text)) {
                return JSONObject().apply {
                    put("found", true)
                    put("backs", backs)
                }
            }
        }
        return JSONObject().apply {
            put("found", false)
            put("backs", backs)
        }
    }

    private fun findScrollContainerRect(): Pair<Rect, Pair<Int, Int>> {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels.coerceAtLeast(1)
        val screenH = dm.heightPixels.coerceAtLeast(1)
        val fallback = Rect(0, (screenH * 0.12f).roundToInt(), screenW, (screenH * 0.84f).roundToInt())

        val root = rootInActiveWindow ?: return fallback to (screenW to screenH)
        val nodes = collectIndexedNodes(root)
        return try {
            val scrollable = nodes.firstOrNull { it.node.isScrollable && it.node.isFocused }
                ?: nodes.firstOrNull { it.node.isScrollable }
            if (scrollable != null) {
                val r = Rect()
                scrollable.node.getBoundsInScreen(r)
                if (r.width() > 100 && r.height() > 150) {
                    return r to (screenW to screenH)
                }
            }
            fallback to (screenW to screenH)
        } finally {
            recycleIndexed(nodes)
        }
    }

    suspend fun scrollBy(direction: String, amount: Double = 0.5): Result<JSONObject> {
        val (rect, screen) = findScrollContainerRect()
        val (screenW, screenH) = screen
        val frac = amount.coerceIn(0.1, 0.85)
        // Safety rule: never start a swipe in the bottom 15% of the screen (system nav gesture zone).
        val maxSafeStartY = (screenH * 0.85).roundToInt()
        val safeTop = rect.top.coerceAtLeast((screenH * 0.10).roundToInt())
        val safeBottom = rect.bottom.coerceAtMost(maxSafeStartY)
        val cx = rect.centerX().coerceIn(50, screenW - 50)
        val cy = ((safeTop + safeBottom) / 2).coerceIn(safeTop, safeBottom)
        val spanY = ((safeBottom - safeTop) * frac).roundToInt().coerceAtLeast(80)
        val spanX = (rect.width() * frac).roundToInt().coerceAtLeast(80)

        val (x1, y1, x2, y2) = when (direction.lowercase()) {
            "down" -> {
                val sy = (cy + spanY / 2).coerceAtMost(maxSafeStartY)
                val ey = (sy - spanY).coerceAtLeast(safeTop)
                intArrayOf(cx, sy, cx, ey)
            }
            "up" -> {
                val sy = (cy - spanY / 2).coerceAtLeast(safeTop)
                val ey = (sy + spanY).coerceAtMost(screenH - 50)
                intArrayOf(cx, sy, cx, ey)
            }
            "right" -> {
                val sx = (cx + spanX / 2).coerceAtMost(rect.right - 20)
                val ex = (sx - spanX).coerceAtLeast(rect.left + 20)
                intArrayOf(sx, cy.coerceAtMost(maxSafeStartY), ex, cy.coerceAtMost(maxSafeStartY))
            }
            "left" -> {
                val sx = (cx - spanX / 2).coerceAtLeast(rect.left + 20)
                val ex = (sx + spanX).coerceAtMost(rect.right - 20)
                intArrayOf(sx, cy.coerceAtMost(maxSafeStartY), ex, cy.coerceAtMost(maxSafeStartY))
            }
            else -> return Result.failure(IllegalArgumentException("Invalid scroll direction: $direction"))
        }

        performSwipe(x1, y1, x2, y2, 350).getOrThrow()
        waitForIdle(200L, 1200L)
        return Result.success(JSONObject().apply {
            put("scrolled", true)
            put("direction", direction.lowercase())
            put("amount", frac)
        })
    }

    suspend fun scrollToText(
        text: String,
        maxSwipes: Int = 8,
        direction: String = "down",
        tap: Boolean = false
    ): JSONObject {
        val limit = maxSwipes.coerceIn(1, 25)
        var swipes = 0

        while (true) {
            val root = rootInActiveWindow
            if (root != null) {
                val nodes = collectIndexedNodes(root)
                val match = try {
                    matchIndexedNode(nodes, text, requireEditable = false)?.let { item ->
                        val rect = Rect()
                        item.node.getBoundsInScreen(rect)
                        Triple(item.id, rect.centerX(), rect.centerY())
                    }
                } finally {
                    recycleIndexed(nodes)
                }

                if (match != null) {
                    val (id, cx, cy) = match
                    if (tap) {
                        performTap(cx, cy)
                    }
                    return JSONObject().apply {
                        put("found", true)
                        put("swipes", swipes)
                        put("id", id)
                        put("x", cx)
                        put("y", cy)
                    }
                }
            }

            if (swipes >= limit) {
                return JSONObject().apply {
                    put("found", false)
                    put("swipes", swipes)
                    put("id", "")
                    put("x", -1)
                    put("y", -1)
                }
            }

            scrollBy(direction, 0.55).getOrThrow()
            swipes++
        }
    }

    suspend fun performLongPress(x: Int, y: Int, ms: Int = 600): Result<Unit> {
        if (x < 0 || y < 0) {
            return Result.failure(IllegalArgumentException("Coordinates must be non-negative"))
        }
        val duration = ms.coerceIn(300, 5_000).toLong()
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        return dispatchSingleStroke(stroke, duration + 3_000L)
    }

    suspend fun longPressText(query: String, ms: Int = 600): Result<JSONObject> {
        waitForIdle(200L, 1500L)
        val root = rootInActiveWindow
            ?: return Result.failure(IllegalStateException("No active window"))
        val nodes = collectIndexedNodes(root)
        return try {
            val item = matchIndexedNode(nodes, query, requireEditable = false)
                ?: return Result.failure(IllegalStateException("No UI node matching '$query'"))
            val rect = Rect()
            item.node.getBoundsInScreen(rect)
            val cx = rect.centerX()
            val cy = rect.centerY()
            performLongPress(cx, cy, ms).getOrThrow()
            Result.success(JSONObject().apply {
                put("id", item.id)
                put("x", cx)
                put("y", cy)
            })
        } finally {
            recycleIndexed(nodes)
        }
    }

    suspend fun performDrag(x1: Int, y1: Int, x2: Int, y2: Int, ms: Int = 500): Result<Unit> {
        val duration = ms.coerceIn(100, 9_000).toLong()
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, duration)
        return dispatchSingleStroke(stroke, duration + 3_000L)
    }

    // -------------------------------------------------------------------------
    // Core Gestures, Text, and Navigation Keys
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
