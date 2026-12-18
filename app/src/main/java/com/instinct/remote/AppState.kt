package com.instinct.remote

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class LiveState {
    IDLE,
    LISTENING,
    MUTED
}

data class CommandLogEntry(
    val id: String,
    val timestampMs: Long,
    val timeStr: String,
    val op: String,
    val ok: Boolean,
    val durationMs: Long,
    val requestJson: String,
    val responseJson: String,
    val summary: String
)

/**
 * Shared in-memory state for connection status, telemetry, persisted settings,
 * and a structured 200-entry ring buffer of command logs.
 */
object AppState {
    private const val PREFS_NAME = "instinct_remote_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SECRET = "shared_secret"
    private const val KEY_BROKER_HOST = "broker_host"
    private const val KEY_BROKER_PORT = "broker_port"
    private const val KEY_WATCHDOG_SEC = "watchdog_timeout_sec"
    private const val KEY_WAS_LIVE_BEFORE_REBOOT = "was_live_before_reboot"
    private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
    private const val KEY_ALWAYS_APPROVE_OPS = "always_approve_ops"
    private const val KEY_KEEP_SCREEN_ON = "keep_screen_on"
    private const val KEY_BATTERY_GUARD = "battery_guard"
    private const val KEY_THEME_DARK = "theme_dark"
    private const val KEY_LANGUAGE = "language"
    private const val KEY_ALAFEKRA_URL = "alafekra_url"

    private const val MAX_LOG_ENTRIES = 200
    private const val SECRET_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    const val DEFAULT_BROKER_HOST = "broker.hivemq.com"
    const val DEFAULT_BROKER_PORT = 8883
    const val DEFAULT_WATCHDOG_SEC = 600
    const val DEFAULT_ALAFEKRA_URL = "https://whatsapp.com/channel/0029VaAlafekra"
    val DEFAULT_ALWAYS_APPROVE_OPS = setOf("shell", "file_push", "screen_record_start")

    private val logLock = Any()
    private val logBuffer = ArrayDeque<String>(MAX_LOG_ENTRIES)
    private val structuredLogBuffer = ArrayDeque<CommandLogEntry>(MAX_LOG_ENTRIES)
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _connectionStatus = MutableStateFlow("disconnected")
    val connectionStatus: StateFlow<String> = _connectionStatus.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _liveState = MutableStateFlow(LiveState.IDLE)
    val liveState: StateFlow<LiveState> = _liveState.asStateFlow()

    private val _liveStartedAtMs = MutableStateFlow(0L)
    val liveStartedAtMs: StateFlow<Long> = _liveStartedAtMs.asStateFlow()

    private val _streamingActive = MutableStateFlow(false)
    val streamingActive: StateFlow<Boolean> = _streamingActive.asStateFlow()

    private val _recordingActive = MutableStateFlow(false)
    val recordingActive: StateFlow<Boolean> = _recordingActive.asStateFlow()

    private val _reconnectCount = MutableStateFlow(0)
    val reconnectCount: StateFlow<Int> = _reconnectCount.asStateFlow()

    private val _brokerLatencyMs = MutableStateFlow(-1L)
    val brokerLatencyMs: StateFlow<Long> = _brokerLatencyMs.asStateFlow()

    private val _macroRecordingActive = MutableStateFlow(false)
    val macroRecordingActive: StateFlow<Boolean> = _macroRecordingActive.asStateFlow()

    private val _commandLogs = MutableStateFlow<List<String>>(emptyList())
    val commandLogs: StateFlow<List<String>> = _commandLogs.asStateFlow()

    private val _structuredLogs = MutableStateFlow<List<CommandLogEntry>>(emptyList())
    val structuredLogs: StateFlow<List<CommandLogEntry>> = _structuredLogs.asStateFlow()

    val lastActivityMs = AtomicLong(System.currentTimeMillis())

    fun touchActivity() {
        lastActivityMs.set(System.currentTimeMillis())
    }

    fun setConnectionStatus(status: String) {
        _connectionStatus.value = status
    }

    fun setServiceRunning(running: Boolean) {
        _serviceRunning.value = running
    }

    fun setLiveState(state: LiveState, startedAtMs: Long = _liveStartedAtMs.value) {
        _liveState.value = state
        _liveStartedAtMs.value = if (state == LiveState.IDLE) 0L else startedAtMs
    }

    fun setStreamingActive(active: Boolean) {
        _streamingActive.value = active
    }

    fun setRecordingActive(active: Boolean) {
        _recordingActive.value = active
    }

    fun incrementReconnectCount() {
        _reconnectCount.value = _reconnectCount.value + 1
    }

    fun setBrokerLatencyMs(ms: Long) {
        _brokerLatencyMs.value = ms
    }

    fun setMacroRecordingActive(active: Boolean) {
        _macroRecordingActive.value = active
    }

    fun logCommand(entry: String) {
        val now = System.currentTimeMillis()
        val ts = synchronized(timeFormat) { timeFormat.format(Date(now)) }
        val line = "$ts | $entry"
        synchronized(logLock) {
            if (logBuffer.size >= MAX_LOG_ENTRIES) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(line)
            _commandLogs.value = logBuffer.toList()

            if (structuredLogBuffer.size >= MAX_LOG_ENTRIES) {
                structuredLogBuffer.removeFirst()
            }
            structuredLogBuffer.addLast(
                CommandLogEntry(
                    id = "",
                    timestampMs = now,
                    timeStr = ts,
                    op = "system",
                    ok = !entry.startsWith("ERR") && !entry.startsWith("REJECTED") && !entry.startsWith("BLOCKED"),
                    durationMs = 0L,
                    requestJson = "",
                    responseJson = entry,
                    summary = entry
                )
            )
            _structuredLogs.value = structuredLogBuffer.toList()
        }
    }

