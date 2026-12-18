package com.instinct.remote

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

/**
 * Restores the floating bubble in IDLE state after a reboot if live listening
 * was active before reboot. Never auto-starts live listening after a reboot.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!AppState.wasLiveBeforeReboot(context)) return

        // Reset flag so we never auto-start audio recording; only restore idle bubble.
        AppState.setWasLiveBeforeReboot(context, false)
        val svcIntent = Intent(context, RemoteService::class.java).apply {
            action = RemoteService.ACTION_RESTORE_BUBBLE_AFTER_BOOT
        }
        try {
            ContextCompat.startForegroundService(context, svcIntent)
        } catch (_: Throwable) {
        }
    }
}
