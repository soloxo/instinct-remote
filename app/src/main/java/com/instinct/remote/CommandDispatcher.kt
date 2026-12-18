package com.instinct.remote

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
 * Enforces a 10-second timeout for standard commands and 30-second timeout for shell.
 */
class CommandDispatcher(
    private val context: Context,
    private val screenCaptureService: ScreenCaptureService
) {

    suspend fun dispatch(requestJson: String): String {
        var reqId = ""
        var op = "unknown"
        return try {
            val req = JSONObject(requestJson)
            reqId = req.optString("id", "")
            op = req.optString("op", "")
            if (reqId.isBlank() || op.isBlank()) {
                return errorResponse(reqId, "Missing required 'id' or 'op' field")
            }

            val timeoutMs = if (op == "shell") SHELL_TIMEOUT_MS else DEFAULT_TIMEOUT_MS
            val data = withTimeout(timeoutMs) {
                executeOp(op, req)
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

    private suspend fun executeOp(op: String, req: JSONObject): JSONObject {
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
            else -> throw IllegalArgumentException("Unknown operation: $op")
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

    private suspend fun handleTap(req: JSONObject): JSONObject {
        val svc = requireAccessibility()
        val x = req.getInt("x")
        val y = req.getInt("y")
        svc.performTap(x, y).getOrThrow()
        return JSONObject()
    }

    private suspend fun handleSwipe(req: JSONObject): JSONObject {
        val svc = requireAccessibility()
        val x1 = req.getInt("x1")
        val y1 = req.getInt("y1")
        val x2 = req.getInt("x2")
        val y2 = req.getInt("y2")
        val ms = req.optInt("ms", 300)
        svc.performSwipe(x1, y1, x2, y2, ms).getOrThrow()
        return JSONObject()
    }

    private fun handleText(req: JSONObject): JSONObject {
        val svc = requireAccessibility()
        val text = req.getString("s")
        svc.setFocusedText(text).getOrThrow()
        return JSONObject()
    }

    private fun handleKey(req: JSONObject): JSONObject {
        val svc = requireAccessibility()
        val name = req.getString("name")
        svc.performKey(name).getOrThrow()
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
        if (!trimmed.startsWith("/sdcard/") && trimmed != "/sdcard" &&
            !trimmed.startsWith("/storage/emulated/0/")
        ) {
            throw SecurityException("Path must be an absolute path under /sdcard")
        }
        val file = File(trimmed)
        val canonical = file.canonicalPath
        val sdcardCanonical = File("/sdcard").canonicalPath
        val emulatedCanonical = File("/storage/emulated/0").canonicalPath
        if (!canonical.startsWith("$sdcardCanonical/") &&
            !canonical.startsWith("$emulatedCanonical/") &&
            !canonical.startsWith("/sdcard/")
        ) {
            throw SecurityException("Resolved path escapes /sdcard: $canonical")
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
