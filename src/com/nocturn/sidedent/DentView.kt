package com.nocturn.sidedent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * HyperOS 4 "soft glass" side-button flex.
 *
 * The outermost vertical line at the physical screen edge stays pinned to the
 * bezel and pure black. On press, the recess grows *inward* from that edge
 * (depth driven by [amount]) while the upper/lower ends stretch and rebound
 * elastically ([spring]) — never a whole shape sliding in from the side.
 * Glass optics wrap the entire contour with fixed physical thickness.
 */
class DentView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Display edge: 0=left, 1=top, 2=right, 3=bottom. */
    var edge: Int = 2
        set(value) { field = value.coerceIn(0, 3); invalidate() }

    /** Center of the flex along [edge] as a fraction of that edge's length. */
    var posFraction: Float = 0.22f
        set(value) { field = value.coerceIn(0.02f, 0.98f); invalidate() }

    var depthScale: Float = 1.0f
        set(value) { field = value.coerceIn(0.3f, 2.0f); invalidate() }

    /** Half-length of the dent in dp; power key uses a longer variant. */
    var halfHeightDp: Float = 20f
        set(value) { field = value.coerceIn(5f, 90f); invalidate() }

    /** Real display density, supplied by [DentLayer] when the overlay is created. */
    var pixelDensity: Float = 1f
        set(value) { field = value; invalidate() }

    /**
     * Outward radius angle (radians, screen coordinates) of the dent center on a
     * circular dial. NaN means a rectangular screen (flat edge placement).
     */
    var arcAngleRad: Float = Float.NaN
        set(value) { field = value; invalidate() }

    /**
     * Radial offset of the dent's outer edge from the circular bezel.
     * Slightly negative pushes it past the clip so the black recess starts
     * flush at the real screen edge instead of floating inside the dial.
     */
    var roundInsetPx: Float = 0f
        set(value) { field = value.coerceAtLeast(-6f); invalidate() }

    /** Opaque black recess for watch faces, whose dark background would otherwise show through. */
    var solidBlack: Boolean = false
        set(value) { field = value; invalidate() }

    /** Display rotation last applied by [DentLayer]; checked on every draw so a
     *  missed configuration change can never leave the dent on the old edge. */
    var appliedRotation: Int = -1

    /** 0 = flat, 1 = pressed; slight overshoot allowed for the spring press. */
    var amount: Float = 0f
        set(value) { field = value.coerceIn(0f, 1.1f); invalidate() }

    /** Elastic flex at the top/bottom ends: >0 stretches, <0 contracts. */
    var spring: Float = 0f
        set(value) { field = value.coerceIn(-1.2f, 1.3f); invalidate() }

    private var cache: Bitmap? = null
    private var pixels: IntArray? = null
    private var cacheW = 0
    private var cacheH = 0
    private var cachedD = Float.NaN
    private var cachedHalfH = Float.NaN
    private var cachedEdge = -1
    private var cachedDepth = Float.NaN
    private var cachedAmount = Float.NaN
    private var cachedSpring = Float.NaN
    private var cachedSolid = false
    private val blitPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val k = amount
        if (k <= 0.002f || width <= 0 || height <= 0) return

        // Self-correct if the display rotated without a configuration callback.
        if (appliedRotation >= 0 && appliedRotation != Settings.rotation(context)) {
            DentLayer.onRotationChanged(context)
            return
        }

        val d = if (pixelDensity > 0f) pixelDensity else resources.displayMetrics.density
        val w = (14.0f * d).toInt().coerceAtLeast(16)
        // Fixed maximum height absorbs the elastic stretch without reallocating.
        val h = (halfHeightDp * d * 0.92f * 2.35f).toInt().coerceAtLeast(8)

        if (cache == null || cacheW != w || cacheH != h ||
            cachedD != d || cachedHalfH != halfHeightDp || cachedEdge != edge ||
            cachedDepth != depthScale || cachedAmount != k || cachedSpring != spring ||
            cachedSolid != solidBlack
        ) {
            if (cacheW != w || cacheH != h || cache == null) {
                cache = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                pixels = IntArray(w * h)
                cacheW = w
                cacheH = h
            }
            val buf = pixels ?: return
            // Render once in the left-edge frame, then place on any of the four edges.
            renderPixels(buf, w, h, d, k, spring, true)
            cache?.setPixels(buf, 0, w, 0, 0, w, h)
            cachedD = d
            cachedHalfH = halfHeightDp
            cachedEdge = edge
            cachedDepth = depthScale
            cachedAmount = k
            cachedSpring = spring
            cachedSolid = solidBlack
        }

        val bmp = cache ?: return
        val along = if (edge == 1 || edge == 3) width else height
        val start = along * posFraction - cacheH / 2f
        blitPaint.alpha = 255
        val inset = roundInsetPx
        val angle = arcAngleRad
        val radius = minOf(width, height) / 2f - 1f
        if (!angle.isNaN() && radius > 0f) {
            // Circular dial: the dent's depth axis follows the radius toward the
            // center, so its long axis is tangent to the arc (perpendicular to R).
            val rr = (radius - inset).coerceAtLeast(1f)
            val px = width / 2f + rr * kotlin.math.cos(angle)
            val py = height / 2f + rr * kotlin.math.sin(angle)
            canvas.save()
            canvas.translate(px, py)
            canvas.rotate((Math.toDegrees(angle.toDouble()) + 180.0).toFloat())
            canvas.drawBitmap(bmp, 0f, -cacheH / 2f, blitPaint)
            canvas.restore()
            return
        }
        when (edge) {
            0 -> canvas.drawBitmap(bmp, inset, start, blitPaint) // left
            1 -> { // top: rotate 90deg so inward points down; along-edge is reversed
                canvas.save()
                canvas.rotate(90f)
                canvas.drawBitmap(bmp, inset, -(start + cacheH), blitPaint)
                canvas.restore()
            }
            2 -> { // right
                canvas.save()
                canvas.translate(width.toFloat() - inset, 0f)
                canvas.scale(-1f, 1f)
                canvas.drawBitmap(bmp, 0f, start, blitPaint)
                canvas.restore()
            }
            else -> { // bottom: rotate -90deg so inward points up
                canvas.save()
                canvas.translate(0f, height.toFloat())
                canvas.rotate(-90f)
                canvas.drawBitmap(bmp, inset, start, blitPaint)
                canvas.restore()
            }
        }
    }

    /** Rebuilds ~6k pixels in-place, once per animation frame (<1ms). */
    private fun renderPixels(pixels: IntArray, w: Int, h: Int, d: Float, press: Float, flex: Float, left: Boolean) {
        pixels.fill(0)

        val flexC = flex.coerceIn(-1.2f, 1.3f)
        val halfH = halfHeightDp * d * 0.92f * (1f + 0.075f * flexC)
        val cy = h / 2f
        val top = cy - halfH
        val span = halfH * 2f
        val shoulderRatio = if (solidBlack) (0.24f * (1f - 0.15f * flexC)).coerceIn(0.16f, 0.30f)
        else (0.38f * (1f - 0.18f * flexC)).coerceIn(0.26f, 0.46f)

        val inward = if (left) 1f else -1f
        val edgeX = if (left) 0f else w.toFloat()
        val bezel = 0.55f * d
        val darkDepth = 2.8f * d * depthScale * (0.55f * press + 0.45f * press * press)
        val innerEdge = edgeX + inward * (bezel + darkDepth)
        val pressFade = smootherstep((press / 0.32f).coerceIn(0f, 1f)) *
            (0.45f + 0.55f * min(press, 1f))
        val outerAlpha = (if (solidBlack) 1f else 0.62f + 0.18f * min(depthScale, 1.5f)) * pressFade
        val midAlpha = (if (solidBlack) 1f else 0.48f + 0.14f * min(depthScale, 1.5f)) * pressFade
        val glassScale = smootherstep((press / 0.32f).coerceIn(0f, 1f)) *
            (0.55f + 0.45f * min(press, 1f))
        val eps = 0.5f / span

        val y0 = top.toInt().coerceAtLeast(0)
        val y1 = (top + span).toInt().coerceAtMost(h - 1)
        for (y in y0..y1) {
            val t = ((y + 0.5f - top) / span).coerceIn(0f, 1f)
            val xb = edgeX + inward * (bezel + darkDepth * profile(t, shoulderRatio))
            val slope = abs(darkDepth * (
                profile((t + eps).coerceIn(0f, 1f), shoulderRatio) -
                profile((t - eps).coerceIn(0f, 1f), shoulderRatio)
            ))
            val tilt = 0.65f * slope
            val cosT = (1f / sqrt(1f + tilt * tilt)).coerceAtLeast(0.42f)
            val vm = if (solidBlack) vMaskSolid(t) else vMask(t)
            val ef = edgeFade(t)
            val row = y * w

            for (x in 0 until w) {
                val u = ((x - xb) / inward) * cosT

                var ab = 0f
                val inRecess = if (left) x <= xb else x >= xb
                if (inRecess) {
                    val f = ((x - edgeX) / (innerEdge - edgeX)).coerceIn(0f, 1f)
                    ab = (if (f < 0.62f) {
                        outerAlpha + (midAlpha - outerAlpha) * (f / 0.62f)
                    } else {
                        val inner = midAlpha * if (solidBlack) 0.88f else 0.35f
                        midAlpha + (inner - midAlpha) * ((f - 0.62f) / 0.38f)
                    }) * vm * smootherstep((-u / (0.85f * d)).coerceIn(0f, 1f))
                }

                var ag = 0f
                var cr = 0f
                var cg = 0f
                var cb = 0f
                if (abs(x - edgeX) >= bezel) {
                    val rim = bell(u, 0.00f * d, 0.85f * d, 1.15f * d) * 0.042f
                    val ref = bell(u, 0.65f * d, 2.00f * d, 2.60f * d) * 0.135f
                    val dif = bell(u, 2.20f * d, 3.50f * d, 5.00f * d) * 0.048f
                    val ins = bell(u, -0.95f * d, 0.90f * d, 1.10f * d) * 0.032f
                    val tot = rim + ref + dif + ins
                    if (tot > 0f) {
                        ag = min(if (solidBlack) 0.20f else 0.28f, tot) * ef * glassScale *
                            (if (solidBlack) 0.72f else 1f)
                        cr = (rim * 226f + ref * 232f + dif * 245f + ins * 202f) / tot
                        cg = (rim * 238f + ref * 241f + dif * 247f + ins * 216f) / tot
                        cb = (rim * 252f + ref * 253f + dif * 250f + ins * 234f) / tot
                    }
                }

                val ao = ag + ab * (1f - ag)
                if (ao <= 0.002f) continue
                val r = (cr * ag) / ao
                val g = (cg * ag) / ao
                val b = (cb * ag + 2f * ab * (1f - ag)) / ao
                pixels[row + x] = Color.argb(
                    (ao * 255f).toInt().coerceIn(0, 255),
                    r.toInt().coerceIn(0, 255),
                    g.toInt().coerceIn(0, 255),
                    b.toInt().coerceIn(0, 255)
                )
            }
        }
    }

    private fun bell(u: Float, center: Float, leftSpan: Float, rightSpan: Float): Float {
        val span = if (u < center) leftSpan else rightSpan
        if (span <= 0f) return 0f
        val q = abs(u - center) / span
        if (q >= 1f) return 0f
        val v = 1f - q * q
        return v * v
    }

    private fun vMask(t: Float): Float = when {
        t < 0.26f -> smootherstep(t / 0.26f)
        t > 0.74f -> smootherstep((1f - t) / 0.26f)
        else -> 1f
    }

    private fun vMaskSolid(t: Float): Float = when {
        t < 0.16f -> smootherstep(t / 0.16f)
        t > 0.84f -> smootherstep((1f - t) / 0.16f)
        else -> 1f
    }

    private fun edgeFade(t: Float): Float {
        val tip = 0.14f
        return when {
            t < tip -> smootherstep(t / tip)
            t > 1f - tip -> smootherstep((1f - t) / tip)
            else -> 1f
        }
    }

    private fun profile(t: Float, shoulder: Float): Float = when {
        t < shoulder -> smootherstep(t / shoulder)
        t > 1f - shoulder -> smootherstep((1f - t) / shoulder)
        else -> 1f
    }

    private fun smootherstep(v: Float): Float {
        val x = v.coerceIn(0f, 1f)
        return x * x * x * (x * (x * 6f - 15f) + 10f)
    }
}
