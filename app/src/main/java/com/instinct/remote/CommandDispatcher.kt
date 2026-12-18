package com.instinct.remote

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Dispatches decrypted JSON commands and builds JSON responses.
 * Enforces ApprovalGate for always-approve operations and per-op timeouts.
 */
class CommandDispatcher(
    private val context: Context,
    private val screenCaptureService: ScreenCaptureService,
    private val audioHelper: AudioManagerHelper,
    private val macroManager: MacroManager,
    private val ocrManager: OcrManager,
    private val onStartLive: () -> Unit,
    private val onStopLive: (reason: String) -> Unit,
    private val onSetLiveMuted: (muted: Boolean) -> Unit,
    private val onStartStream: (fps: Double, maxWidth: Int, quality: Int) -> Unit,
    private val onStopStream: () -> Unit
) {

    suspend fun dispatch(requestJson: String): String {
        var reqId = ""
        var op = "unknown"
        return try {
            AppState.touchActivity()
            val req = JSONObject(requestJson)
            reqId = req.optString("id", "")
            op = req.optString("op", "")
            if (reqId.isBlank() || op.isBlank()) {
                return errorResponse(reqId, "Missing required 'id' or 'op' field")
            }

            // Enforce always-approve policy for direct calls.
            if (op != "request_approval" && requiresHumanApproval(op, req)) {
                val msg = "Operation '$op' requires on-device human approval. Use 'request_approval' with summary and action."
                AppState.logCommand("BLOCKED (approval required) op=$op id=$reqId")
                return errorResponse(reqId, msg)
            }

            val timeoutMs = timeoutForOp(op, req)
            val data = withTimeout(timeoutMs) {
                executeOp(op, req, approvedByHuman = false)
            }
            AppState.logCommand("OK op=$op id=$reqId")
            JSONObject().apply {
                put("id", reqId)
                put("ok", true)
                put("error", "")
                put("data", data)
            }.toString()
        } catch (_: TimeoutCancellationException) {
            AppState.logCommand("TIMEOUT op=$op id=$reqId")
            errorResponse(reqId, "Command '$op' timed out")
        } catch (t: Throwable) {
            val msg = t.message ?: t.javaClass.simpleName
            AppState.logCommand("ERR op=$op id=$reqId: $msg")
            errorResponse(reqId, msg)
        }
    }

    private fun requiresHumanApproval(op: String, req: JSONObject): Boolean {
        val alwaysApprove = AppState.getAlwaysApproveOps(context)
        if (op in alwaysApprove) return true
        if (op == "macro_run") {
            val name = req.optString("name", "")
            if (name.isNotEmpty() && macroManager.hasDestructiveStep(name)) {
                return true
            }
        }
        return false
    }

    private fun timeoutForOp(op: String, req: JSONObject): Long {
        return when (op) {
            "shell" -> SHELL_TIMEOUT_MS
            "audio_record" -> (req.optDouble("seconds", 5.0).coerceIn(1.0, 60.0) * 1000.0).toLong() + 8_000L
            "audio_play" -> 65_000L
            "macro_run" -> 120_000L
            "request_approval" -> (req.optInt("timeoutSec", 30).coerceIn(5, 300) * 1000L) + 40_000L
            "ocr", "tap_ocr_text" -> 15_000L
            else -> DEFAULT_TIMEOUT_MS
        }
    }

    private suspend fun executeOp(op: String, req: JSONObject, approvedByHuman: Boolean): JSONObject {
        return when (op) {
            "ping" -> handlePing()
            "screenshot" -> withContext(Dispatchers.IO) { handleScreenshot() }
            "tap" -> handleTap(req)
            "swipe" -> handleSwipe(req)
            "text" -> handleText(req)
            "key" -> handleKey(req)
            "launch" -> handleLaunch(req)
            "apps" -> withContext(Dispatchers.IO) { handleApps() }
            "file_pull" -> withContext(Dispatchers.IO) { handleFilePull(req) }
            "file_push" -> withContext(Dispatchers.IO) { handleFilePush(req) }
            "shell" -> withContext(Dispatchers.IO) { handleShell(req) }

            // 1. UI Tree
            "dump_ui" -> handleDumpUi()
            "tap_text" -> handleTapText(req)
            "set_text_by_label" -> handleSetTextByLabel(req)

            // 2. Audio
            "audio_record" -> withContext(Dispatchers.IO) { handleAudioRecord(req) }
            "audio_play" -> withContext(Dispatchers.IO) { handleAudioPlay(req) }

            // 3. Live Listening
            "live_start" -> {
                onStartLive()
                JSONObject().apply { put("state", AppState.liveState.value.name.lowercase()) }
            }
            "live_stop" -> {
                onStopLive("operator command")
                JSONObject().apply { put("state", AppState.liveState.value.name.lowercase()) }
            }
            "live_mute" -> {
                val muted = req.optBoolean("muted", true)
                onSetLiveMuted(muted)
                JSONObject().apply { put("state", AppState.liveState.value.name.lowercase()) }
            }

            // 5. Macros
            "macro_list" -> withContext(Dispatchers.IO) { macroManager.listMacros() }
            "macro_save" -> withContext(Dispatchers.IO) {
                val macroObj = req.optJSONObject("macro") ?: req
                macroManager.saveMacro(macroObj)
            }
            "macro_delete" -> withContext(Dispatchers.IO) { macroManager.deleteMacro(req.getString("name")) }
            "macro_run" -> {
                val name = req.getString("name")
                val params = req.optJSONObject("params")
                macroManager.runMacro(name, params)
            }

            // 6. Screen Streaming
            "stream_start" -> {
                val fps = req.optDouble("fps", 2.0)
                val maxWidth = req.optInt("maxWidth", 720)
                val quality = req.optInt("quality", 60)
                onStartStream(fps, maxWidth, quality)
                JSONObject().apply {
                    put("streaming", true)
                    put("fps", fps)
                    put("maxWidth", maxWidth)
                    put("quality", quality)
                }
            }
            "stream_stop" -> {
                onStopStream()
                JSONObject().apply { put("streaming", false) }
            }

            // 7. Notifications
            "notifications_since" -> {
                val ts = req.optLong("ts", 0L)
                JSONObject().apply {
                    put("listenerEnabled", RemoteNotificationListener.isConnected)
                    put("notifications", RemoteNotificationListener.getSince(ts))
                }
            }

            // 8. Clipboard
            "clipboard_get" -> handleClipboardGet()
            "clipboard_set" -> handleClipboardSet(req)

            // 9. Screen Recording
            "screen_record_start" -> withContext(Dispatchers.IO) {
                val path = screenCaptureService.startRecording()
                JSONObject().apply {
                    put("recording", true)
                    put("path", path)
                }
            }
            "screen_record_stop" -> withContext(Dispatchers.IO) {
                val res = screenCaptureService.stopRecording()
                JSONObject().apply {
                    put("recording", false)
                    put("path", res.path)
                    put("size", res.size)
                }
            }

            // 10. Watchdog
            "watchdog_get" -> JSONObject().apply {
                put("timeoutSec", AppState.getWatchdogTimeoutSec(context))
            }
            "watchdog_set" -> {
                val sec = req.getInt("timeoutSec")
                AppState.setWatchdogTimeoutSec(context, sec)
                JSONObject().apply {
                    put("timeoutSec", AppState.getWatchdogTimeoutSec(context))
                }
            }

            // 11. On-Device OCR
            "ocr" -> withContext(Dispatchers.IO) {
                val maxWidth = req.optInt("maxWidth", 1080)
                ocrManager.runOcr(maxWidth)
            }
            "tap_ocr_text" -> withContext(Dispatchers.IO) {
                val svc = requireAccessibility()
                ocrManager.tapOcrText(req.getString("text"), svc)
            }

            // 12. Approval Gate
            "request_approval" -> {
                if (approvedByHuman) {
                    throw IllegalArgumentException("Nested request_approval is not allowed")
                }
                handleRequestApproval(req)
            }

            else -> throw IllegalArgumentException("Unknown operation: $op")
        }
    }

    private suspend fun handleRequestApproval(req: JSONObject): JSONObject {
        val summary = req.getString("summary")
        val action = req.getJSONObject("action")
        val timeoutSec = req.optInt("timeoutSec", 30)
        val actionOp = action.getString("op")

        val outcome = ApprovalGate.requestHumanApproval(
            context = context,
            summary = summary,
            actionPreview = action.toString(2),
            timeoutSec = timeoutSec
        )

        if (!outcome.approved) {
            return JSONObject().apply {
                put("approved", false)
                put("timedOut", outcome.timedOut)
                put("result", JSONObject())
            }
        }

        val actionTimeout = timeoutForOp(actionOp, action)
        val actionResult = withTimeout(actionTimeout) {
            executeOp(actionOp, action, approvedByHuman = true)
        }
        return JSONObject().apply {
            put("approved", true)
            put("timedOut", false)
            put("result", actionResult)
        }
    }

    private fun handlePing(): JSONObject {
        val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val battery = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val screenOn = pm.isInteractive
        val foregroundApp = InputAccessibilityService.currentForegroundPackage

        return JSONObject().apply {
            put("pong", true)
            put("battery", battery)
            put("screenOn", screenOn)
            put("foregroundApp", foregroundApp)
            put("liveState", AppState.liveState.value.name.lowercase())
            put("streaming", AppState.streamingActive.value)
            put("recording", AppState.recordingActive.value)
        }
    }

    private fun handleScreenshot(): JSONObject {
        if (!screenCaptureService.isReady()) {
            throw IllegalStateException("MediaProjection permission not granted")
        }
        val payload = screenCaptureService.capture()
        return JSONObject().apply {
            put(payload.formatKey, payload.base64)
            put("width", payload.width)
            put("height", payload.height)
        }
    }

    private fun requireAccessibility(): InputAccessibilityService {
        return InputAccessibilityService.instance
            ?: throw IllegalStateException(
                "InputAccessibilityService is not enabled. Enable 'Instinct Remote Input' in Android Accessibility settings."
            )
    }

    private fun handleDumpUi(): JSONObject {
        return requireAccessibility().dumpUiTree()
    }

    private suspend fun handleTapText(req: JSONObject): JSONObject {
        return requireAccessibility().tapText(req.getString("text")).getOrThrow()
    }

    private fun handleSetTextByLabel(req: JSONObject): JSONObject {
        requireAccessibility().setTextByLabel(req.getString("label"), req.getString("value")).getOrThrow()
        return JSONObject()
    }

    private fun handleAudioRecord(req: JSONObject): JSONObject {
        val seconds = req.optDouble("seconds", 5.0)
        val clip = audioHelper.recordClip(seconds)
        return JSONObject().apply {
            put("audio", clip.base64)
            put("format", "wav")
            put("seconds", clip.seconds)
            put("bytes", clip.bytes)
        }
    }

    private fun handleAudioPlay(req: JSONObject): JSONObject {
        val format = req.optString("format", "wav").lowercase()
        if (format != "wav") {
            throw IllegalArgumentException("Only 'wav' format is supported for audio_play")
        }
        audioHelper.playWav(req.getString("base64"))
        return JSONObject().apply { put("played", true) }
    }

    private suspend fun handleClipboardGet(): JSONObject = withContext(Dispatchers.Main) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() ?: ""
        JSONObject().apply { put("text", text) }
    }

    private suspend fun handleClipboardSet(req: JSONObject): JSONObject = withContext(Dispatchers.Main) {
        val text = req.getString("text")
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("InstinctRemote", text))
        JSONObject().apply { put("length", text.length) }
    }

    private suspend fun handleTap(req: JSONObject): JSONObject {
        val svc = requireAccessibility()
        svc.performTap(req.getInt("x"), req.getInt("y")).getOrThrow()
        return JSONObject()
    }

    private suspend fun handleSwipe(req: JSONObject): JSONObject {
        val svc = requireAccessibility()
        svc.performSwipe(
            req.getInt("x1"),
            req.getInt("y1"),
            req.getInt("x2"),
            req.getInt("y2"),
            req.optInt("ms", 300)
        ).getOrThrow()
        return JSONObject()
    }

    private fun handleText(req: JSONObject): JSONObject {
        requireAccessibility().setFocusedText(req.getString("s")).getOrThrow()
        return JSONObject()
    }

    private fun handleKey(req: JSONObject): JSONObject {
        requireAccessibility().performKey(req.getString("name")).getOrThrow()
        return JSONObject()
    }

    private fun handleLaunch(req: JSONObject): JSONObject {
        val pkg = req.getString("package").trim()
        if (pkg.isEmpty()) throw IllegalArgumentException("Empty package name")
        val launchIntent = context.packageManager.getLaunchIntentForPackage(pkg)
            ?: throw IllegalArgumentException("Package not launchable or not found: $pkg")
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
        return JSONObject()
    }

    private fun handleApps(): JSONObject {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val activities = pm.queryIntentActivities(intent, 0)
        val seen = HashSet<String>()
        val list = mutableListOf<Pair<String, String>>()

        for (ri in activities) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (seen.add(pkg)) {
                val label = ri.loadLabel(pm)?.toString() ?: pkg
                list.add(label to pkg)
            }
        }
        list.sortBy { it.first.lowercase() }

        val arr = JSONArray()
        for ((label, pkg) in list) {
            arr.put(JSONObject().apply {
                put("label", label)
                put("package", pkg)
            })
        }
        return JSONObject().apply { put("apps", arr) }
    }

    private fun resolveSdcardFile(rawPath: String): File {
        val trimmed = rawPath.trim()
        val extDir = context.getExternalFilesDir(null)?.canonicalPath
        val allowedPrefix = trimmed.startsWith("/sdcard/") ||
            trimmed == "/sdcard" ||
            trimmed.startsWith("/storage/emulated/0/") ||
            (extDir != null && trimmed.startsWith(extDir))
        if (!allowedPrefix) {
            throw SecurityException("Path must be an absolute path under /sdcard or app external files dir")
        }
        val file = File(trimmed)
        val canonical = file.canonicalPath
        val sdcardCanonical = File("/sdcard").canonicalPath
        val emulatedCanonical = File("/storage/emulated/0").canonicalPath
        val valid = canonical.startsWith("$sdcardCanonical/") ||
            canonical.startsWith("$emulatedCanonical/") ||
            canonical.startsWith("/sdcard/") ||
            (extDir != null && canonical.startsWith("$extDir/"))
        if (!valid) {
            throw SecurityException("Resolved path escapes allowed storage: $canonical")
        }
        return File(canonical)
    }

    private fun handleFilePull(req: JSONObject): JSONObject {
        val file = resolveSdcardFile(req.getString("path"))
        if (!file.exists() || !file.isFile) {
            throw IllegalArgumentException("File does not exist: ${file.path}")
        }
        val len = file.length()
        if (len > MAX_PULL_BYTES) {
            throw IllegalArgumentException("File exceeds 8 MB cap ($len bytes)")
        }
        val bytes = file.readBytes()
        val encoded = Base64.encodeToString(bytes, Base64.NO_WRAP)
        return JSONObject().apply {
            put("name", file.name)
            put("base64", encoded)
        }
    }

    private fun handleFilePush(req: JSONObject): JSONObject {
        val file = resolveSdcardFile(req.getString("path"))
        val b64 = req.getString("base64")
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        file.parentFile?.let { parent ->
            if (!parent.exists()) parent.mkdirs()
        }
        file.writeBytes(bytes)
        return JSONObject().apply {
            put("bytes", bytes.size)
            put("path", file.path)
        }
    }

    private fun handleShell(req: JSONObject): JSONObject {
        val cmd = req.getString("cmd")
        val lower = cmd.lowercase()
        for (blocked in SHELL_BLOCKLIST) {
            if (lower.contains(blocked)) {
                throw SecurityException("Command rejected by blocklist: contains '$blocked'")
            }
        }

        val process = Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
        val stdoutBuilder = StringBuilder()
        val stderrBuilder = StringBuilder()

        val outThread = Thread {
            process.inputStream.bufferedReader().use { reader ->
                stdoutBuilder.append(reader.readText())
            }
        }.apply { start() }

        val errThread = Thread {
            process.errorStream.bufferedReader().use { reader ->
                stderrBuilder.append(reader.readText())
            }
        }.apply { start() }

        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            throw IllegalStateException("Shell command timed out after 30s")
        }

        outThread.join(1000)
        errThread.join(1000)

        return JSONObject().apply {
            put("exitCode", process.exitValue())
            put("stdout", stdoutBuilder.toString())
            put("stderr", stderrBuilder.toString())
        }
    }

    private fun errorResponse(id: String, message: String): String {
        return JSONObject().apply {
            put("id", id)
            put("ok", false)
            put("error", message)
            put("data", JSONObject())
        }.toString()
    }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 10_000L
        private const val SHELL_TIMEOUT_MS = 30_000L
        private const val MAX_PULL_BYTES = 8 * 1024 * 1024L
        private val SHELL_BLOCKLIST = listOf("rm -rf", "mkfs", "dd", "fastboot", "su")
    }
}
