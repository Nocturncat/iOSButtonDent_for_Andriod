package com.nocturn.sidedent

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * Owns one permanent transparent accessibility overlay and drives the dent animation.
 * Each physical key has its own DentView + DentAnimator so simultaneous presses
 * (e.g. volume up + volume down, or power + volume down) animate independently.
 *
 * The overlay window is added once on attach and never removed/re-added while the
 * service lives: on Wear OS, churning a full-screen accessibility window around
 * key presses collides with AmbientDream entering AOD, causing a visible hitch and
 * killing the ambient display. Visibility is controlled purely by whether the
 * DentViews draw anything (amount == 0 paints nothing).
 */
object DentLayer {
    private const val TAG = "DentV2"
    private val KEYS = intArrayOf(115, 114, 116) // volume up, volume down, power

    private class Slot(val view: DentView, val animator: DentAnimator)

    /** Clip the overlay to the circular watch dial so glow never leaks outside the glass. */
    private class RoundFrame(ctx: Context) : FrameLayout(ctx) {
        private val circle = Path()
        override fun dispatchDraw(canvas: Canvas) {
            val w = width
            val h = height
            if (w > 0 && h > 0) {
                circle.reset()
                circle.addOval(1f, 1f, w - 1f, h - 1f, Path.Direction.CW)
                canvas.save()
                canvas.clipPath(circle)
                super.dispatchDraw(canvas)
                canvas.restore()
            } else {
                super.dispatchDraw(canvas)
            }
        }
    }

    private var service: AccessibilityService? = null
    private var appCtx: Context? = null
    private var container: FrameLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var attached = false
    private val slots = HashMap<Int, Slot>()
    private var activeFromPower = false
    private var previewOn = false
    private var previewKeyCode = 115
    private var realW = 0
    private var realH = 0
    private var realDensity = 1f
    private var displayListener: DisplayManager.DisplayListener? = null

