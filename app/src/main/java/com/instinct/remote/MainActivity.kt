package com.instinct.remote

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.instinct.remote.databinding.ActivityMainBinding
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var deviceId: String
    private lateinit var secret: String
    private lateinit var selfUpdater: SelfUpdater

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        requestMediaProjectionAndStart()
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionButtons()
        Toast.makeText(
            this,
            if (granted) "Microphone permission granted" else "Microphone permission denied",
            Toast.LENGTH_SHORT
        ).show()
    }

    private val mediaProjectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val intent = Intent(this, RemoteService::class.java).apply {
            action = RemoteService.ACTION_START
            putExtra(RemoteService.EXTRA_RESULT_CODE, result.resultCode)
            if (result.resultCode == Activity.RESULT_OK && result.data != null) {
                putExtra(RemoteService.EXTRA_PROJECTION_DATA, result.data)
            }
        }
        ContextCompat.startForegroundService(this, intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        selfUpdater = SelfUpdater(this)

        val creds = AppState.getOrCreateCredentials(this)
        deviceId = creds.first
        secret = creds.second

        val (brokerHost, brokerPort) = AppState.getBrokerConfig(this)
        binding.etBrokerHost.setText(brokerHost)
        binding.etBrokerPort.setText(brokerPort.toString())

        refreshCredentialsUi()

        binding.btnAccessibilitySettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.btnStorageSettings.setOnClickListener {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        }

        binding.btnOverlaySettings.setOnClickListener {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
        }

        binding.btnNotifListenerSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        binding.btnMicPermission.setOnClickListener {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        binding.btnCheckUpdate.setOnClickListener {
            binding.btnCheckUpdate.isEnabled = false
            lifecycleScope.launch {
                val res = try {
                    selfUpdater.checkForUpdate(force = true)
                } catch (t: Throwable) {
                    SelfUpdater.UpdateCheckResult("Update check error: ${t.message}", false)
                }
                binding.btnCheckUpdate.isEnabled = true
                Toast.makeText(this@MainActivity, res.status, Toast.LENGTH_LONG).show()
            }
        }

        binding.btnSaveBroker.setOnClickListener {
            if (saveBrokerFromUi()) {
                Toast.makeText(this, "Broker saved", Toast.LENGTH_SHORT).show()
                if (AppState.serviceRunning.value) {
                    sendReloadToService()
                }
            }
        }

        binding.btnNewKey.setOnClickListener {
            secret = AppState.regenerateSecret(this)
            refreshCredentialsUi()
            AppState.logCommand("Generated new 32-char shared secret")
            Toast.makeText(this, "New secret generated", Toast.LENGTH_SHORT).show()
            if (AppState.serviceRunning.value) {
                sendReloadToService()
            }
        }

        binding.btnStart.setOnClickListener {
            if (saveBrokerFromUi()) {
                startRemoteFlow()
            }
        }

        binding.btnStop.setOnClickListener {
            val stopIntent = Intent(this, RemoteService::class.java).apply {
                action = RemoteService.ACTION_STOP
            }
            startService(stopIntent)
        }

        observeState()

        // Automatic update check on launch (at most once per 24 hours).
        lifecycleScope.launch {
            try {
                selfUpdater.checkForUpdate(force = false)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityStatus()
        updatePermissionButtons()
    }

    private fun refreshCredentialsUi() {
        binding.tvDeviceId.text = deviceId
        binding.tvSecret.text = secret
        val (host, port) = AppState.getBrokerConfig(this)
        binding.ivQrCode.setImageBitmap(generateQrBitmap(deviceId, secret, host, port))
    }

    private fun saveBrokerFromUi(): Boolean {
        val host = binding.etBrokerHost.text.toString().trim()
        val port = binding.etBrokerPort.text.toString().trim().toIntOrNull()
        if (host.isEmpty()) {
            binding.etBrokerHost.error = "Broker host required"
            return false
        }
        if (port == null || port !in 1..65535) {
            binding.etBrokerPort.error = "Port must be 1-65535"
            return false
        }
        AppState.setBrokerConfig(this, host, port)
        refreshCredentialsUi()
        return true
    }

    private fun sendReloadToService() {
        val intent = Intent(this, RemoteService::class.java).apply {
            action = RemoteService.ACTION_RELOAD_CONFIG
        }
        startService(intent)
    }

    private fun startRemoteFlow() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        requestMediaProjectionAndStart()
    }

    private fun requestMediaProjectionAndStart() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        mediaProjectionLauncher.launch(mpm.createScreenCaptureIntent())
    }

    private fun observeState() {
        lifecycleScope.launch {
            AppState.connectionStatus.collectLatest { status ->
                binding.tvConnectionStatus.text = "Status: $status"
            }
        }
        lifecycleScope.launch {
            AppState.commandLogs.collectLatest { logs ->
                val last20 = logs.takeLast(20).asReversed()
                binding.tvCommandLog.text = if (last20.isEmpty()) {
                    "No commands yet."
                } else {
                    last20.joinToString("\n")
                }
            }
        }
    }

    private fun updateAccessibilityStatus() {
        if (InputAccessibilityService.isEnabled()) {
            binding.tvAccessibilityStatus.text = "Accessibility Service: ENABLED"
            binding.tvAccessibilityStatus.setTextColor(Color.parseColor("#0F9D58"))
        } else {
            binding.tvAccessibilityStatus.text =
                "Accessibility Service: NOT ENABLED (UI tree, gestures, text, keys will fail)"
            binding.tvAccessibilityStatus.setTextColor(Color.parseColor("#C62828"))
        }
    }

    private fun updatePermissionButtons() {
        binding.btnStorageSettings.text =
            if (Environment.isExternalStorageManager()) "Storage: Granted" else "Storage Access"
        binding.btnOverlaySettings.text =
            if (Settings.canDrawOverlays(this)) "Overlay: Granted" else "Overlay Bubble"
        binding.btnNotifListenerSettings.text =
            if (RemoteNotificationListener.isConnected) "Notifs: Enabled" else "Notifications"
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        binding.btnMicPermission.text = if (hasMic) "Mic: Granted" else "Microphone"
    }

    private fun generateQrBitmap(deviceId: String, secret: String, host: String, port: Int): Bitmap {
        val payload = JSONObject().apply {
            put("deviceId", deviceId)
            put("secret", secret)
            put("host", host)
            put("port", port)
        }.toString()
        val size = 512
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) {
            for (y in 0 until size) {
                bmp.setPixel(x, y, if (matrix.get(x, y)) Color.BLACK else Color.WHITE)
            }
        }
        return bmp
    }
}
