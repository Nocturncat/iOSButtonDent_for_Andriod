package com.nocturn.sidedent

import android.os.SystemClock
import android.view.Choreographer
import kotlin.math.abs
import kotlin.math.min

/**
 * iOS 18 style side-button feedback: the black bezel gently bulges inward over
 * the display as soon as the key goes down, holds for as long as the key is
 * held, and eases back smoothly on release.
 *
 * Elegance comes from continuous, restrained motion: full depth on the key-down
 * frame (same instant as the in-app preview), a light elastic give at the ends,
 * and a smooth ~135ms near-critically damped release with no harsh snap.
 */
class DentAnimator(private val render: (Float, Float) -> Unit) {

    private val choreographer = Choreographer.getInstance()
    private val frameCallback = Choreographer.FrameCallback { _ -> tick(SystemClock.uptimeMillis()) }

    // Critically damped depth spring: soft, continuous, no hard snap.
    private val depthK = 2100f
    private val depthC = 92f
    // Lightly underdamped end flex: a subtle elastic give, ~4% rebound.
    private val flexK = 2600f
    private val flexC = 72f

    private var amount = 0f
    private var velocity = 0f
    private var flex = 0f
    private var flexVelocity = 0f
    private var rest = 0f
    private var target = 0f
    private var lastTime = 0L
    private var pressTime = 0L
    private var pendingRelease = false
    private var running = false

    companion object {
        /** A quick tap gets ~3 frames of full depth before easing back. */
        private const val MIN_HOLD_MS = 45L
    }

    /** [previewMode] keeps the dent visible while still breathing on press. */
    fun press(previewMode: Boolean = false) {
        rest = if (previewMode) 1f else 0f
        target = 1f // held key: the bulge persists until release
        pressTime = SystemClock.uptimeMillis()
        pendingRelease = false
        // Full depth on the very frame the key goes down — identical to the
        // in-app live preview, so outside response is never slower.
        amount = if (previewMode) 1.04f else 1.0f
        velocity = 0f
        flex = 0.38f
        flexVelocity = 0f
        render(amount, flex)
        start()
    }

    fun release() {
        if (rest > 0.5f) return // preview mode stays visible
        if (amount <= 0.001f && flex <= 0.001f) return
        // Quick taps often deliver DOWN/UP within the same millisecond; let the
        // press finish its short glide before easing back instead of snapping off.
        if (SystemClock.uptimeMillis() - pressTime < MIN_HOLD_MS) {
            pendingRelease = true
            start()
            return
        }
        doRelease()
    }

    private fun doRelease() {
        target = 0f
        // Only a whisper of inward contraction; the spring does the rest.
        flexVelocity -= 6f
        start()
    }

    fun cancel() {
        running = false
        choreographer.removeFrameCallback(frameCallback)
        pendingRelease = false
        rest = 0f
        amount = 0f
        velocity = 0f
        flex = 0f
        flexVelocity = 0f
        render(0f, 0f)
    }

    private fun start() {
        if (running) return
        lastTime = SystemClock.uptimeMillis()
        running = true
        choreographer.postFrameCallback(frameCallback)
    }

    private fun tick(now: Long) {
        if (!running) return
        if (pendingRelease && now - pressTime >= MIN_HOLD_MS) {
            pendingRelease = false
            doRelease()
        }
        val frameDt = min((now - lastTime).toFloat() / 1000f, 0.04f)
        lastTime = now

        // Fixed sub-steps keep the springs stable regardless of frame rate.
        val steps = maxOf(1, (frameDt / 0.002f).toInt())
        val h = frameDt / steps
        repeat(steps) {
            val a = depthK * (target - amount) - depthC * velocity
            velocity += a * h
            amount += velocity * h

            val fa = flexK * (0f - flex) - flexC * flexVelocity
            flexVelocity += fa * h
            flex += flexVelocity * h
        }

        if (amount < 0f) amount = 0f
        render(amount, flex)

        val settled = abs(amount - target) < 0.004f && abs(velocity) < 0.06f &&
            abs(flex) < 0.004f && abs(flexVelocity) < 0.06f
        if (settled && !pendingRelease) {
            running = false
            amount = target
            flex = 0f
            velocity = 0f
            flexVelocity = 0f
            render(amount, flex)
        } else {
            choreographer.postFrameCallback(frameCallback)
        }
    }
}
