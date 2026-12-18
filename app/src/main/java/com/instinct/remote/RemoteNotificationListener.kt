package com.instinct.remote

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject

/**
 * Captures posted notifications into an in-memory 200-entry ring buffer and
 * forwards new notifications live to RemoteService for MQTT event publishing.
 */
class RemoteNotificationListener : NotificationListenerService() {

    data class NotifEntry(
        val packageName: String,
        val appLabel: String,
        val title: String,
        val text: String,
        val postTime: Long
    ) {
        fun toJson(asEvent: Boolean = false): JSONObject = JSONObject().apply {
            if (asEvent) put("event", "notification")
            put("package", packageName)
            put("appLabel", appLabel)
            put("title", title)
            put("text", text)
            put("postTime", postTime)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        isConnected = true
    }

    override fun onListenerDisconnected() {
        isConnected = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        // Ignore our own foreground service notification to avoid noisy loops.
        if (sbn.packageName == packageName) return

        val extras = sbn.notification?.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: ""
        val text = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: ""

        val appLabel = try {
            val ai = packageManager.getApplicationInfo(sbn.packageName, 0)
            packageManager.getApplicationLabel(ai).toString()
        } catch (_: Throwable) {
            sbn.packageName
        }

        val entry = NotifEntry(
            packageName = sbn.packageName,
            appLabel = appLabel,
            title = title,
            text = text,
            postTime = sbn.postTime
        )

        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _recentNotifications.value = buffer.toList()
        }

        liveCallback?.invoke(entry)
    }

    companion object {
        private const val MAX_ENTRIES = 200
        private val lock = Any()
        private val buffer = ArrayDeque<NotifEntry>(MAX_ENTRIES)

        private val _recentNotifications = kotlinx.coroutines.flow.MutableStateFlow<List<NotifEntry>>(emptyList())
        val recentNotifications: kotlinx.coroutines.flow.StateFlow<List<NotifEntry>> = _recentNotifications

        @Volatile
        var isConnected: Boolean = false
            private set

        @Volatile
        var liveCallback: ((NotifEntry) -> Unit)? = null

        fun getSince(ts: Long): JSONArray {
            val arr = JSONArray()
            synchronized(lock) {
                for (entry in buffer) {
                    if (entry.postTime >= ts) {
                        arr.put(entry.toJson(asEvent = false))
                    }
                }
            }
            return arr
        }
    }
}
