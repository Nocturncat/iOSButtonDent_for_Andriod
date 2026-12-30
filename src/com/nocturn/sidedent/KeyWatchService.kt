package com.nocturn.sidedent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.util.Log
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent

private const val TAG = "DentV2"

class KeyWatchService : AccessibilityService() {

    companion object {
        @Volatile var enabled = false
            private set
        @Volatile private var alive: KeyWatchService? = null

        fun refreshPower(ctx: android.content.Context) {
            alive?.syncPower(ctx)
        }
    }

    private var screenReceiverRegistered = false
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> DentLayer.onScreenOff()
                Intent.ACTION_SCREEN_ON -> if (ctx != null) DentLayer.onScreenOn(ctx)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        Settings.migrate(this)
        alive = this
        enabled = true
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.flags = info.flags or AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
        serviceInfo = info
        DentLayer.attach(this, this)
        syncPower(this)
        if (!screenReceiverRegistered) {
            registerReceiver(screenReceiver, IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            })
            screenReceiverRegistered = true
        }
        Log.d(TAG, "accessibility connected, filterFlags=${info.flags and 0x20}")
    }

    private fun syncPower(ctx: android.content.Context) {
        if (Settings.powerOn(ctx)) PowerBridge.start(ctx)
        else { PowerBridge.stop(); DentLayer.release() }
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        // Once the Shizuku /dev/input reader is live it handles all three keys;
        // skip here so a press is never triggered twice.
        if (PowerBridge.active()) return false
        val code = event.keyCode
        // Only the two physical volume keys. No back / home / menu / camera / mute.
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN) {
            Log.d(TAG, "volume key code=$code action=${event.action} repeat=${event.repeatCount}")
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) DentLayer.press(false, this, code)
                KeyEvent.ACTION_UP -> DentLayer.release(code)
            }
        }
        // Observe only: never consume the key, original volume behavior is untouched.
        return false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        DentLayer.onRotationChanged(this)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {}
    override fun onInterrupt() {}

    override fun onDestroy() {
        enabled = false
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenReceiver) } catch (_: Throwable) {}
            screenReceiverRegistered = false
        }
        PowerBridge.stop()
        DentLayer.detach()
        alive = null
        super.onDestroy()
    }
}
