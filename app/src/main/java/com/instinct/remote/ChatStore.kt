package com.instinct.remote

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class ChatMessage(
    val role: String, // "operator" or "me"
    val text: String,
    val ts: Long
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("role", role)
        put("text", text)
        put("ts", ts)
    }
}

/**
 * Local JSON-persisted chat history between the operator and the phone user.
 */
object ChatStore {
    private const val FILE_NAME = "chat_history.json"
    private const val MAX_MESSAGES = 500

    private val lock = Any()
    private val messagesList = mutableListOf<ChatMessage>()
    private var loaded = false

    private val _messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val messages: StateFlow<List<ChatMessage>> = _messages.asStateFlow()

    fun init(context: Context) {
        synchronized(lock) {
            if (loaded) return
            loaded = true
            val file = File(context.filesDir, FILE_NAME)
            if (file.exists()) {
                try {
                    val arr = JSONArray(file.readText())
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        messagesList.add(
                            ChatMessage(
                                role = obj.optString("role", "operator"),
                                text = obj.optString("text", ""),
                                ts = obj.optLong("ts", 0L)
                            )
                        )
                    }
                } catch (_: Throwable) {
                }
            }
            _messages.value = messagesList.toList()
        }
    }

    fun append(context: Context, role: String, text: String, ts: Long = System.currentTimeMillis()): ChatMessage {
        init(context)
        val msg = ChatMessage(role = role, text = text, ts = ts)
        synchronized(lock) {
            messagesList.add(msg)
            while (messagesList.size > MAX_MESSAGES) {
                messagesList.removeAt(0)
            }
            _messages.value = messagesList.toList()
            saveLocked(context)
        }
        return msg
    }

    fun getHistory(context: Context, limit: Int = 50): JSONArray {
        init(context)
        val clamped = limit.coerceIn(1, MAX_MESSAGES)
        val arr = JSONArray()
        synchronized(lock) {
            val slice = if (messagesList.size > clamped) {
                messagesList.subList(messagesList.size - clamped, messagesList.size)
            } else {
                messagesList
            }
            for (m in slice) {
                arr.put(m.toJson())
            }
        }
        return arr
    }

    private fun saveLocked(context: Context) {
        try {
            val arr = JSONArray()
            for (m in messagesList) {
                arr.put(m.toJson())
            }
            File(context.filesDir, FILE_NAME).writeText(arr.toString())
        } catch (_: Throwable) {
        }
    }
}
