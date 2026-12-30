package com.nocturn.sidedent

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings as AndroidSettings
import java.util.Locale
import android.util.Log
import android.view.MotionEvent
import android.widget.Button
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import rikka.shizuku.Shizuku

class HomeActivity : Activity() {

    companion object {
        /** Rotary crown ticks from the shell-side /dev/input reader. */
        @Volatile var onRotary: ((Int) -> Unit)? = null
    }

    private lateinit var a11yState: TextView
    private lateinit var shizukuState: TextView
    private lateinit var shizukuButton: Button
    private lateinit var powerSwitch: Switch
    private lateinit var powerLeft: Switch
    private lateinit var leftSwitch: Switch
    private lateinit var fullPreview: Switch
    private lateinit var keyGroup: RadioGroup
    private lateinit var posSeek: SeekBar
    private lateinit var posLabel: TextView
    private lateinit var heightSeek: SeekBar
    private lateinit var heightLabel: TextView
    private lateinit var depthSeek: SeekBar
    private lateinit var depthLabel: TextView

    private var selectedKey = 0 // 0 = volume up, 1 = volume down, 2 = power
    private var lastAutoRebind = 0L

    private val permListener = Shizuku.OnRequestPermissionResultListener { _, _ ->
        runOnUiThread { refreshStatus() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Settings.migrate(this)
        setContentView(R.layout.main)

        // The shell-side reader feeds raw REL_WHEEL ticks for exact crown speed.
        // Consume the system's scaled ACTION_SCROLL while it is active to avoid
        // scrolling twice; fall back to the system path if the reader is down.
        val rootScroll = findViewById<ScrollView>(R.id.root_scroll)
        rootScroll.setOnGenericMotionListener { _, ev ->
            ev.action == MotionEvent.ACTION_SCROLL && PowerBridge.active()
        }
        onRotary = { delta ->
            val before = rootScroll.scrollY
            rootScroll.scrollBy(0, -delta * 10)
            if (rootScroll.scrollY != before) Log.d("DentV2", "crown delta=$delta scrollY=${rootScroll.scrollY}")
        }

        a11yState = findViewById(R.id.a11y_state)
        shizukuState = findViewById(R.id.shizuku_state)
        shizukuButton = findViewById(R.id.grant_shizuku)
        powerSwitch = findViewById(R.id.power_switch)
        powerLeft = findViewById(R.id.power_left)
        leftSwitch = findViewById(R.id.left_switch)
        fullPreview = findViewById(R.id.full_preview)
        keyGroup = findViewById(R.id.key_group)
        posSeek = findViewById(R.id.pos_seek)
        posLabel = findViewById(R.id.pos_label)
        heightSeek = findViewById(R.id.height_seek)
        heightLabel = findViewById(R.id.height_label)
        depthSeek = findViewById(R.id.depth_seek)
        depthLabel = findViewById(R.id.depth_label)

        if (Settings.isWatch(this)) {
            findViewById<TextView>(R.id.subtitle).text =
                "按下手表右侧旋转表冠或下方电源键，圆形表盘右缘出现黑色凹陷"
            findViewById<TextView>(R.id.a11y_title).text = "旋转表冠按下"
            findViewById<TextView>(R.id.key_up).visibility = android.view.View.GONE
            (findViewById<TextView>(R.id.key_down) as android.widget.RadioButton).text = "旋转表冠"
            selectedKey = 1
            keyGroup.check(R.id.key_down)
        }

        PowerBridge.init(this)
        try { Shizuku.addRequestPermissionResultListener(permListener) } catch (_: Throwable) {}

        findViewById<Button>(R.id.open_a11y).setOnClickListener {
            // With Shizuku granted, restore the binding directly in the background.
            if (PowerBridge.granted()) {
                if (!PowerBridge.active()) PowerBridge.start(this)
                PowerBridge.rebindA11y()
                a11yState.postDelayed({ refreshStatus() }, 900)
            } else {
                try { startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)) } catch (_: Throwable) {}
            }
        }

        shizukuButton.setOnClickListener {
            if (!PowerBridge.available()) {
                val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                if (launch != null) startActivity(launch)
            } else {
                PowerBridge.requestPermission()
            }
        }

        powerSwitch.isChecked = Settings.powerOn(this)
        powerSwitch.setOnCheckedChangeListener { _, v ->
            Settings.setPowerOn(this, v)
            KeyWatchService.refreshPower(this)
            refreshStatus()
        }

        leftSwitch.isChecked = Settings.left(this)
        leftSwitch.setOnCheckedChangeListener { _, v ->
            Settings.setLeft(this, v)
            applySettings()
        }

        powerLeft.isChecked = Settings.powerLeft(this)
        powerLeft.setOnCheckedChangeListener { _, v ->
            Settings.setPowerLeft(this, v)
            applySettings()
        }

        fullPreview.isChecked = Settings.preview(this)
        fullPreview.setOnCheckedChangeListener { _, v ->
            Settings.setPreview(this, v)
            DentLayer.setPreview(this, selectedKeyCode(), v)
        }

        keyGroup.setOnCheckedChangeListener { _, checkedId ->
            selectedKey = when (checkedId) {
                R.id.key_down -> 1
                R.id.key_power -> 2
                else -> 0
            }
            syncPosSeek()
            syncHeightSeek()
            syncDepthSeek()
            if (fullPreview.isChecked) DentLayer.setPreview(this, selectedKeyCode(), true)
        }

