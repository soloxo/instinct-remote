package com.instinct.remote

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shared in-memory state for connection status, credential/broker persistence,
 * and a 200-entry ring buffer of timestamped command logs.
 */
object AppState {
    private const val PREFS_NAME = "instinct_remote_prefs"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_SECRET = "shared_secret"
    private const val KEY_BROKER_HOST = "broker_host"
    private const val KEY_BROKER_PORT = "broker_port"
    private const val MAX_LOG_ENTRIES = 200
    private const val SECRET_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    const val DEFAULT_BROKER_HOST = "broker.hivemq.com"
    const val DEFAULT_BROKER_PORT = 8883

    private val logLock = Any()
    private val logBuffer = ArrayDeque<String>(MAX_LOG_ENTRIES)
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private val _connectionStatus = MutableStateFlow("disconnected")
    val connectionStatus: StateFlow<String> = _connectionStatus.asStateFlow()

    private val _serviceRunning = MutableStateFlow(false)
    val serviceRunning: StateFlow<Boolean> = _serviceRunning.asStateFlow()

    private val _commandLogs = MutableStateFlow<List<String>>(emptyList())
    val commandLogs: StateFlow<List<String>> = _commandLogs.asStateFlow()

    fun setConnectionStatus(status: String) {
        _connectionStatus.value = status
    }

    fun setServiceRunning(running: Boolean) {
        _serviceRunning.value = running
    }

    fun logCommand(entry: String) {
        val ts = synchronized(timeFormat) { timeFormat.format(Date()) }
        val line = "$ts | $entry"
        synchronized(logLock) {
            if (logBuffer.size >= MAX_LOG_ENTRIES) {
                logBuffer.removeFirst()
            }
            logBuffer.addLast(line)
            _commandLogs.value = logBuffer.toList()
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
}
