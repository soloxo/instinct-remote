package com.instinct.remote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.instinct.remote.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var deviceId: String
    private lateinit var secret: String
    private lateinit var selfUpdater: SelfUpdater
    private lateinit var localMacroManager: MacroManager

    private lateinit var chatAdapter: ChatAdapter
    private lateinit var macroAdapter: MacroAdapter
    private lateinit var logAdapter: CommandLogAdapter
    private lateinit var notifAdapter: NotificationListAdapter
    private lateinit var approvalAdapter: ApprovalInboxAdapter

    private var logFilterMode = 0 // 0=all, 1=ok, 2=fail
    private val uiHandler = Handler(Looper.getMainLooper())
    private var voiceHoldStartMs = 0L
    private var voiceHolding = false

    private val statusTickRunnable = object : Runnable {
        override fun run() {
            refreshStatusCard()
            if (voiceHolding) {
                val secs = ((System.currentTimeMillis() - voiceHoldStartMs) / 1000L).coerceAtLeast(0L)
                binding.tvChatVoiceIndicator.text = "${getString(R.string.recording_voice)} ${secs}s"
            }
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        requestMediaProjectionAndStart()
    }

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        Toast.makeText(
            this,
            if (granted) "Microphone granted" else "Microphone denied",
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

    // File Picker -> copies selected document to external files dir & notifies operator so file_pull works
    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val name = queryDisplayName(uri) ?: "shared_${System.currentTimeMillis()}.bin"
                val outDir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: getExternalFilesDir(null)
                val outFile = File(outDir, name)
                contentResolver.openInputStream(uri)?.use { input ->
                    outFile.outputStream().use { output -> input.copyTo(output) }
                }
                val svc = RemoteService.activeInstance
                svc?.publishCustomEvent(JSONObject().apply {
                    put("event", "file_shared")
                    put("name", outFile.name)
                    put("path", outFile.absolutePath)
                    put("size", outFile.length())
                })
                AppState.logCommand("Shared file with operator: ${outFile.absolutePath} (${outFile.length()} B)")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "File ready for operator: ${outFile.name}", Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "File share failed: ${t.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Apply saved theme (dark by default) and language before inflating views
        AppCompatDelegate.setDefaultNightMode(
            if (AppState.isDarkTheme(this)) AppCompatDelegate.MODE_NIGHT_YES
            else AppCompatDelegate.MODE_NIGHT_NO
        )
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ChatStore.init(this)
        selfUpdater = SelfUpdater(this)
        localMacroManager = MacroManager(this, ScreenCaptureService(this))

        val creds = AppState.getOrCreateCredentials(this)
        deviceId = creds.first
        secret = creds.second

        setupTopBar()
        setupBottomNav()
        setupHomeTab()
        setupChatTab()
        setupMacrosTab()
        setupLogTab()
        observeState()

        lifecycleScope.launch {
            try {
                selfUpdater.checkForUpdate(force = false)
            } catch (_: Throwable) {
            }
        }
    }

    override fun onResume() {
        super.onResume()
        updateAccessibilityBanner()
        refreshStatusCard()
        reloadMacrosList()
        uiHandler.post(statusTickRunnable)
    }

    override fun onPause() {
        uiHandler.removeCallbacks(statusTickRunnable)
        super.onPause()
    }

    // -------------------------------------------------------------------------
    // Top Bar & Bottom Navigation
    // -------------------------------------------------------------------------

    private fun setupTopBar() {
        binding.btnSettings.setOnClickListener { showSettingsSheet() }

        binding.btnStartStop.setOnClickListener {
            if (AppState.serviceRunning.value) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.stop_service)
                    .setMessage(R.string.confirm_stop_service)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.stop_service) { _, _ ->
                        val stopIntent = Intent(this, RemoteService::class.java).apply {
                            action = RemoteService.ACTION_STOP
                        }
                        startService(stopIntent)
                    }
                    .show()
            } else {
                startRemoteFlow()
            }
        }
    }

    private fun setupBottomNav() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            binding.tabHome.visibility = if (item.itemId == R.id.nav_home) View.VISIBLE else View.GONE
            binding.tabChat.visibility = if (item.itemId == R.id.nav_chat) View.VISIBLE else View.GONE
            binding.tabMacros.visibility = if (item.itemId == R.id.nav_macros) View.VISIBLE else View.GONE
            binding.tabLog.visibility = if (item.itemId == R.id.nav_log) View.VISIBLE else View.GONE
            if (item.itemId == R.id.nav_macros) reloadMacrosList()
            true
        }
    }

    // -------------------------------------------------------------------------
    // Tab 1: Home (Status Card, Quick Actions, Approval Inbox, Notifications)
    // -------------------------------------------------------------------------

    private fun setupHomeTab() {
        binding.btnEnableAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }

        binding.cardStatus.setOnClickListener {
            refreshStatusCard()
            Toast.makeText(this, "Status refreshed", Toast.LENGTH_SHORT).show()
        }

        // Quick Actions
        binding.qaScreenshot.setOnClickListener {
            val svc = RemoteService.activeInstance
            if (svc == null || !svc.screenCapture.isReady()) {
                Toast.makeText(this, "Start service & grant Screen Capture first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val shot = svc.screenCapture.capture()
                    AppState.logCommand("Quick screenshot captured (${shot.width}x${shot.height})")
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Screenshot: ${shot.width}x${shot.height} (${shot.formatKey})", Toast.LENGTH_SHORT).show()
                    }
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Screenshot failed: ${t.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        binding.qaRecordAudio.setOnClickListener {
            val helper = RemoteService.activeInstance?.audioHelper ?: AudioManagerHelper(this)
            if (!helper.hasRecordPermission()) {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return@setOnClickListener
            }
            Toast.makeText(this, "Recording 10s audio…", Toast.LENGTH_SHORT).show()
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val clip = helper.recordClip(10.0)
                    RemoteService.activeInstance?.publishCustomEvent(JSONObject().apply {
                        put("event", "audio_clip")
                        put("audio", clip.base64)
                        put("format", "wav")
                        put("seconds", clip.seconds)
                        put("bytes", clip.bytes)
                    })
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Recorded 10s (${clip.bytes} B)", Toast.LENGTH_SHORT).show()
                    }
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "Audio record failed: ${t.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        binding.qaReadScreen.setOnClickListener {
            val svc = RemoteService.activeInstance
            if (svc == null || !svc.screenCapture.isReady()) {
                Toast.makeText(this, "Start service & grant Screen Capture first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val res = svc.ocrManager.runOcr(1080)
                    val txt = res.optString("text", "").ifBlank { "(No text detected)" }
                    withContext(Dispatchers.Main) {
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle(R.string.qa_read_screen)
                            .setMessage(txt)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                } catch (t: Throwable) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "OCR failed: ${t.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        binding.qaOpenWhatsapp.setOnClickListener {
            val intent = packageManager.getLaunchIntentForPackage("com.whatsapp")
            if (intent != null) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            } else {
                Toast.makeText(this, "WhatsApp is not installed", Toast.LENGTH_SHORT).show()
            }
        }

        binding.qaOpenAlafekra.setOnClickListener {
            val url = AppState.getAlafekraUrl(this)
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            } catch (t: Throwable) {
                Toast.makeText(this, "Cannot open URL: ${t.message}", Toast.LENGTH_SHORT).show()
            }
        }

        binding.qaCopyClipboard.setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
            if (text.isEmpty()) {
                Toast.makeText(this, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            RemoteService.activeInstance?.publishCustomEvent(JSONObject().apply {
                put("event", "clipboard")
                put("text", text)
                put("ts", System.currentTimeMillis())
            })
            AppState.logCommand("Sent clipboard to operator (${text.length} chars)")
            Toast.makeText(this, "Sent clipboard to operator", Toast.LENGTH_SHORT).show()
        }

        binding.qaSendFile.setOnClickListener {
            filePickerLauncher.launch(arrayOf("*/*"))
        }

        // Approval Inbox RecyclerView
        approvalAdapter = ApprovalInboxAdapter { token, approved ->
            ApprovalGate.resolveFromUi(token, approved)
        }
        binding.rvApprovals.layoutManager = LinearLayoutManager(this)
        binding.rvApprovals.adapter = approvalAdapter

        // Recent Notifications RecyclerView
        notifAdapter = NotificationListAdapter { pkg ->
            val launch = packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
            } else {
                Toast.makeText(this, "Cannot launch $pkg", Toast.LENGTH_SHORT).show()
            }
        }
        binding.rvNotifications.layoutManager = LinearLayoutManager(this)
        binding.rvNotifications.adapter = notifAdapter
    }

    private fun refreshStatusCard() {
        val status = AppState.connectionStatus.value
        val (host, port) = AppState.getBrokerConfig(this)
        val dotColor = when {
            status.startsWith("connected") -> R.color.status_ok
            status.startsWith("connect") || status.startsWith("reconnect") -> R.color.status_warn
            else -> R.color.status_err
        }
        (binding.viewStatusDot.background as? GradientDrawable)?.setColor(ContextCompat.getColor(this, dotColor))

        val statusLabel = when {
            status.startsWith("connected") -> getString(R.string.status_connected)
            status.startsWith("connect") || status.startsWith("reconnect") -> getString(R.string.status_connecting)
            else -> getString(R.string.status_disconnected)
        }
        binding.tvStatusBroker.text = "$statusLabel • $host:$port"

        val lat = AppState.brokerLatencyMs.value
        binding.tvLatency.text = if (lat >= 0) "${lat}ms" else "-- ms"

        val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val bat = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        val guardWarn = if (AppState.isBatteryGuardEnabled(this) && bat in 0..14) " (Guard!)" else ""
        binding.tvBattery.text = "🔋 $bat%$guardWarn"

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        binding.tvScreenState.text = "Screen: ${if (pm.isInteractive) "ON" else "OFF"}"

        val wdTotal = AppState.getWatchdogTimeoutSec(this)
        val idleSec = ((System.currentTimeMillis() - AppState.lastActivityMs.get()) / 1000L).coerceAtLeast(0L)
        val remSec = (wdTotal - idleSec).coerceAtLeast(0L)
        binding.tvWatchdogRemaining.text = "Watchdog: %02d:%02d".format(remSec / 60, remSec % 60)

        binding.tvReconnectCount.text = "Reconnects: ${AppState.reconnectCount.value}"
    }

    // -------------------------------------------------------------------------
    // Tab 2: Chat (Operator right, Me left, Hold-to-Talk chat_voice)
    // -------------------------------------------------------------------------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupChatTab() {
        chatAdapter = ChatAdapter()
        binding.rvChat.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        binding.rvChat.adapter = chatAdapter

        binding.btnChatSend.setOnClickListener {
            val txt = binding.etChatInput.text?.toString()?.trim().orEmpty()
            if (txt.isEmpty()) return@setOnClickListener
            binding.etChatInput.setText("")
            val svc = RemoteService.activeInstance
            if (svc != null) {
                svc.sendUserChatMessage(txt)
            } else {
                ChatStore.append(this, "me", txt)
                Toast.makeText(this, "Saved locally (start service to relay to operator)", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnChatHoldMic.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    val svc = RemoteService.activeInstance
                    if (svc == null) {
                        Toast.makeText(this, "Start service first to stream voice", Toast.LENGTH_SHORT).show()
                        return@setOnTouchListener true
                    }
                    if (!svc.audioHelper.hasRecordPermission()) {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        return@setOnTouchListener true
                    }
                    try {
                        voiceHolding = true
                        voiceHoldStartMs = System.currentTimeMillis()
                        binding.tvChatVoiceIndicator.visibility = View.VISIBLE
                        binding.tvChatVoiceIndicator.text = "${getString(R.string.recording_voice)} 0s"
                        svc.startChatVoiceHold()
                    } catch (t: Throwable) {
                        voiceHolding = false
                        binding.tvChatVoiceIndicator.visibility = View.GONE
                        Toast.makeText(this, "Voice failed: ${t.message}", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (voiceHolding) {
                        voiceHolding = false
                        binding.tvChatVoiceIndicator.visibility = View.GONE
                        RemoteService.activeInstance?.stopChatVoiceHold()
                    }
                    true
                }
                else -> false
            }
        }
    }

    // -------------------------------------------------------------------------
    // Tab 3: Macros (Run, Long-Press Menu, Record New)
    // -------------------------------------------------------------------------

    private fun setupMacrosTab() {
        macroAdapter = MacroAdapter(
            onRun = { item ->
                val mgr = RemoteService.activeInstance?.macroManager ?: localMacroManager
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val res = mgr.runMacro(item.name, null)
                        withContext(Dispatchers.Main) {
                            Toast.makeText(
                                this@MainActivity,
                                "Macro '${item.name}' ran (${res.optInt("stepsExecuted")} steps)",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    } catch (t: Throwable) {
                        withContext(Dispatchers.Main) {
                            Toast.makeText(this@MainActivity, "Macro error: ${t.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                }
            },
            onLongPress = { item -> showMacroMenu(item) }
        )
        binding.rvMacros.layoutManager = LinearLayoutManager(this)
        binding.rvMacros.adapter = macroAdapter

        binding.btnRecordMacro.setOnClickListener {
            val mgr = RemoteService.activeInstance?.macroManager ?: localMacroManager
            if (!mgr.isRecording()) {
                mgr.startRecording("workflow_${System.currentTimeMillis() / 1000}")
                Toast.makeText(this, "Recording operator commands…", Toast.LENGTH_SHORT).show()
            } else {
                val input = EditText(this).apply { hint = "Macro name" }
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.stop_recording)
                    .setView(input)
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.save) { _, _ ->
                        val name = input.text.toString().trim().ifEmpty { null }
                        val res = mgr.stopRecording(name)
                        Toast.makeText(
                            this,
                            "Saved '${res.optString("name")}' (${res.optInt("stepCount")} steps)",
                            Toast.LENGTH_SHORT
                        ).show()
                        reloadMacrosList()
                    }
                    .show()
            }
        }
    }

    private fun showMacroMenu(item: MacroItem) {
        val options = arrayOf(
            getString(R.string.rename),
            getString(R.string.duplicate),
            getString(R.string.view_json),
            getString(R.string.delete)
        )
        val mgr = RemoteService.activeInstance?.macroManager ?: localMacroManager
        MaterialAlertDialogBuilder(this)
            .setTitle(item.name)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val et = EditText(this).apply { setText(item.name) }
                        MaterialAlertDialogBuilder(this)
                            .setTitle(R.string.rename)
                            .setView(et)
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.save) { _, _ ->
                                try {
                                    mgr.renameMacro(item.name, et.text.toString())
                                    reloadMacrosList()
                                } catch (t: Throwable) {
                                    Toast.makeText(this, t.message, Toast.LENGTH_SHORT).show()
                                }
                            }
                            .show()
                    }
                    1 -> {
                        mgr.duplicateMacro(item.name)
                        reloadMacrosList()
                    }
                    2 -> {
                        val raw = mgr.readMacroJson(item.name)
                        MaterialAlertDialogBuilder(this)
                            .setTitle(item.name)
                            .setMessage(raw)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                    3 -> {
                        MaterialAlertDialogBuilder(this)
                            .setTitle(R.string.delete)
                            .setMessage(R.string.confirm_delete_macro)
                            .setNegativeButton(R.string.cancel, null)
                            .setPositiveButton(R.string.delete) { _, _ ->
                                mgr.deleteMacro(item.name)
                                reloadMacrosList()
                            }
                            .show()
                    }
                }
            }
            .show()
    }

    private fun reloadMacrosList() {
        val mgr = RemoteService.activeInstance?.macroManager ?: localMacroManager
        val arr = mgr.listMacros().optJSONArray("macros")
        val list = mutableListOf<MacroItem>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(
                    MacroItem(
                        name = obj.optString("name", ""),
                        description = obj.optString("description", ""),
                        stepCount = obj.optJSONArray("steps")?.length() ?: 0,
                        needsAdjustment = obj.optBoolean("needsAdjustment", false)
                    )
                )
            }
        }
        macroAdapter.submit(list)
        binding.tvMacrosEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    // -------------------------------------------------------------------------
    // Tab 4: Command Log (Filterable + Full Request/Response + Retry on Fail)
    // -------------------------------------------------------------------------

    private fun setupLogTab() {
        logAdapter = CommandLogAdapter { entry -> showLogDetailDialog(entry) }
        binding.rvLogs.layoutManager = LinearLayoutManager(this)
        binding.rvLogs.adapter = logAdapter

        binding.chipLogAll.setOnClickListener { logFilterMode = 0; applyLogFilter(AppState.structuredLogs.value) }
        binding.chipLogOk.setOnClickListener { logFilterMode = 1; applyLogFilter(AppState.structuredLogs.value) }
        binding.chipLogFail.setOnClickListener { logFilterMode = 2; applyLogFilter(AppState.structuredLogs.value) }
    }

    private fun applyLogFilter(all: List<CommandLogEntry>) {
        val filtered = when (logFilterMode) {
            1 -> all.filter { it.ok }
            2 -> all.filter { !it.ok }
            else -> all
        }.asReversed()
        logAdapter.submit(filtered)
        binding.tvLogEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showLogDetailDialog(entry: CommandLogEntry) {
        val body = buildString {
            append("Op: ${entry.op}\n")
            append("Status: ${if (entry.ok) "OK" else "FAIL"} (${entry.durationMs}ms)\n\n")
            if (entry.requestJson.isNotEmpty()) {
                append("--- REQUEST ---\n${entry.requestJson}\n\n")
            }
            append("--- RESPONSE ---\n${entry.responseJson}")
        }
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("${entry.timeStr} • ${entry.op}")
            .setMessage(body)
            .setPositiveButton(android.R.string.ok, null)

        if (!entry.ok && entry.requestJson.isNotEmpty()) {
            builder.setNeutralButton(R.string.retry) { _, _ ->
                val svc = RemoteService.activeInstance
                if (svc != null) {
                    svc.retryLocalCommand(entry.requestJson)
                    Toast.makeText(this, "Retrying ${entry.op}…", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Start service to retry command", Toast.LENGTH_SHORT).show()
                }
            }
        }
        builder.show()
    }

    // -------------------------------------------------------------------------
    // Settings BottomSheet
    // -------------------------------------------------------------------------

    private fun showSettingsSheet() {
        val sheet = BottomSheetDialog(this)
        val view = layoutInflater.inflate(R.layout.sheet_settings, null)
        sheet.setContentView(view)

        val etHost = view.findViewById<EditText>(R.id.etSheetBrokerHost)
        val etPort = view.findViewById<EditText>(R.id.etSheetBrokerPort)
        val etAlafekra = view.findViewById<EditText>(R.id.etSheetAlafekraUrl)
        val btnSave = view.findViewById<MaterialButton>(R.id.btnSheetSaveBroker)
        val tvDevId = view.findViewById<TextView>(R.id.tvSheetDeviceId)
        val tvSec = view.findViewById<TextView>(R.id.tvSheetSecret)
        val ivQr = view.findViewById<ImageView>(R.id.ivSheetQr)
        val btnRotate = view.findViewById<MaterialButton>(R.id.btnSheetRotateKey)
        val swKeep = view.findViewById<MaterialSwitch>(R.id.switchKeepScreenOn)
        val swGuard = view.findViewById<MaterialSwitch>(R.id.switchBatteryGuard)
        val swDark = view.findViewById<MaterialSwitch>(R.id.switchDarkTheme)
        val btnEn = view.findViewById<MaterialButton>(R.id.btnLangEn)
        val btnAr = view.findViewById<MaterialButton>(R.id.btnLangAr)
        val btnOverlay = view.findViewById<MaterialButton>(R.id.btnSheetOverlay)
        val btnNotif = view.findViewById<MaterialButton>(R.id.btnSheetNotif)
        val btnMic = view.findViewById<MaterialButton>(R.id.btnSheetMic)
        val btnStorage = view.findViewById<MaterialButton>(R.id.btnSheetStorage)
        val btnUpdate = view.findViewById<MaterialButton>(R.id.btnSheetUpdate)

        val (host, port) = AppState.getBrokerConfig(this)
        etHost.setText(host)
        etPort.setText(port.toString())
        etAlafekra.setText(AppState.getAlafekraUrl(this))
        tvDevId.text = deviceId
        tvSec.text = secret
        ivQr.setImageBitmap(generateQrBitmap(deviceId, secret, host, port))

        swKeep.isChecked = AppState.isKeepScreenOn(this)
        swGuard.isChecked = AppState.isBatteryGuardEnabled(this)
        swDark.isChecked = AppState.isDarkTheme(this)

        btnSave.setOnClickListener {
            val h = etHost.text.toString().trim()
            val p = etPort.text.toString().trim().toIntOrNull()
            if (h.isEmpty() || p == null || p !in 1..65535) {
                Toast.makeText(this, "Invalid broker host or port", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            AppState.setBrokerConfig(this, h, p)
            AppState.setAlafekraUrl(this, etAlafekra.text.toString())
            ivQr.setImageBitmap(generateQrBitmap(deviceId, secret, h, p))
            if (AppState.serviceRunning.value) {
                startService(Intent(this, RemoteService::class.java).apply {
                    action = RemoteService.ACTION_RELOAD_CONFIG
                })
            }
            refreshStatusCard()
            Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
        }

        btnRotate.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.rotate_key)
                .setMessage(R.string.confirm_rotate_key)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.rotate_key) { _, _ ->
                    secret = AppState.regenerateSecret(this)
                    tvSec.text = secret
                    val (ch, cp) = AppState.getBrokerConfig(this)
                    ivQr.setImageBitmap(generateQrBitmap(deviceId, secret, ch, cp))
                    if (AppState.serviceRunning.value) {
                        startService(Intent(this, RemoteService::class.java).apply {
                            action = RemoteService.ACTION_RELOAD_CONFIG
                        })
                    }
                    Toast.makeText(this, "New secret generated", Toast.LENGTH_SHORT).show()
                }
                .show()
        }

        swKeep.setOnCheckedChangeListener { _, checked ->
            AppState.setKeepScreenOn(this, checked)
            RemoteService.activeInstance?.updateKeepAwakeFromSettings(checked)
        }

        swGuard.setOnCheckedChangeListener { _, checked ->
            AppState.setBatteryGuardEnabled(this, checked)
        }

        swDark.setOnCheckedChangeListener { _, checked ->
            AppState.setDarkTheme(this, checked)
            sheet.dismiss()
            AppCompatDelegate.setDefaultNightMode(
                if (checked) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            )
        }

        btnEn.setOnClickListener {
            AppState.setLanguage(this, "en")
            sheet.dismiss()
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("en"))
        }

        btnAr.setOnClickListener {
            AppState.setLanguage(this, "ar")
            sheet.dismiss()
            AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags("ar"))
        }

        btnOverlay.setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        btnNotif.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        btnMic.setOnClickListener {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
        btnStorage.setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        }
        btnUpdate.setOnClickListener {
            btnUpdate.isEnabled = false
            lifecycleScope.launch {
                val res = try {
                    selfUpdater.checkForUpdate(force = true)
                } catch (t: Throwable) {
                    SelfUpdater.UpdateCheckResult("Update error: ${t.message}", false)
                }
                btnUpdate.isEnabled = true
                Toast.makeText(this@MainActivity, res.status, Toast.LENGTH_LONG).show()
            }
        }

        sheet.show()
    }

    // -------------------------------------------------------------------------
    // Observers & Helpers
    // -------------------------------------------------------------------------

    private fun observeState() {
        lifecycleScope.launch {
            AppState.serviceRunning.collectLatest { running ->
                binding.btnStartStop.text = getString(if (running) R.string.stop_service else R.string.start_service)
                binding.btnStartStop.setBackgroundColor(
                    ContextCompat.getColor(this@MainActivity, if (running) R.color.status_err else R.color.accent)
                )
            }
        }
        lifecycleScope.launch {
            AppState.connectionStatus.collectLatest { refreshStatusCard() }
        }
        lifecycleScope.launch {
            AppState.macroRecordingActive.collectLatest { rec ->
                binding.btnRecordMacro.text = getString(if (rec) R.string.stop_recording else R.string.record_new)
                binding.btnRecordMacro.setBackgroundColor(
                    ContextCompat.getColor(this@MainActivity, if (rec) R.color.status_err else R.color.accent)
                )
            }
        }
        lifecycleScope.launch {
            AppState.structuredLogs.collectLatest { applyLogFilter(it) }
        }
        lifecycleScope.launch {
            ChatStore.messages.collectLatest { msgs ->
                chatAdapter.submit(msgs)
                binding.tvChatEmpty.visibility = if (msgs.isEmpty()) View.VISIBLE else View.GONE
                if (msgs.isNotEmpty()) {
                    binding.rvChat.scrollToPosition(msgs.size - 1)
                }
            }
        }
        lifecycleScope.launch {
            RemoteNotificationListener.recentNotifications.collectLatest { list ->
                val recent = list.takeLast(20).asReversed()
                notifAdapter.submit(recent)
                binding.tvNotificationsEmpty.visibility = if (recent.isEmpty()) View.VISIBLE else View.GONE
            }
        }
        lifecycleScope.launch {
            ApprovalGate.pendingRequests.collectLatest { list ->
                approvalAdapter.submit(list)
                binding.tvApprovalEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun updateAccessibilityBanner() {
        binding.cardAccessibilityBanner.visibility =
            if (InputAccessibilityService.isEnabled()) View.GONE else View.VISIBLE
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

    private fun queryDisplayName(uri: Uri): String? {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return null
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