        fun savePos(p: Int) {
            Settings.setUiPos(this@HomeActivity, selectedKeyCode(), posFromProgress(p), true)
        }
        posSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val pos = posFromProgress(p)
                Settings.setUiPos(this@HomeActivity, selectedKeyCode(), pos, false)
                posLabel.text = formatPos(pos)
                DentLayer.syncSettings(this@HomeActivity)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) { savePos(bar?.progress ?: 0) }
        })

        syncHeightSeek()
        heightSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val h = 5f + p
                if (selectedKey == 2) Settings.setPowerHalfHeightDp(this@HomeActivity, h, false)
                else Settings.setHalfHeightDp(this@HomeActivity, h, false)
                heightLabel.text = "凹陷长度 ${h.toInt()}dp"
                DentLayer.syncSettings(this@HomeActivity)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {
                val h = 5f + (bar?.progress ?: 0)
                if (selectedKey == 2) Settings.setPowerHalfHeightDp(this@HomeActivity, h, true)
                else Settings.setHalfHeightDp(this@HomeActivity, h, true)
            }
        })

        syncDepthSeek()
        depthSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                val d = 0.3f + p * 0.01f
                if (selectedKey == 2) Settings.setPowerDepth(this@HomeActivity, d, false)
                else Settings.setDepth(this@HomeActivity, d, false)
                depthLabel.text = "凹陷深度 ${(d * 100).toInt()}%"
                DentLayer.syncSettings(this@HomeActivity)
            }
            override fun onStartTrackingTouch(bar: SeekBar?) {}
            override fun onStopTrackingTouch(bar: SeekBar?) {
                val d = 0.3f + (bar?.progress ?: 0) * 0.01f
                if (selectedKey == 2) Settings.setPowerDepth(this@HomeActivity, d, true)
                else Settings.setDepth(this@HomeActivity, d, true)
            }
        })

        syncPosSeek()
        syncHeightSeek()
        syncDepthSeek()
        applySettings()
        if (fullPreview.isChecked) DentLayer.setPreview(this, selectedKeyCode(), true)
        refreshStatus()
    }

    private fun selectedKeyCode(): Int = when (selectedKey) {
        1 -> 114
        2 -> 116
        else -> 115
    }

    private fun currentPos(): Float = Settings.uiPos(this, selectedKeyCode())

    /** Slider covers 5.0% .. 95.0% in 0.1% steps. */
    private fun posFromProgress(p: Int): Float = (5f + p / 10f) / 100f

    private fun progressFromPos(pos: Float): Int = ((pos * 100f - 5f) * 10f + 0.5f).toInt().coerceIn(0, 900)

    private fun formatPos(pos: Float): String = String.format(Locale.US, "按键位置 %.1f%%", pos * 100f)

    private fun syncPosSeek() {
        val pos = currentPos()
        posSeek.progress = progressFromPos(pos)
        posLabel.text = formatPos(pos)
    }

    private fun currentHalfHeight(): Float =
        if (selectedKey == 2) Settings.powerHalfHeightDp(this) else Settings.halfHeightDp(this)

    private fun syncHeightSeek() {
        val h = currentHalfHeight()
        heightSeek.progress = (h - 5f).toInt().coerceIn(0, 55)
        heightLabel.text = "凹陷长度 ${h.toInt()}dp"
    }

    private fun currentDepth(): Float =
        if (selectedKey == 2) Settings.powerDepth(this) else Settings.depth(this)

    private fun syncDepthSeek() {
        val d = currentDepth()
        depthSeek.progress = ((d - 0.3f) * 100f).toInt().coerceIn(0, 170)
        depthLabel.text = "凹陷深度 ${(d * 100).toInt()}%"
    }

    private fun applySettings() {
        syncHeightSeek()
        syncDepthSeek()
        powerLeft.isChecked = Settings.powerLeft(this)
        DentLayer.syncSettings(this)
    }

    override fun onResume() {
        super.onResume()
        if (fullPreview.isChecked) DentLayer.setPreview(this, selectedKeyCode(), true)
        refreshStatus()
    }

    override fun onDestroy() {
        onRotary = null
        if (fullPreview.isChecked) DentLayer.setPreview(this, selectedKeyCode(), false)
        try { Shizuku.removeRequestPermissionResultListener(permListener) } catch (_: Throwable) {}
        super.onDestroy()
    }

    private fun refreshStatus() {
        val on = isA11yOn()
        a11yState.text = if (on) "已开启" else "未开启"
        a11yState.setTextColor(if (on) 0xFF7FE0A6.toInt() else 0xFF9BA4B4.toInt())

        val ready = PowerBridge.available()
        val granted = PowerBridge.granted()
        shizukuState.text = when {
            !ready -> "未启动"
            granted -> "已授权 (UID ${PowerBridge.uid()})"
            else -> "待授权"
        }
        shizukuState.setTextColor(if (granted) 0xFF7FE0A6.toInt() else 0xFF9BA4B4.toInt())
        shizukuButton.text = if (!ready) "打开 Shizuku" else if (granted) "Shizuku 已授权" else "授权 Shizuku"
        powerLeft.isEnabled = powerSwitch.isChecked && granted
        if (on && powerSwitch.isChecked && granted) KeyWatchService.refreshPower(this)
        // Cleanup / force-stop clears the binding; restore it silently.
        if (!on && granted && SystemClock.uptimeMillis() - lastAutoRebind > 3000L) {
            lastAutoRebind = SystemClock.uptimeMillis()
            if (!PowerBridge.active()) PowerBridge.start(this)
            PowerBridge.rebindA11y()
            a11yState.postDelayed({ refreshStatus() }, 900)
        }
    }

    private fun isA11yOn(): Boolean {
        if (!KeyWatchService.enabled) return false
        val list = try {
            AndroidSettings.Secure.getString(contentResolver, AndroidSettings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        } catch (_: Throwable) { "" }
        val cn = ComponentName(this, KeyWatchService::class.java)
        return list.contains(cn.flattenToString()) || list.contains(cn.flattenToShortString())
    }
}
