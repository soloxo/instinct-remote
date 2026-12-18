package com.instinct.remote

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Manages named JSON macros stored on device under filesDir/macros/.
 * v2.2 additions:
 *  - Per-step "when": {"text":...} or {"not_text":...} (skipped, not failed)
 *  - Per-step "retries" and "retryDelayMs"
 *  - Full v2.2 step ops: open_url, scroll_to_text, scroll_by, back_until, long_press,
 *    long_press_text, drag, clipboard_set, wait_for_idle, is_foreground, tap_node,
 *    set_text_on_node, chat_send
 *  - Record mode: startRecording / recordCommandStep / stopRecording
 */
class MacroManager(
    private val context: Context,
    private val screenCapture: ScreenCaptureService
) {
    private val macroDir: File by lazy {
        File(context.filesDir, "macros").apply { if (!exists()) mkdirs() }
    }

    private val recordLock = Any()
    private var recording = false
    private var recordingDefaultName = "recorded_macro"
    private val recordedSteps = mutableListOf<JSONObject>()

    init {
        seedTemplatesIfMissing()
    }

    // -------------------------------------------------------------------------
    // Record Mode
    // -------------------------------------------------------------------------

    fun startRecording(defaultName: String = "recorded_macro"): JSONObject {
        synchronized(recordLock) {
            recording = true
            recordingDefaultName = sanitizeName(defaultName.ifBlank { "recorded_macro" })
            recordedSteps.clear()
            AppState.setMacroRecordingActive(true)
            AppState.logCommand("Macro recording started ($recordingDefaultName)")
            return JSONObject().apply {
                put("recording", true)
                put("name", recordingDefaultName)
            }
        }
    }

    fun isRecording(): Boolean = synchronized(recordLock) { recording }

    fun recordCommandStep(req: JSONObject) {
        val op = req.optString("op", "").lowercase()
        if (op !in RECORDABLE_OPS) return
        synchronized(recordLock) {
            if (!recording) return
            val step = JSONObject(req.toString())
            step.remove("id")
            recordedSteps.add(step)
        }
    }

    fun stopRecording(nameOverride: String? = null): JSONObject {
        val finalName: String
        val stepsArr = JSONArray()
        synchronized(recordLock) {
            if (!recording) {
                throw IllegalStateException("Macro recording is not active")
            }
            recording = false
            AppState.setMacroRecordingActive(false)
            finalName = sanitizeName(nameOverride?.takeIf { it.isNotBlank() } ?: recordingDefaultName)
            for (s in recordedSteps) {
                stepsArr.put(s)
            }
            recordedSteps.clear()
        }

        if (stepsArr.length() == 0) {
            AppState.logCommand("Macro recording stopped with 0 steps")
            return JSONObject().apply {
                put("saved", false)
                put("name", finalName)
                put("stepCount", 0)
                put("steps", stepsArr)
            }
        }

        val macroObj = JSONObject().apply {
            put("name", finalName)
            put("description", "Recorded workflow (${stepsArr.length()} steps)")
            put("needsAdjustment", false)
            put("destructive", false)
            put("steps", stepsArr)
        }
        saveMacro(macroObj)
        AppState.logCommand("Saved recorded macro '$finalName' (${stepsArr.length()} steps)")
        return JSONObject().apply {
            put("saved", true)
            put("name", finalName)
            put("stepCount", stepsArr.length())
            put("steps", stepsArr)
        }
    }

    // -------------------------------------------------------------------------
    // Storage CRUD
    // -------------------------------------------------------------------------

    private fun seedTemplatesIfMissing() {
        val templates = listOf(
            JSONObject().apply {
                put("name", "whatsapp_channel_post")
                put("description", "Template (needs adjustment for your WhatsApp UI/channel name): post to a WhatsApp channel with caption and file_path.")
                put("needsAdjustment", true)
                put("destructive", false)
                put("params", JSONArray(listOf("caption", "file_path")))
                put("steps", JSONArray().apply {
                    put(JSONObject().apply { put("op", "launch"); put("package", "com.whatsapp") })
                    put(JSONObject().apply { put("op", "wait"); put("ms", 2000) })
                    put(JSONObject().apply { put("op", "tap_text"); put("text", "Updates") })
                    put(JSONObject().apply { put("op", "wait"); put("ms", 1000) })
                    put(JSONObject().apply { put("op", "tap_text"); put("text", "My Channel") })
                    put(JSONObject().apply { put("op", "wait"); put("ms", 1000) })
                    put(JSONObject().apply { put("op", "set_text_by_label"); put("label", "Type a message"); put("value", "{{caption}}") })
                    put(JSONObject().apply { put("op", "tap_text"); put("text", "Send") })
                })
            },
            JSONObject().apply {
                put("name", "tiktok_upload_reel")
                put("description", "Template (needs adjustment for your TikTok UI): upload a reel/video to TikTok with caption and file_path.")
                put("needsAdjustment", true)
                put("destructive", false)
                put("params", JSONArray(listOf("caption", "file_path")))
                put("steps", JSONArray().apply {
                    put(JSONObject().apply { put("op", "launch"); put("package", "com.zhiliaoapp.musically") })
                    put(JSONObject().apply { put("op", "wait"); put("ms", 2500) })
                    put(JSONObject().apply { put("op", "tap_text"); put("text", "Create") })
                    put(JSONObject().apply { put("op", "wait"); put("ms", 1500) })
                    put(JSONObject().apply { put("op", "tap_text"); put("text", "Upload") })
                    put(JSONObject().apply { put("op", "wait"); put("ms", 1500) })
                    put(JSONObject().apply { put("op", "tap_text"); put("text", "Next") })
                    put(JSONObject().apply { put("op", "wait"); put("ms", 1500) })
                    put(JSONObject().apply { put("op", "set_text_by_label"); put("label", "Describe your post"); put("value", "{{caption}}") })
                    put(JSONObject().apply { put("op", "tap_text"); put("text", "Post") })
                })
            },
            JSONObject().apply {
                put("name", "facebook_page_post")
                put("description", "Template (needs adjustment for your Facebook UI): post to a Facebook page with caption and file_path.")
                put("needsAdjustment", true)
                put("destructive", false)
                put("params", JSONArray(listOf("caption", "file_path")))
                put("steps", JSONArray().apply {
                    put(JSONObject().apply { put("op", "launch"); put("package", "com.facebook.katana") })
                    put(JSONObject().apply { put("op", "wait"); put("ms", 2500) })
                    put(JSONObject().apply { put("op", "tap_text"); put("text", "What's on your mind?") })
                    put(JSONObject().apply { put("op", "wait"); put("ms", 1000) })
                    put(JSONObject().apply { put("op", "set_text_by_label"); put("label", "What's on your mind?"); put("value", "{{caption}}") })
                    put(JSONObject().apply { put("op", "tap_text"); put("text", "Post") })
                })
            }
        )

        for (tpl in templates) {
            val file = fileForName(tpl.getString("name"))
            if (!file.exists()) {
                file.writeText(tpl.toString(2))
            }
        }
    }

    private fun sanitizeName(name: String): String {
        val clean = name.trim().replace(Regex("[^A-Za-z0-9_\\-]"), "_")
        if (clean.isEmpty()) throw IllegalArgumentException("Macro name cannot be empty")
        return clean
    }

    private fun fileForName(name: String): File = File(macroDir, "${sanitizeName(name)}.json")

    fun listMacros(): JSONObject {
        val arr = JSONArray()
        val files = macroDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }
            ?.sortedBy { it.name }
            ?: emptyList()
        for (file in files) {
            try {
                arr.put(JSONObject(file.readText()))
            } catch (_: Throwable) {
            }
        }
        return JSONObject().apply { put("macros", arr) }
    }

    fun readMacroJson(name: String): String {
        val file = fileForName(name)
        if (!file.exists()) throw IllegalArgumentException("Macro not found: $name")
        return file.readText()
    }

    fun saveMacro(macroObj: JSONObject): JSONObject {
        val name = sanitizeName(macroObj.getString("name"))
        val steps = macroObj.optJSONArray("steps")
            ?: throw IllegalArgumentException("Macro must include a 'steps' array")
        if (steps.length() == 0) {
            throw IllegalArgumentException("Macro 'steps' cannot be empty")
        }
        macroObj.put("name", name)
        fileForName(name).writeText(macroObj.toString(2))
        return JSONObject().apply {
            put("name", name)
            put("stepCount", steps.length())
        }
    }

    fun renameMacro(oldName: String, newName: String): JSONObject {
        val oldFile = fileForName(oldName)
        if (!oldFile.exists()) throw IllegalArgumentException("Macro not found: $oldName")
        val cleanNew = sanitizeName(newName)
        val obj = JSONObject(oldFile.readText())
        obj.put("name", cleanNew)
        fileForName(cleanNew).writeText(obj.toString(2))
        if (oldFile.name != fileForName(cleanNew).name) {
            oldFile.delete()
        }
        return JSONObject().apply { put("name", cleanNew) }
    }

    fun duplicateMacro(name: String): JSONObject {
        val srcFile = fileForName(name)
        if (!srcFile.exists()) throw IllegalArgumentException("Macro not found: $name")
        val obj = JSONObject(srcFile.readText())
        var idx = 2
        var copyName = "${sanitizeName(name)}_copy"
        while (fileForName(copyName).exists()) {
            copyName = "${sanitizeName(name)}_copy_$idx"
            idx++
        }
        obj.put("name", copyName)
        fileForName(copyName).writeText(obj.toString(2))
        return JSONObject().apply { put("name", copyName) }
    }

    fun deleteMacro(name: String): JSONObject {
        val file = fileForName(name)
        if (!file.exists()) {
            throw IllegalArgumentException("Macro not found: $name")
        }
        file.delete()
        return JSONObject().apply { put("deleted", sanitizeName(name)) }
    }

    fun hasDestructiveStep(name: String): Boolean {
        val file = fileForName(name)
        if (!file.exists()) return false
        val obj = JSONObject(file.readText())
        if (obj.optBoolean("destructive", false)) return true
        val steps = obj.optJSONArray("steps") ?: return false
        for (i in 0 until steps.length()) {
            val step = steps.optJSONObject(i) ?: continue
            if (step.optBoolean("destructive", false)) return true
            val op = step.optString("op", "").lowercase()
            if (op in DESTRUCTIVE_STEP_OPS) return true
            if (op == "key" && step.optString("name", "").lowercase() == "delete") return true
        }
        return false
    }

    // -------------------------------------------------------------------------
    // Execution Engine (when conditions + retries + all v2.2 step ops)
    // -------------------------------------------------------------------------

    suspend fun runMacro(name: String, params: JSONObject?): JSONObject {
        val file = fileForName(name)
        if (!file.exists()) {
            throw IllegalArgumentException("Macro not found: $name")
        }
        val obj = JSONObject(file.readText())
        val steps = obj.getJSONArray("steps")
        val screenshots = JSONArray()
        val stepResults = JSONArray()
        var executedCount = 0
        var skippedCount = 0

        for (i in 0 until steps.length()) {
            val rawStep = steps.getJSONObject(i)
            val step = substituteParams(rawStep, params)
            val op = step.optString("op", "").lowercase()

            // Evaluate optional "when": {"text": "..."} or {"not_text": "..."}
            val whenObj = step.optJSONObject("when")
            if (whenObj != null) {
                val svc = InputAccessibilityService.instance
                val reqText = whenObj.optString("text", "")
                val notText = whenObj.optString("not_text", "")
                var shouldRun = true
                if (reqText.isNotEmpty()) {
                    shouldRun = svc?.isTextPresent(reqText) == true
                }
                if (shouldRun && notText.isNotEmpty()) {
                    shouldRun = svc?.isTextPresent(notText) != true
                }
                if (!shouldRun) {
                    skippedCount++
                    stepResults.put(JSONObject().apply {
                        put("step", i)
                        put("op", op)
                        put("status", "skipped")
                    })
                    continue
                }
            }

            val retries = step.optInt("retries", 0).coerceIn(0, 10)
            val retryDelayMs = step.optLong("retryDelayMs", 500L).coerceIn(50L, 10_000L)
            var lastError: Throwable? = null
            var succeeded = false

            for (attempt in 0..retries) {
                try {
                    executeSingleStep(i, op, step, screenshots)
                    succeeded = true
                    break
                } catch (t: Throwable) {
                    lastError = t
                    if (attempt < retries) {
                        delay(retryDelayMs)
                    }
                }
            }

            if (!succeeded) {
                throw IllegalStateException(
                    "Macro '$name' failed at step $i ($op): ${lastError?.message ?: lastError?.javaClass?.simpleName}",
                    lastError
                )
            }

            executedCount++
            stepResults.put(JSONObject().apply {
                put("step", i)
                put("op", op)
                put("status", "ok")
            })
        }

        return JSONObject().apply {
            put("name", sanitizeName(name))
            put("stepsExecuted", executedCount)
            put("stepsSkipped", skippedCount)
            put("results", stepResults)
            if (screenshots.length() > 0) {
                put("screenshots", screenshots)
            }
        }
    }

    private suspend fun executeSingleStep(
        index: Int,
        op: String,
        step: JSONObject,
        screenshots: JSONArray
    ) {
        when (op) {
            "launch" -> {
                val pkg = step.getString("package")
                val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
                    ?: throw IllegalArgumentException("Package not found: $pkg")
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launchIntent)
            }
            "open_url" -> {
                val url = step.getString("url").trim()
                if (!url.startsWith("http://", ignoreCase = true) &&
                    !url.startsWith("https://", ignoreCase = true)
                ) {
                    throw IllegalArgumentException("Only http(s) URLs are allowed")
                }
                val viewIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(viewIntent)
            }
            "tap_text" -> requireAccessibility().tapText(step.getString("text")).getOrThrow()
            "tap_node" -> requireAccessibility().tapNode(step.getString("id")).getOrThrow()
            "set_text_on_node" -> requireAccessibility().setTextOnNode(step.getString("id"), step.getString("value")).getOrThrow()
            "tap" -> requireAccessibility().performTap(step.getInt("x"), step.getInt("y")).getOrThrow()
            "swipe" -> requireAccessibility().performSwipe(
                step.getInt("x1"), step.getInt("y1"),
                step.getInt("x2"), step.getInt("y2"),
                step.optInt("ms", 300)
            ).getOrThrow()
            "scroll_to_text" -> {
                val res = requireAccessibility().scrollToText(
                    step.getString("text"),
                    step.optInt("maxSwipes", 8),
                    step.optString("direction", "down"),
                    step.optBoolean("tap", false)
                )
                if (!res.optBoolean("found", false)) {
                    throw IllegalStateException("Text '${step.getString("text")}' not found after scrolling")
                }
            }
            "scroll_by" -> requireAccessibility().scrollBy(
                step.optString("direction", "down"),
                step.optDouble("amount", 0.5)
            ).getOrThrow()
            "back_until" -> {
                val res = requireAccessibility().backUntil(
                    step.getString("text"),
                    step.optInt("maxBacks", 5)
                )
                if (!res.optBoolean("found", false)) {
                    throw IllegalStateException("Text '${step.getString("text")}' not found after back_until")
                }
            }
            "long_press" -> requireAccessibility().performLongPress(
                step.getInt("x"), step.getInt("y"), step.optInt("ms", 600)
            ).getOrThrow()
            "long_press_text" -> requireAccessibility().longPressText(
                step.getString("text"), step.optInt("ms", 600)
            ).getOrThrow()
            "drag" -> requireAccessibility().performDrag(
                step.getInt("x1"), step.getInt("y1"),
                step.getInt("x2"), step.getInt("y2"),
                step.optInt("ms", 500)
            ).getOrThrow()
            "text" -> requireAccessibility().setFocusedText(step.getString("s")).getOrThrow()
            "set_text_by_label" -> requireAccessibility().setTextByLabel(step.getString("label"), step.getString("value")).getOrThrow()
            "clipboard_set" -> withContext(Dispatchers.Main) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("InstinctRemote", step.getString("text")))
            }
            "key" -> requireAccessibility().performKey(step.getString("name")).getOrThrow()
            "back" -> requireAccessibility().performKey("back").getOrThrow()
            "home" -> requireAccessibility().performKey("home").getOrThrow()
            "wait" -> delay(step.optLong("ms", 500L).coerceIn(0L, 30_000L))
            "wait_for_idle" -> requireAccessibility().waitForIdle(
                step.optLong("quietMs", 300L),
                step.optLong("maxMs", 3000L)
            )
            "is_foreground" -> {
                val expected = step.getString("package")
                val actual = requireAccessibility().getForegroundPackage()
                if (actual != expected) {
                    throw IllegalStateException("Expected foreground '$expected' but was '$actual'")
                }
            }
            "chat_send" -> {
                ChatStore.append(context, "operator", step.getString("text"))
            }
            "wait_for_text" -> {
                val svc = requireAccessibility()
                val target = step.getString("text")
                val timeoutMs = step.optLong("timeoutMs", 10_000L).coerceIn(500L, 30_000L)
                val deadline = System.currentTimeMillis() + timeoutMs
                var found = false
                while (System.currentTimeMillis() < deadline) {
                    if (svc.isTextPresent(target)) {
                        found = true
                        break
                    }
                    delay(250L)
                }
                if (!found) {
                    throw IllegalStateException("Timed out waiting for text '$target'")
                }
            }
            "screenshot" -> {
                if (!screenCapture.isReady()) {
                    throw IllegalStateException("MediaProjection permission not granted")
                }
                val shot = screenCapture.capture()
                screenshots.put(JSONObject().apply {
                    put("step", index)
                    put(shot.formatKey, shot.base64)
                    put("width", shot.width)
                    put("height", shot.height)
                })
            }
            else -> throw IllegalArgumentException("Unsupported macro step op: $op")
        }
    }

    private fun substituteParams(step: JSONObject, params: JSONObject?): JSONObject {
        if (params == null || params.length() == 0) return step
        var raw = step.toString()
        val keys = params.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = params.optString(k, "")
            raw = raw.replace("{{$k}}", JSONObject.quote(v).removeSurrounding("\""))
        }
        return JSONObject(raw)
    }

    private fun requireAccessibility(): InputAccessibilityService {
        return InputAccessibilityService.instance
            ?: throw IllegalStateException(
                "InputAccessibilityService is not enabled. Enable 'Instinct Remote Input' in Android Accessibility settings."
            )
    }

    companion object {
        private val DESTRUCTIVE_STEP_OPS = setOf("shell", "file_push", "screen_record_start")
        private val RECORDABLE_OPS = setOf(
            "launch", "open_url", "tap_text", "tap_node", "set_text_on_node", "tap", "swipe",
            "scroll_to_text", "scroll_by", "back_until", "long_press", "long_press_text", "drag",
            "text", "set_text_by_label", "clipboard_set", "key", "wait_for_idle", "is_foreground",
            "screenshot", "chat_send"
        )
    }
}
