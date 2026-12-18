package com.instinct.remote

import android.content.Context
import android.content.Intent
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Manages named JSON macros stored on device under filesDir/macros/.
 * Ships three template macros marked as needing adjustment:
 *  - whatsapp_channel_post
 *  - tiktok_upload_reel
 *  - facebook_page_post
 */
class MacroManager(
    private val context: Context,
    private val screenCapture: ScreenCaptureService
) {
    private val macroDir: File by lazy {
        File(context.filesDir, "macros").apply { if (!exists()) mkdirs() }
    }

    init {
        seedTemplatesIfMissing()
    }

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
                val obj = JSONObject(file.readText())
                arr.put(obj)
            } catch (_: Throwable) {
            }
        }
        return JSONObject().apply { put("macros", arr) }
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

    suspend fun runMacro(name: String, params: JSONObject?): JSONObject {
        val file = fileForName(name)
        if (!file.exists()) {
            throw IllegalArgumentException("Macro not found: $name")
        }
        val obj = JSONObject(file.readText())
        val steps = obj.getJSONArray("steps")
        val screenshots = JSONArray()

        for (i in 0 until steps.length()) {
            val rawStep = steps.getJSONObject(i)
            val step = substituteParams(rawStep, params)
            val op = step.optString("op", "").lowercase()

            try {
                when (op) {
                    "launch" -> {
                        val pkg = step.getString("package")
                        val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
                            ?: throw IllegalArgumentException("Package not found: $pkg")
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(launchIntent)
                    }
                    "tap_text" -> {
                        val svc = requireAccessibility()
                        svc.tapText(step.getString("text")).getOrThrow()
                    }
                    "tap" -> {
                        val svc = requireAccessibility()
                        svc.performTap(step.getInt("x"), step.getInt("y")).getOrThrow()
                    }
                    "swipe" -> {
                        val svc = requireAccessibility()
                        svc.performSwipe(
                            step.getInt("x1"),
                            step.getInt("y1"),
                            step.getInt("x2"),
                            step.getInt("y2"),
                            step.optInt("ms", 300)
                        ).getOrThrow()
                    }
                    "text" -> {
                        val svc = requireAccessibility()
                        svc.setFocusedText(step.getString("s")).getOrThrow()
                    }
                    "set_text_by_label" -> {
                        val svc = requireAccessibility()
                        svc.setTextByLabel(step.getString("label"), step.getString("value")).getOrThrow()
                    }
                    "key" -> {
                        val svc = requireAccessibility()
                        svc.performKey(step.getString("name")).getOrThrow()
                    }
                    "back" -> {
                        val svc = requireAccessibility()
                        svc.performKey("back").getOrThrow()
                    }
                    "home" -> {
                        val svc = requireAccessibility()
                        svc.performKey("home").getOrThrow()
                    }
                    "wait" -> {
                        val ms = step.optLong("ms", 500L).coerceIn(0L, 30_000L)
                        delay(ms)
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
                            put("step", i)
                            put(shot.formatKey, shot.base64)
                            put("width", shot.width)
                            put("height", shot.height)
                        })
                    }
                    else -> throw IllegalArgumentException("Unsupported macro step op: $op")
                }
            } catch (t: Throwable) {
                throw IllegalStateException(
                    "Macro '$name' failed at step $i ($op): ${t.message ?: t.javaClass.simpleName}",
                    t
                )
            }
        }

        return JSONObject().apply {
            put("name", sanitizeName(name))
            put("stepsExecuted", steps.length())
            if (screenshots.length() > 0) {
                put("screenshots", screenshots)
            }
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
    }
}
