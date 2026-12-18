package com.instinct.remote

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs

/**
 * Draggable circular overlay bubble above other apps.
 * - Tap: starts or stops live listening.
 * - Long press: toggles mute (which stops AudioRecord).
 * - Visual states: IDLE (blue), LISTENING (red), MUTED (amber).
 * - Expandable panel: elapsed live time, Mute/Unmute button, and Stop everything button.
 */
class FloatingBubbleManager(
    private val context: Context,
    private val onTapToggleLive: () -> Unit,
    private val onToggleMute: () -> Unit,
    private val onStopEverything: () -> Unit
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var rootView: LinearLayout? = null
    private var bubbleView: TextView? = null
    private var panelView: LinearLayout? = null
    private var tvElapsed: TextView? = null
    private var btnMute: Button? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var expanded = false

    private val timerRunnable = object : Runnable {
        override fun run() {
            updateVisualsInternal()
            if (rootView != null) {
                mainHandler.postDelayed(this, 1000L)
            }
        }
    }

    fun show() {
        mainHandler.post {
            if (rootView != null) {
                updateVisualsInternal()
                return@post
            }
            if (!Settings.canDrawOverlays(context)) {
                return@post
            }
            buildAndAttach()
        }
    }

    fun hide() {
        mainHandler.post {
            mainHandler.removeCallbacks(timerRunnable)
            val v = rootView
            rootView = null
            bubbleView = null
            panelView = null
            tvElapsed = null
            btnMute = null
            if (v != null) {
                try {
                    wm.removeView(v)
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun refresh() {
        mainHandler.post { updateVisualsInternal() }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildAndAttach() {
        val density = context.resources.displayMetrics.density
        val bubbleSize = (56 * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }

        val bubble = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(bubbleSize, bubbleSize)
            gravity = Gravity.CENTER
            text = "IR"
            setTextColor(Color.WHITE)
            textSize = 13f
            elevation = 8f
            background = circleDrawable(COLOR_IDLE)
        }

        val panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (10 * density).toInt()
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EE1F2937"))
                cornerRadius = 14 * density
            }
            visibility = View.GONE
        }

        val elapsedTv = TextView(context).apply {
            text = "Idle  00:00"
            setTextColor(Color.WHITE)
            textSize = 12f
        }

        val openAppBtn = Button(context).apply {
            text = "Open App"
            textSize = 11f
            setBackgroundColor(Color.parseColor("#00C49A"))
            setTextColor(Color.parseColor("#04201A"))
            setOnClickListener {
                val i = android.content.Intent(context, MainActivity::class.java).apply {
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                context.startActivity(i)
            }
        }

        val muteBtn = Button(context).apply {
            text = "Mute"
            textSize = 11f
            setOnClickListener { onToggleMute() }
        }

        val stopAllBtn = Button(context).apply {
            text = "Stop everything"
            textSize = 11f
            setBackgroundColor(Color.parseColor("#C62828"))
            setTextColor(Color.WHITE)
            setOnClickListener { onStopEverything() }
        }

        val togglePanelBtn = TextView(context).apply {
            text = "▾ Panel"
            setTextColor(Color.parseColor("#E5E7EB"))
            textSize = 10f
            gravity = Gravity.CENTER
            val p = (4 * density).toInt()
            setPadding(p, p, p, p)
            setBackgroundColor(Color.parseColor("#AA111827"))
            setOnClickListener {
                expanded = !expanded
                panel.visibility = if (expanded) View.VISIBLE else View.GONE
            }
        }

        panel.addView(elapsedTv)
        panel.addView(openAppBtn)
        panel.addView(muteBtn)
        panel.addView(stopAllBtn)

        container.addView(bubble)
        container.addView(togglePanelBtn)
        container.addView(panel)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (24 * density).toInt()
            y = (220 * density).toInt()
        }

        // Handle drag, tap (start/stop live), and long-press (toggle mute)
        var initX = 0
        var initY = 0
        var downX = 0f
        var downY = 0f
        var downTime = 0L
        var dragged = false
        var longPressed = false

        val longPressRunnable = Runnable {
            if (!dragged) {
                longPressed = true
                onToggleMute()
            }
        }

        bubble.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = params.x
                    initY = params.y
                    downX = event.rawX
                    downY = event.rawY
                    downTime = System.currentTimeMillis()
                    dragged = false
                    longPressed = false
                    mainHandler.postDelayed(longPressRunnable, 550L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downX).toInt()
                    val dy = (event.rawY - downY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) {
                        dragged = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (dragged) {
                        params.x = initX + dx
                        params.y = initY + dy
                        try {
                            wm.updateViewLayout(container, params)
                        } catch (_: Throwable) {
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (!dragged && !longPressed && System.currentTimeMillis() - downTime < 550L) {
                        onTapToggleLive()
                    }
                    true
                }
                else -> false
            }
        }

        rootView = container
        bubbleView = bubble
        panelView = panel
        tvElapsed = elapsedTv
        btnMute = muteBtn
        layoutParams = params

        try {
            wm.addView(container, params)
            updateVisualsInternal()
            mainHandler.postDelayed(timerRunnable, 1000L)
        } catch (t: Throwable) {
            AppState.logCommand("Bubble overlay failed: ${t.message}")
            rootView = null
        }
    }

    private fun updateVisualsInternal() {
        val bubble = bubbleView ?: return
        val state = AppState.liveState.value
        val started = AppState.liveStartedAtMs.value
        val elapsedSec = if (started > 0L) ((System.currentTimeMillis() - started) / 1000L).coerceAtLeast(0L) else 0L
        val mm = elapsedSec / 60
        val ss = elapsedSec % 60
        val timeStr = "%02d:%02d".format(mm, ss)

        when (state) {
            LiveState.IDLE -> {
                bubble.text = "IR"
                bubble.background = circleDrawable(COLOR_IDLE)
                tvElapsed?.text = "Idle  00:00"
                btnMute?.text = "Mute"
                btnMute?.isEnabled = false
            }
            LiveState.LISTENING -> {
                bubble.text = "LIVE"
                bubble.background = circleDrawable(COLOR_LISTENING)
                tvElapsed?.text = "Listening  $timeStr"
                btnMute?.text = "Mute"
                btnMute?.isEnabled = true
            }
            LiveState.MUTED -> {
                bubble.text = "MUTE"
                bubble.background = circleDrawable(COLOR_MUTED)
                tvElapsed?.text = "Muted  $timeStr"
                btnMute?.text = "Unmute"
                btnMute?.isEnabled = true
            }
        }
    }

    private fun circleDrawable(colorHex: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(colorHex)
            setStroke(3, Color.WHITE)
        }
    }

    companion object {
        private val COLOR_IDLE = Color.parseColor("#1A73E8")
        private val COLOR_LISTENING = Color.parseColor("#D93025")
        private val COLOR_MUTED = Color.parseColor("#F9AB00")
    }
}
