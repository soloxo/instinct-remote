package com.instinct.remote

import android.graphics.Color
import android.os.Bundle
import android.os.CountDownTimer
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Full-screen on-device approval dialog with Approve, Deny, and a live countdown.
 * Relay messages can never approve; only a physical tap here resolves ApprovalGate.
 */
class ApprovalActivity : AppCompatActivity() {

    private var token: String = ""
    private var timer: CountDownTimer? = null
    private var resolved = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        token = intent?.getStringExtra(EXTRA_TOKEN) ?: ""
        val req = ApprovalGate.currentRequest
        if (req == null || req.localToken != token) {
            finish()
            return
        }

        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#111827"))
            setPadding(pad, pad, pad, pad)
            gravity = Gravity.CENTER_VERTICAL
        }

        val titleTv = TextView(this).apply {
            text = "Approval Required"
            setTextColor(Color.parseColor("#FBBF24"))
            textSize = 24f
        }

        val countdownTv = TextView(this).apply {
            setTextColor(Color.parseColor("#F87171"))
            textSize = 18f
            setPadding(0, (8 * density).toInt(), 0, (16 * density).toInt())
        }

        val summaryTv = TextView(this).apply {
            text = req.summary
            setTextColor(Color.WHITE)
            textSize = 17f
            setPadding(0, 0, 0, (12 * density).toInt())
        }

        val actionScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (180 * density).toInt()
            )
            setBackgroundColor(Color.parseColor("#1F2937"))
        }

        val actionTv = TextView(this).apply {
            text = req.actionPreview
            setTextColor(Color.parseColor("#D1D5DB"))
            textSize = 12f
            val p = (12 * density).toInt()
            setPadding(p, p, p, p)
        }
        actionScroll.addView(actionTv)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, (24 * density).toInt(), 0, 0)
        }

        val btnDeny = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * density).toInt()
            }
            text = "Deny"
            setBackgroundColor(Color.parseColor("#C62828"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                resolved = true
                ApprovalGate.resolveFromUi(token, false)
                finish()
            }
        }

        val btnApprove = Button(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginStart = (8 * density).toInt()
            }
            text = "Approve"
            setBackgroundColor(Color.parseColor("#0F9D58"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                resolved = true
                ApprovalGate.resolveFromUi(token, true)
                finish()
            }
        }

        btnRow.addView(btnDeny)
        btnRow.addView(btnApprove)

        root.addView(titleTv)
        root.addView(countdownTv)
        root.addView(summaryTv)
        root.addView(actionScroll)
        root.addView(btnRow)

        setContentView(root)

        val remainingMs = (req.deadlineMs - System.currentTimeMillis()).coerceAtLeast(1000L)
        timer = object : CountDownTimer(remainingMs, 500L) {
            override fun onTick(millisUntilFinished: Long) {
                val secs = (millisUntilFinished / 1000L) + 1
                countdownTv.text = "Expires in ${secs}s"
            }

            override fun onFinish() {
                finish()
            }
        }.start()
    }

    override fun onDestroy() {
        timer?.cancel()
        timer = null
        if (!resolved && token.isNotEmpty()) {
            ApprovalGate.resolveFromUi(token, false)
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_TOKEN = "approval_local_token"
    }
}