    fun attach(svc: AccessibilityService, ctx: Context) {
        if (container != null) return
        // In onServiceConnected the service Context can still report density=1.0;
        // query the real display metrics so the overlay and dent have true physical size.
        refreshMetrics(ctx)
        val d = realDensity

        val root = if (Settings.isWatch(svc)) RoundFrame(svc) else FrameLayout(svc)
        root.setBackgroundColor(0)
        for (code in KEYS) {
            val v = DentView(svc)
            v.pixelDensity = d
            root.addView(v, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            slots[code] = Slot(v, DentAnimator { a, s -> v.amount = a; v.spring = s })
        }
        applyGeometry(ctx)
        // Full display so every dent is painted on the real screen edge;
        // never rely on window gravity / compat scaling to stay flush.
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        p.gravity = Gravity.TOP
        container = root
        params = p
        service = svc
        appCtx = svc.applicationContext
        showOverlay()
        registerDisplayListener(ctx)
        Log.d(TAG, "overlay attached, slots=${slots.size} density=$d rotation=${rotation(ctx)}")
        if (previewOn) setPreview(ctx, previewKeyCode, true)
    }

    /** DisplayManager fires on rotation even when a service misses config changes. */
    private fun registerDisplayListener(ctx: Context) {
        val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY) onRotationChanged(ctx)
            }
        }
        displayListener = listener
        try {
            dm.registerDisplayListener(listener, Handler(Looper.getMainLooper()))
        } catch (t: Throwable) {
            Log.w(TAG, "display listener failed", t)
        }
    }

    private fun refreshMetrics(ctx: Context) {
        val c = service ?: ctx
        val wm = c.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        val real = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(real)
        realW = real.widthPixels
        realH = real.heightPixels
        realDensity = real.density.coerceAtLeast(1f)
    }

    private fun hideOverlay() {
        if (!attached) return
        val root = container ?: return
        try { windowManager?.removeView(root) } catch (_: Throwable) {}
        attached = false
    }

    private fun showOverlay(): Boolean {
        if (attached) return true
        val root = container ?: return false
        val p = params ?: return false
        return try {
            windowManager?.addView(root, p)
            attached = true
            true
        } catch (t: Throwable) {
            Log.w(TAG, "overlay show failed", t)
            false
        }
    }

    fun detach() {
        slots.values.forEach { it.animator.cancel() }
        slots.clear()
        displayListener?.let { l ->
            val dm = appCtx?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            try { dm?.unregisterDisplayListener(l) } catch (_: Throwable) {}
        }
        displayListener = null
        hideOverlay()
        container = null
        params = null
        service = null
        appCtx = null
    }

    private fun rotation(ctx: Context): Int = try {
        val c = service ?: ctx
        @Suppress("DEPRECATION")
        (c.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
    } catch (_: Throwable) { 0 }

    /** Resolve physical key edges/positions into current display coordinates. */
    private fun applyGeometry(ctx: Context) {
        refreshMetrics(ctx)
        val rot = rotation(ctx)
        for ((code, slot) in slots) {
            val v = slot.view
            v.pixelDensity = realDensity
            v.appliedRotation = rot
            val physicalEdge = Settings.edgeFor(ctx, code)
            val physicalPos = Settings.posFor(ctx, code, code == 116)
            v.edge = Settings.mapEdge(physicalEdge, rot)
            v.posFraction = if (Settings.flipPos(physicalEdge, rot)) 1f - physicalPos else physicalPos
            v.depthScale = Settings.depthFor(ctx, code == 116)
            v.halfHeightDp = dentHalfHeight(ctx, code == 116)
            v.arcAngleRad = Float.NaN
            v.roundInsetPx = 0f
            v.solidBlack = false
            if (Settings.isWatch(ctx)) {
                v.solidBlack = true
                val angle = arcAngle(v.edge, v.posFraction)
                if (!angle.isNaN()) {
                    v.arcAngleRad = angle
                    // Start the black recess right at the circular screen edge;
                    // RoundFrame clips the slight overshoot so it reads as a
                    // notch cut into the bezel, not a floating capsule on the dial.
                    v.roundInsetPx = -2.5f
                }
            }
        }
    }

    /** Outward radius angle (radians) at [pos] along [edge] of a circular dial. */
    private fun arcAngle(edge: Int, pos: Float): Float {
        val w = realW
        val h = realH
        if (w <= 0 || h <= 0) return Float.NaN
        val r = minOf(w, h) / 2f - 1f
        val cx = w / 2f
        val cy = h / 2f
        val along = if (edge == 1 || edge == 3) w.toFloat() else h.toFloat()
        val c = (along * pos).coerceIn(0f, along.toFloat())
        return when (edge) {
            0 -> {
                val dy = (c - cy).coerceIn(-r, r)
                atan2(dy, -sqrt(r * r - dy * dy))
            }
            2 -> {
                val dy = (c - cy).coerceIn(-r, r)
                atan2(dy, sqrt(r * r - dy * dy))
            }
            1 -> {
                val dx = (c - cx).coerceIn(-r, r)
                atan2(-sqrt(r * r - dx * dx), dx)
            }
            else -> {
                val dx = (c - cx).coerceIn(-r, r)
                atan2(sqrt(r * r - dx * dx), dx)
            }
        }
    }

    /** Full-screen live preview: keeps the dent visible on the real screen edge. */
    fun setPreview(ctx: Context, keyCode: Int, on: Boolean) {
        previewOn = on
        previewKeyCode = normalize(keyCode, false)
        applyGeometry(ctx)
        val target = slots[previewKeyCode] ?: return
        val lit = on && interactive(ctx)
        for ((code, slot) in slots) {
            slot.animator.cancel()
            if (lit && code == previewKeyCode) {
                slot.view.amount = 1f
                slot.view.spring = 0f
            } else {
                slot.view.amount = 0f
            }
        }
        if (lit) {
            Log.d(TAG, "preview on code=$previewKeyCode edge=${target.view.edge} pos=${target.view.posFraction} scale=${target.view.depthScale} halfH=${target.view.halfHeightDp}")
        } else {
            Log.d(TAG, if (on) "preview waiting for screen on" else "preview off")
        }
    }

    fun syncSettings(ctx: Context) {
        applyGeometry(ctx)
        if (previewOn) {
            setPreview(ctx, previewKeyCode, true)
            return
        }
    }

    /** Re-map every key when screen orientation changes. */
    fun onRotationChanged(ctx: Context) {
        applyGeometry(ctx)
        if (previewOn) setPreview(ctx, previewKeyCode, true)
        Log.d(TAG, "rotation changed to ${rotation(ctx)}")
    }

    /** Only animate while the display is actually on (never during screen-off / wake-up). */
    private fun interactive(ctx: Context): Boolean = try {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
        pm != null && pm.isInteractive
    } catch (_: Throwable) { false }

    /** Clear in-flight animation when the display goes dark; never queue or replay. */
    fun onScreenOff() {
        for ((_, slot) in slots) slot.animator.cancel()
        Log.d(TAG, "screen off, animation cleared")
    }

    /** No deferred replay: the live preview is restored by HomeActivity.onResume. */
    fun onScreenOn(ctx: Context) {
        Log.d(TAG, "screen on")
    }

    fun press(fromPower: Boolean, ctx: Context, keyCode: Int = 0) {
        val code = normalize(keyCode, fromPower)
        activeFromPower = fromPower
        if (!interactive(ctx)) {
            Log.d(TAG, "press skipped (not interactive) code=$code")
            return
        }
        val slot = slots[code] ?: return
        applyGeometry(ctx)
        Log.d(TAG, "press code=$code edge=${slot.view.edge} pos=${slot.view.posFraction} depth=${slot.view.depthScale}")
        slot.animator.press(previewOn && code == previewKeyCode)
    }

    fun release(keyCode: Int = 0) {
        if (keyCode == 0) {
            for ((code, slot) in slots) {
                if (!previewOn || code != previewKeyCode) slot.animator.release()
            }
            return
        }
        val code = normalize(keyCode, activeFromPower)
        val slot = slots[code] ?: return
        Log.d(TAG, "release code=$code")
        slot.animator.release()
    }

    private fun normalize(code: Int, fromPower: Boolean): Int = when (code) {
        24, 115 -> 115
        25, 114 -> 114
        116, 142 -> 116
        else -> if (fromPower) 116 else 115
    }

    /** Independent length setting: power key is no longer tied to volume keys. */
    private fun dentHalfHeight(ctx: Context, fromPower: Boolean): Float =
        Settings.halfHeightFor(ctx, fromPower)

    private val windowManager: WindowManager?
        get() = service?.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
}
