package com.instinct.remote

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjectionManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallback
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory
import kotlin.math.min

/**
 * Foreground service owning MQTT TLS, keep-screen-on WakeLock/WifiLock,
 * ScreenCaptureService, AudioManagerHelper, FloatingBubbleManager, MacroManager,
 * Watchdog, and live event publishing (voice_chunk, voice_end, frame, notification,
 * chat_message, chat_voice, clipboard, file_shared).
 */
class RemoteService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopping = AtomicBoolean(false)

    private lateinit var deviceId: String
    @Volatile
    private lateinit var crypto: CryptoManager
    lateinit var screenCapture: ScreenCaptureService
        private set
    lateinit var audioHelper: AudioManagerHelper
        private set
    lateinit var macroManager: MacroManager
        private set
    lateinit var ocrManager: OcrManager
        private set
    private lateinit var bubbleManager: FloatingBubbleManager
    lateinit var dispatcher: CommandDispatcher
        private set

    private var mqttJob: Job? = null
    private var watchdogJob: Job? = null
    @Volatile
    private var mqttClient: MqttClient? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val reconnectSignal = AtomicBoolean(false)
    @Volatile
    private var hasProjectionPermission = false

    // Keep-screen-on locks (held only while keep_screen_on is enabled AND connected)
    private var keepAwakeWakeLock: PowerManager.WakeLock? = null
    private var keepAwakeWifiLock: WifiManager.WifiLock? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        ChatStore.init(this)
        val (id, secret) = AppState.getOrCreateCredentials(this)
        deviceId = id
        crypto = CryptoManager(secret)
        screenCapture = ScreenCaptureService(this)
        audioHelper = AudioManagerHelper(this)
        macroManager = MacroManager(this, screenCapture)
        ocrManager = OcrManager(screenCapture)

        bubbleManager = FloatingBubbleManager(
            context = this,
            onTapToggleLive = {
                if (AppState.liveState.value == LiveState.IDLE) {
                    try {
                        startLiveListening(eventName = "voice_chunk")
                    } catch (t: Throwable) {
                        AppState.logCommand("Live start failed: ${t.message}")
                    }
                } else {
                    stopLiveListening("bubble tap")
                }
            },
            onToggleMute = {
                if (AppState.liveState.value != LiveState.IDLE) {
                    audioHelper.toggleMute { refreshNotificationAndBubble() }
                }
            },
            onStopEverything = {
                shutdownNow()
            }
        )

        dispatcher = CommandDispatcher(
            context = this,
            screenCaptureService = screenCapture,
            audioHelper = audioHelper,
            macroManager = macroManager,
            ocrManager = ocrManager,
            onStartLive = { startLiveListening(eventName = "voice_chunk") },
            onStopLive = { reason -> stopLiveListening(reason) },
            onSetLiveMuted = { muted ->
                audioHelper.setLiveMuted(muted) { refreshNotificationAndBubble() }
            },
            onStartStream = { fps, maxWidth, quality ->
                startScreenStreaming(fps, maxWidth, quality)
            },
            onStopStream = { stopScreenStreaming() },
            onKeepScreenOnChanged = { enabled ->
                updateKeepAwakeLocks(enabled && mqttClient?.isConnected == true)
            }
        )

        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdownNow()
                return START_NOT_STICKY
            }
            ACTION_RELOAD_CONFIG -> {
                reloadConfigAndReconnect()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE_MUTE -> {
                if (AppState.liveState.value != LiveState.IDLE) {
                    audioHelper.toggleMute { refreshNotificationAndBubble() }
                }
                return START_NOT_STICKY
            }
            ACTION_RESTORE_BUBBLE_AFTER_BOOT -> {
                stopping.set(false)
                promoteForeground(includeProjection = false, includeMicrophone = false)
                AppState.setServiceRunning(true)
                AppState.touchActivity()
                AppState.logCommand("Restored idle floating bubble after reboot (live NOT auto-started)")
                bubbleManager.show()
                registerNetworkWatcher()
                attachNotificationListener()
                startMqttLoop()
                startWatchdogLoop()
                return START_NOT_STICKY
            }
        }

        stopping.set(false)
        val (id, secret) = AppState.getOrCreateCredentials(this)
        deviceId = id
        crypto = CryptoManager(secret)

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val projectionData: Intent? = intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
        hasProjectionPermission = resultCode == Activity.RESULT_OK && projectionData != null

        promoteForeground(
            includeProjection = hasProjectionPermission,
            includeMicrophone = audioHelper.hasRecordPermission()
        )

        AppState.setServiceRunning(true)
        AppState.touchActivity()

        if (hasProjectionPermission && projectionData != null) {
            try {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = mpm.getMediaProjection(resultCode, projectionData)
                if (projection != null) {
                    screenCapture.start(projection)
                }
            } catch (t: Throwable) {
                hasProjectionPermission = false
                AppState.logCommand("MediaProjection init failed: ${t.message}")
            }
        } else {
            AppState.logCommand("Started without MediaProjection (screenshot/stream/record disabled)")
        }

        bubbleManager.show()
        registerNetworkWatcher()
        attachNotificationListener()
        startMqttLoop()
        startWatchdogLoop()
        return START_NOT_STICKY
    }

    // -------------------------------------------------------------------------
    // Public helpers for MainActivity (Chat, Hold-to-Talk, Quick Actions, Retry)
    // -------------------------------------------------------------------------

    fun sendUserChatMessage(text: String) {
        val msg = ChatStore.append(this, "me", text)
        serviceScope.launch {
            publishEncryptedEvent(JSONObject().apply {
                put("event", "chat_message")
                put("text", msg.text)
                put("ts", msg.ts)
            })
        }
    }

    fun startChatVoiceHold() {
        startLiveListening(eventName = "chat_voice")
    }

    fun stopChatVoiceHold() {
        stopLiveListening("chat voice released")
    }

    fun publishCustomEvent(eventObj: JSONObject) {
        serviceScope.launch {
            publishEncryptedEvent(eventObj)
        }
    }

    fun retryLocalCommand(requestJson: String) {
        serviceScope.launch {
            val responseJson = dispatcher.dispatch(requestJson)
            val client = mqttClient
            if (client != null && client.isConnected) {
                try {
                    val encrypted = crypto.encrypt(responseJson.toByteArray(Charsets.UTF_8))
                    client.publish("instinct/$deviceId/res", MqttMessage(encrypted.toByteArray(Charsets.UTF_8)).apply {
                        qos = 1
                        isRetained = false
                    })
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun updateKeepAwakeFromSettings(enabled: Boolean) {
        updateKeepAwakeLocks(enabled && mqttClient?.isConnected == true)
    }

    // -------------------------------------------------------------------------
    // Live Listening, Streaming, Notifications, Watchdog
    // -------------------------------------------------------------------------

    private fun promoteForeground(includeProjection: Boolean, includeMicrophone: Boolean) {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var fgsType = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (includeProjection) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            }
            if (includeMicrophone && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                fgsType = fgsType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            try {
                startForeground(NOTIFICATION_ID, notification, fgsType)
            } catch (_: SecurityException) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startLiveListening(eventName: String) {
        if (!audioHelper.hasRecordPermission()) {
            throw SecurityException("RECORD_AUDIO permission not granted")
        }
        promoteForeground(includeProjection = hasProjectionPermission && screenCapture.isReady(), includeMicrophone = true)
        audioHelper.startLive(
            onChunk = { seq, b64, sec, bytes ->
                val evt = JSONObject().apply {
                    put("event", eventName)
                    put("seq", seq)
                    put("audio", b64)
                    put("format", "wav")
                    put("seconds", sec)
                    put("bytes", bytes)
                }
                publishEncryptedEvent(evt)
            },
            onEnd = { chunks, totalSec ->
                val evt = JSONObject().apply {
                    put("event", "voice_end")
                    put("chunks", chunks)
                    put("seconds", totalSec)
                }
                publishEncryptedEvent(evt)
            },
            onStateChanged = {
                refreshNotificationAndBubble()
            }
        )
    }

    private fun stopLiveListening(reason: String) {
        audioHelper.stopLive(reason) {
            refreshNotificationAndBubble()
        }
    }

    private fun startScreenStreaming(fps: Double, maxWidth: Int, quality: Int) {
        screenCapture.startStream(fps, maxWidth, quality) { seq, jpegB64, w, h ->
            val evt = JSONObject().apply {
                put("event", "frame")
                put("seq", seq)
                put("jpeg", jpegB64)
                put("w", w)
                put("h", h)
            }
            publishEncryptedEvent(evt)
        }
        refreshNotificationAndBubble()
    }

    private fun stopScreenStreaming() {
        screenCapture.stopStream()
        refreshNotificationAndBubble()
    }

    private fun attachNotificationListener() {
        RemoteNotificationListener.liveCallback = { entry ->
            if (!stopping.get()) {
                serviceScope.launch {
                    publishEncryptedEvent(entry.toJson(asEvent = true))
                }
            }
        }
    }

    private fun publishEncryptedEvent(eventObj: JSONObject) {
        val client = mqttClient ?: return
        if (!client.isConnected || stopping.get()) return
        try {
            val encrypted = crypto.encrypt(eventObj.toString().toByteArray(Charsets.UTF_8))
            val msg = MqttMessage(encrypted.toByteArray(Charsets.UTF_8)).apply {
                qos = 1
                isRetained = false
            }
            client.publish("instinct/$deviceId/res", msg)
        } catch (_: Throwable) {
        }
    }

    private fun startWatchdogLoop() {
        if (watchdogJob?.isActive == true) return
        watchdogJob = serviceScope.launch {
            while (isActive && !stopping.get()) {
                delay(15_000L)
                val timeoutMs = AppState.getWatchdogTimeoutSec(this@RemoteService) * 1000L
                val idleMs = System.currentTimeMillis() - AppState.lastActivityMs.get()
                val anyMediaActive = AppState.liveState.value != LiveState.IDLE ||
                    AppState.streamingActive.value ||
                    AppState.recordingActive.value ||
                    screenCapture.isReady()

                if (anyMediaActive && idleMs >= timeoutMs) {
                    val reason = "Watchdog inactivity timeout (${timeoutMs / 1000}s with no command or heartbeat)"
                    AppState.logCommand("WATCHDOG: $reason — stopping live/stream/record and releasing mic & projection")
                    stopLiveListening(reason)
                    screenCapture.stopStream()
                    screenCapture.stopRecordingQuietly()
                    screenCapture.stop()
                    hasProjectionPermission = false
                    refreshNotificationAndBubble()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun updateKeepAwakeLocks(hold: Boolean) {
        if (hold) {
            if (keepAwakeWakeLock?.isHeld != true) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                keepAwakeWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "InstinctRemote:KeepAwake").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
            if (keepAwakeWifiLock?.isHeld != true) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                keepAwakeWifiLock = wm.createWifiLock(mode, "InstinctRemote:WifiLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } else {
            try {
                if (keepAwakeWakeLock?.isHeld == true) keepAwakeWakeLock?.release()
            } catch (_: Throwable) {
            }
            keepAwakeWakeLock = null
            try {
                if (keepAwakeWifiLock?.isHeld == true) keepAwakeWifiLock?.release()
            } catch (_: Throwable) {
            }
            keepAwakeWifiLock = null
        }
    }

    private fun reloadConfigAndReconnect() {
        if (!AppState.serviceRunning.value || stopping.get()) return
        val (id, secret) = AppState.getOrCreateCredentials(this)
        deviceId = id
        crypto = CryptoManager(secret)
        val (host, port) = AppState.getBrokerConfig(this)
        AppState.logCommand("Reloading config & reconnecting to $host:$port")
        AppState.setConnectionStatus("reconnecting")

        mqttJob?.cancel()
        mqttJob = null
        serviceScope.launch {
            closeMqttClientQuietly()
            if (!stopping.get()) {
                startMqttLoop()
            }
        }
    }

    private fun startMqttLoop() {
        if (mqttJob?.isActive == true) return
        mqttJob = serviceScope.launch {
            var backoffMs = 1_000L
            var hasConnectedOnce = false
            val cmdTopic = "instinct/$deviceId/cmd"
            val resTopic = "instinct/$deviceId/res"

            while (isActive && !stopping.get()) {
                val (host, port) = AppState.getBrokerConfig(this@RemoteService)
                val brokerUri = "ssl://$host:$port"
                try {
                    AppState.setConnectionStatus("connecting")
                    val clientId = "ir-${UUID.randomUUID().toString().replace("-", "").take(12)}"
                    val client = MqttClient(brokerUri, clientId, MemoryPersistence())
                    mqttClient = client

                    val opts = MqttConnectOptions().apply {
                        isCleanSession = true
                        mqttVersion = MqttConnectOptions.MQTT_VERSION_3_1_1
                        connectionTimeout = 10
                        keepAliveInterval = 30
                        isAutomaticReconnect = false
                        socketFactory = SSLSocketFactory.getDefault()
                    }

                    val disconnectedFlag = AtomicBoolean(false)
                    client.setCallback(object : MqttCallback {
                        override fun connectionLost(cause: Throwable?) {
                            AppState.setConnectionStatus("disconnected")
                            updateKeepAwakeLocks(false)
                            disconnectedFlag.set(true)
                            AppState.logCommand("MQTT connection lost: ${cause?.message ?: "network"}")
                        }

                        override fun messageArrived(topic: String?, message: MqttMessage?) {
                            val payloadBytes = message?.payload ?: return
                            val rawPayload = String(payloadBytes, Charsets.UTF_8)
                            serviceScope.launch {
                                handleIncomingMessage(client, resTopic, rawPayload)
                            }
                        }

                        override fun deliveryComplete(token: IMqttDeliveryToken?) {}
                    })

                    val t0 = System.currentTimeMillis()
                    client.connect(opts)
                    client.subscribe(cmdTopic, 1)
                    val latency = System.currentTimeMillis() - t0
                    AppState.setBrokerLatencyMs(latency)
                    AppState.setConnectionStatus("connected")
                    if (hasConnectedOnce) {
                        AppState.incrementReconnectCount()
                        AppState.logCommand("MQTT reconnected (#${AppState.reconnectCount.value}) to $host:$port (${latency}ms)")
                    } else {
                        hasConnectedOnce = true
                        AppState.logCommand("MQTT connected to $host:$port (${latency}ms)")
                    }
                    updateKeepAwakeLocks(AppState.isKeepScreenOn(this@RemoteService))
                    backoffMs = 1_000L

                    while (isActive && !stopping.get() && !disconnectedFlag.get() && client.isConnected) {
                        delay(500L)
                    }
                } catch (t: Throwable) {
                    AppState.setConnectionStatus("disconnected")
                    updateKeepAwakeLocks(false)
                    AppState.logCommand("MQTT error ($host:$port): ${t.message ?: t.javaClass.simpleName}")
                } finally {
                    closeMqttClientQuietly()
                }

                if (stopping.get() || !isActive) break
                AppState.setConnectionStatus("disconnected")
                reconnectSignal.set(false)

                var waited = 0L
                while (waited < backoffMs && !stopping.get() && !reconnectSignal.get()) {
                    delay(250L)
                    waited += 250L
                }
                backoffMs = min(backoffMs * 2, MAX_BACKOFF_MS)
            }
        }
    }

    private suspend fun handleIncomingMessage(
        client: MqttClient,
        resTopic: String,
        rawPayload: String
    ) {
        val currentCrypto = crypto
        val decryptedJson = try {
            String(currentCrypto.decrypt(rawPayload), Charsets.UTF_8)
        } catch (t: Throwable) {
            AppState.logCommand("REJECTED unauthenticated/invalid payload: ${t.javaClass.simpleName}")
            return
        }

        val responseJson = dispatcher.dispatch(decryptedJson)
        try {
            val encryptedResponse = currentCrypto.encrypt(responseJson.toByteArray(Charsets.UTF_8))
            val msg = MqttMessage(encryptedResponse.toByteArray(Charsets.UTF_8)).apply {
                qos = 1
                isRetained = false
            }
            if (client.isConnected) {
                client.publish(resTopic, msg)
            }
        } catch (t: Throwable) {
            AppState.logCommand("Publish failed: ${t.message}")
        }
    }

    private fun registerNetworkWatcher() {
        if (networkCallback != null) return
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                reconnectSignal.set(true)
            }
        }
        networkCallback = cb
        try {
            cm.registerNetworkCallback(req, cb)
        } catch (_: Throwable) {
        }
    }

    private fun unregisterNetworkWatcher() {
        val cb = networkCallback ?: return
        networkCallback = null
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(cb)
        } catch (_: Throwable) {
        }
    }

    private fun closeMqttClientQuietly() {
        val client = mqttClient ?: return
        mqttClient = null
        try {
            if (client.isConnected) {
                client.disconnectForcibly(0, 200)
            }
        } catch (_: Throwable) {
        }
        try {
            client.close(true)
        } catch (_: Throwable) {
        }
    }

    private fun shutdownNow() {
        if (!stopping.compareAndSet(false, true)) return
        AppState.setConnectionStatus("disconnected")
        AppState.setServiceRunning(false)
        AppState.logCommand("STOP requested - shutting down everything")

        RemoteNotificationListener.liveCallback = null
        unregisterNetworkWatcher()
        updateKeepAwakeLocks(false)
        audioHelper.stopLive("STOP requested") {}
        screenCapture.stop()
        bubbleManager.hide()

        val client = mqttClient
        mqttClient = null
        if (client != null) {
            Thread {
                try {
                    if (client.isConnected) {
                        client.disconnectForcibly(0, 200)
                    }
                    client.close(true)
                } catch (_: Throwable) {
                }
            }.start()
        }

        watchdogJob?.cancel()
        mqttJob?.cancel()
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shutdownNow()
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Instinct Remote Service",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent notification while Instinct Remote is active"
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(channel)
    }

    private fun refreshNotificationAndBubble() {
        bubbleManager.refresh()
        if (AppState.serviceRunning.value && !stopping.get()) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, RemoteService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val liveState = AppState.liveState.value
        val streaming = AppState.streamingActive.value
        val statusParts = mutableListOf<String>()
        if (liveState == LiveState.LISTENING) statusParts.add("LIVE MIC")
        if (liveState == LiveState.MUTED) statusParts.add("MIC MUTED")
        if (streaming) statusParts.add("STREAMING")
        if (AppState.recordingActive.value) statusParts.add("RECORDING")
        val contentText = if (statusParts.isEmpty()) {
            "Device ID: $deviceId"
        } else {
            "${statusParts.joinToString(" • ")} | ID: $deviceId"
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Instinct Remote Active")
            .setContentText(contentText)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(openPending)

        if (liveState != LiveState.IDLE || streaming) {
            val muteIntent = Intent(this, RemoteService::class.java).apply {
                action = ACTION_TOGGLE_MUTE
            }
            val mutePending = PendingIntent.getService(
                this,
                2,
                muteIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val muteLabel = if (liveState == LiveState.MUTED) "UNMUTE" else "MUTE"
            builder.addAction(android.R.drawable.ic_lock_silent_mode, muteLabel, mutePending)
        }

        builder.addAction(android.R.drawable.ic_menu_close_clear_cancel, "STOP", stopPending)
        return builder.build()
    }

    companion object {
        @Volatile
        var activeInstance: RemoteService? = null
            private set

        const val ACTION_START = "com.instinct.remote.ACTION_START"
        const val ACTION_STOP = "com.instinct.remote.ACTION_STOP"
        const val ACTION_RELOAD_CONFIG = "com.instinct.remote.ACTION_RELOAD_CONFIG"
        const val ACTION_TOGGLE_MUTE = "com.instinct.remote.ACTION_TOGGLE_MUTE"
        const val ACTION_RESTORE_BUBBLE_AFTER_BOOT = "com.instinct.remote.ACTION_RESTORE_BUBBLE_AFTER_BOOT"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"

        private const val CHANNEL_ID = "instinct_remote_channel"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_BACKOFF_MS = 30_000L
    }
}