    fun logStructuredCommand(
        id: String,
        op: String,
        ok: Boolean,
        durationMs: Long,
        requestJson: String,
        responseJson: String,
        summary: String
    ) {
        val now = System.currentTimeMillis()
        val ts = synchronized(timeFormat) { timeFormat.format(Date(now)) }
        val line = "$ts | ${if (ok) "OK" else "ERR"} op=$op (${durationMs}ms) $summary"
        synchronized(logLock) {
            if (logBuffer.size >= MAX_LOG_ENTRIES) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(line)
            _commandLogs.value = logBuffer.toList()

            if (structuredLogBuffer.size >= MAX_LOG_ENTRIES) {
                structuredLogBuffer.removeFirst()
            }
            structuredLogBuffer.addLast(
                CommandLogEntry(
                    id = id,
                    timestampMs = now,
                    timeStr = ts,
                    op = op,
                    ok = ok,
                    durationMs = durationMs,
                    requestJson = requestJson,
                    responseJson = responseJson,
                    summary = summary
                )
            )
            _structuredLogs.value = structuredLogBuffer.toList()
        }
    }

    private fun generateSecret(): String {
        val rng = SecureRandom()
        return buildString(32) {
            repeat(32) {
                append(SECRET_CHARS[rng.nextInt(SECRET_CHARS.length)])
            }
        }
    }

    fun getOrCreateCredentials(context: Context): Pair<String, String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var deviceId = prefs.getString(KEY_DEVICE_ID, null)
        var secret = prefs.getString(KEY_SECRET, null)

        if (deviceId == null || deviceId.length != 16) {
            val bytes = ByteArray(8)
            SecureRandom().nextBytes(bytes)
            deviceId = bytes.joinToString("") { "%02x".format(it) }
            prefs.edit().putString(KEY_DEVICE_ID, deviceId).apply()
        }

        if (secret == null || secret.length != 32) {
            secret = generateSecret()
            prefs.edit().putString(KEY_SECRET, secret).apply()
        }

        return deviceId to secret
    }

    fun regenerateSecret(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val newSecret = generateSecret()
        prefs.edit().putString(KEY_SECRET, newSecret).apply()
        return newSecret
    }

    fun getBrokerConfig(context: Context): Pair<String, Int> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val host = prefs.getString(KEY_BROKER_HOST, DEFAULT_BROKER_HOST)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_BROKER_HOST
        val port = prefs.getInt(KEY_BROKER_PORT, DEFAULT_BROKER_PORT)
            .takeIf { it in 1..65535 }
            ?: DEFAULT_BROKER_PORT
        return host to port
    }

    fun setBrokerConfig(context: Context, host: String, port: Int) {
        val cleanHost = host.trim().ifEmpty { DEFAULT_BROKER_HOST }
        val cleanPort = port.coerceIn(1, 65535)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_BROKER_HOST, cleanHost)
            .putInt(KEY_BROKER_PORT, cleanPort)
            .apply()
    }

    fun getWatchdogTimeoutSec(context: Context): Int {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_WATCHDOG_SEC, DEFAULT_WATCHDOG_SEC).coerceAtLeast(30)
    }

    fun setWatchdogTimeoutSec(context: Context, timeoutSec: Int) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putInt(KEY_WATCHDOG_SEC, timeoutSec.coerceAtLeast(30)).apply()
    }

    fun wasLiveBeforeReboot(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_WAS_LIVE_BEFORE_REBOOT, false)
    }

    fun setWasLiveBeforeReboot(context: Context, value: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putBoolean(KEY_WAS_LIVE_BEFORE_REBOOT, value).apply()
    }

    fun getLastUpdateCheckMs(context: Context): Long {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
    }

    fun setLastUpdateCheckMs(context: Context, ms: Long) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putLong(KEY_LAST_UPDATE_CHECK_MS, ms).apply()
    }

    fun getAlwaysApproveOps(context: Context): Set<String> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getStringSet(KEY_ALWAYS_APPROVE_OPS, null)
            ?.toSet()
            ?: DEFAULT_ALWAYS_APPROVE_OPS
    }

    fun isKeepScreenOn(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_KEEP_SCREEN_ON, false)
    }

    fun setKeepScreenOn(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_KEEP_SCREEN_ON, enabled).apply()
    }

    fun isBatteryGuardEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_BATTERY_GUARD, true)
    }

    fun setBatteryGuardEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_BATTERY_GUARD, enabled).apply()
    }

    fun isDarkTheme(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_THEME_DARK, true)
    }

    fun setDarkTheme(context: Context, dark: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_THEME_DARK, dark).apply()
    }

    fun getLanguage(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LANGUAGE, "en") ?: "en"
    }

    fun setLanguage(context: Context, lang: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_LANGUAGE, lang).apply()
    }

    fun getAlafekraUrl(context: Context): String {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ALAFEKRA_URL, DEFAULT_ALAFEKRA_URL)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_ALAFEKRA_URL
    }

    fun setAlafekraUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ALAFEKRA_URL, url.trim()).apply()
    }
}
