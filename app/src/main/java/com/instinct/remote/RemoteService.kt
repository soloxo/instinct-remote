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
import android.os.Build
import android.os.IBinder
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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocketFactory
import kotlin.math.min

/**
 * Foreground service owning the MQTT TLS connection, AES-256-GCM key,
 * ScreenCaptureService, and CommandDispatcher.
 */
class RemoteService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stopping = AtomicBoolean(false)

    private lateinit var deviceId: String
    @Volatile
    private lateinit var crypto: CryptoManager
    private lateinit var screenCapture: ScreenCaptureService
    private lateinit var dispatcher: CommandDispatcher

    private var mqttJob: Job? = null
    @Volatile
    private var mqttClient: MqttClient? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private val reconnectSignal = AtomicBoolean(false)

    override fun onCreate() {
        super.onCreate()
        val (id, secret) = AppState.getOrCreateCredentials(this)
        deviceId = id
        crypto = CryptoManager(secret)
        screenCapture = ScreenCaptureService(this)
        dispatcher = CommandDispatcher(this, screenCapture)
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
        }

        stopping.set(false)
        val (id, secret) = AppState.getOrCreateCredentials(this)
        deviceId = id
        crypto = CryptoManager(secret)

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val projectionData: Intent? = intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
        val hasProjection = resultCode == Activity.RESULT_OK && projectionData != null

        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val fgsType = if (hasProjection) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        AppState.setServiceRunning(true)

        if (hasProjection && projectionData != null) {
            try {
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = mpm.getMediaProjection(resultCode, projectionData)
                if (projection != null) {
                    screenCapture.start(projection)
                }
            } catch (t: Throwable) {
                AppState.logCommand("MediaProjection init failed: ${t.message}")
            }
        } else {
            AppState.logCommand("Started without MediaProjection (screenshot disabled)")
        }

        registerNetworkWatcher()
        startMqttLoop()
        return START_NOT_STICKY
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
            val cmdTopic = "instinct/$deviceId/cmd"
            val resTopic = "instinct/$deviceId/res"

            while (isActive && !stopping.get()) {
                val (host, port) = AppState.getBrokerConfig(this@RemoteService)
                val brokerUri = "ssl://$host:$port"
                try {
                    AppState.setConnectionStatus("connecting ($host:$port)")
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
                            disconnectedFlag.set(true)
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

                    client.connect(opts)
                    client.subscribe(cmdTopic, 1)
                    AppState.setConnectionStatus("connected ($host:$port)")
                    AppState.logCommand("MQTT connected to $host:$port ($cmdTopic)")
                    backoffMs = 1_000L

                    while (isActive && !stopping.get() && !disconnectedFlag.get() && client.isConnected) {
                        delay(500L)
                    }
                } catch (t: Throwable) {
                    AppState.setConnectionStatus("disconnected")
                    AppState.logCommand("MQTT error ($host:$port): ${t.message ?: t.javaClass.simpleName}")
                } finally {
                    closeMqttClientQuietly()
                }

                if (stopping.get() || !isActive) break
                AppState.setConnectionStatus("disconnected")
                reconnectSignal.set(false)

                // Wait for backoff or immediate network recovery signal.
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
            // Reject and log any command that fails to decrypt or authenticate.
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
        AppState.logCommand("STOP requested - shutting down")

        unregisterNetworkWatcher()
        screenCapture.stop()

        // Close MQTT on a fast daemon thread so STOP completes well within 1 second.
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

        mqttJob?.cancel()
        serviceScope.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        shutdownNow()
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Instinct Remote Active")
            .setContentText("Device ID: $deviceId")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setOngoing(true)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "STOP", stopPending)
            .build()
    }

    companion object {
        const val ACTION_START = "com.instinct.remote.ACTION_START"
        const val ACTION_STOP = "com.instinct.remote.ACTION_STOP"
        const val ACTION_RELOAD_CONFIG = "com.instinct.remote.ACTION_RELOAD_CONFIG"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_PROJECTION_DATA = "projection_data"

        private const val CHANNEL_ID = "instinct_remote_channel"
        private const val NOTIFICATION_ID = 1001
        private const val MAX_BACKOFF_MS = 30_000L
    }
}
