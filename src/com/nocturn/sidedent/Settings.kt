package com.nocturn.sidedent

import android.content.Context
import android.util.Log
import android.view.WindowManager

/**
 * Persistent user options. Positions are fractions of screen height (0..1).
 * Live slider edits stay in memory and are flushed to disk on release, so
 * dragging never blocks the UI thread with SharedPreferences writes.
 */
object Settings {
    private const val FILE = "sidedent_v2"
    private const val LEFT = "left"
    private const val POWER_LEFT = "power_left"
    private const val POWER_ON = "power_on"
    private const val DEPTH = "depth"
    private const val POWER_DEPTH = "power_depth"
    private const val HEIGHT = "height_dp"
    private const val POWER_HEIGHT = "height_power_dp"
    private const val POS_UP = "pos_up"
    private const val POS_DOWN = "pos_down"
    private const val POS_POWER = "pos_power"
    private const val EDGE_UP = "edge_up"
    private const val EDGE_DOWN = "edge_down"
    private const val EDGE_POWER = "edge_power"
    private const val PREVIEW = "preview"
    private const val REV = "defaults_rev"
    private const val REV_NOW = 2
    private const val EDGE_REV = "edge_rev"
    private const val EDGE_REV_NOW = 3
    private const val LEN_REV = "length_rev"
    private const val LEN_REV_NOW = 1
    private const val POWER_LEN_REV = "power_length_rev"
    private const val POWER_LEN_REV_NOW = 1
    private const val WATCH_REV = "watch_rev"
    private const val WATCH_REV_NOW = 2

    private var mPreview: Boolean? = null
    private var mLeft: Boolean? = null
    private var mPowerLeft: Boolean? = null
    private var mPowerOn: Boolean? = null
    private var mDepth: Float? = null
    private var mPowerDepth: Float? = null
    private var mHalfHeight: Float? = null
    private var mPowerHalfHeight: Float? = null
    private var mPosUp: Float? = null
    private var mPosDown: Float? = null
    private var mPosPower: Float? = null
    private var mEdgeUp: Int? = null
    private var mEdgeDown: Int? = null
    private var mEdgePower: Int? = null

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** True in the tablet build (fixed at compile time; each device has its own APK). */
    @Suppress("UNUSED_PARAMETER")
    fun isTablet(ctx: Context): Boolean = BuildTarget.IS_TABLET

    /** True in the watch build (fixed at compile time; each device has its own APK). */
    @Suppress("UNUSED_PARAMETER")
    fun isWatch(ctx: Context): Boolean = BuildTarget.IS_WATCH

    /** One-time correction for older installs: Android power button is on the right. */
    fun migrate(ctx: Context) {
        val p = prefs(ctx)
        bumpLength(p)
        initPowerLength(p)
        if (p.getInt(REV, 0) < REV_NOW) {
            p.edit()
                .putBoolean(LEFT, false)
                .putBoolean(POWER_LEFT, false)
                .putFloat(POS_UP, 0.247f)
                .putInt(REV, REV_NOW)
                .apply()
            mLeft = false
            mPowerLeft = false
            mPosUp = 0.247f
            Log.d("DentV2", "defaults migrated: left=false powerLeft=false posUp=0.247")
        }
        initEdges(p, ctx)
        initWatch(p, ctx)
    }

    /** Xiaomi Watch 5: crown (114) upper-right, power (116) lower-right, round dial. */
    private fun initWatch(p: android.content.SharedPreferences, ctx: Context) {
        if (!isWatch(ctx) || p.getInt(WATCH_REV, 0) >= WATCH_REV_NOW) return
        p.edit()
            .putInt(EDGE_UP, 2).putInt(EDGE_DOWN, 2).putInt(EDGE_POWER, 2)
            .putFloat(POS_UP, 0.30f).putFloat(POS_DOWN, 0.30f).putFloat(POS_POWER, 0.68f)
            .putFloat(HEIGHT, 14f).putFloat(POWER_HEIGHT, 18f)
            .putFloat(DEPTH, 1.25f).putFloat(POWER_DEPTH, 1.35f)
            .putInt(WATCH_REV, WATCH_REV_NOW).apply()
        mEdgeUp = 2; mEdgeDown = 2; mEdgePower = 2
        mPosUp = 0.30f; mPosDown = 0.30f; mPosPower = 0.68f
        mHalfHeight = 14f; mPowerHalfHeight = 18f
        mDepth = 1.25f; mPowerDepth = 1.35f
        Log.d("DentV2", "watch defaults: crown=right 30% power=right 68% length=14/18dp depth=125/135%")
    }

    /**
     * Per-key physical edge (portrait frame: 0=left, 1=top, 2=right, 3=bottom).
     * On Xiaomi Pad 6 held landscape (rotation 90): volume -> top, power -> left.
     * That corresponds to physical volume=right, power=top in the portrait frame.
     */
    private fun initEdges(p: android.content.SharedPreferences, ctx: Context) {
        if (p.getInt(EDGE_REV, 0) >= EDGE_REV_NOW) return
        val tablet = isTablet(ctx)
        if (tablet) {
            p.edit()
                .putInt(EDGE_UP, 2).putInt(EDGE_DOWN, 2).putInt(EDGE_POWER, 1)
                .putFloat(POS_UP, 0.095f).putFloat(POS_DOWN, 0.135f).putFloat(POS_POWER, 0.88f)
                .putFloat(HEIGHT, 18f).putFloat(POWER_HEIGHT, 30f)
                .putInt(EDGE_REV, EDGE_REV_NOW).apply()
            mEdgeUp = 2; mEdgeDown = 2; mEdgePower = 1
            mPosUp = 0.095f; mPosDown = 0.135f; mPosPower = 0.88f
            mHalfHeight = 18f; mPowerHalfHeight = 30f
            Log.d("DentV2", "tablet defaults: vol=top power=left")
        } else {
            val vl = if (p.getBoolean(LEFT, false)) 0 else 2
            val pl = if (p.getBoolean(POWER_LEFT, false)) 0 else 2
            p.edit()
                .putInt(EDGE_UP, vl).putInt(EDGE_DOWN, vl).putInt(EDGE_POWER, pl)
                .putInt(EDGE_REV, EDGE_REV_NOW).apply()
            mEdgeUp = vl; mEdgeDown = vl; mEdgePower = pl
            Log.d("DentV2", "phone edges: vol=$vl power=$pl")
        }
    }

    /** One-time +35% length increase that preserves the user's prior adjustment. */
    private fun bumpLength(p: android.content.SharedPreferences) {
        if (p.getInt(LEN_REV, 0) >= LEN_REV_NOW) return
        val old = p.getFloat(HEIGHT, 15f)
        val next = (old * 1.35f).coerceIn(6f, 60f)
        p.edit().putFloat(HEIGHT, next).putInt(LEN_REV, LEN_REV_NOW).apply()
        mHalfHeight = next
        Log.d("DentV2", "length bumped $old -> $next")
    }

    /** Give the power key its own stored length, no longer tied to volume keys. */
    private fun initPowerLength(p: android.content.SharedPreferences) {
        if (p.getInt(POWER_LEN_REV, 0) >= POWER_LEN_REV_NOW) return
        val vol = p.getFloat(HEIGHT, 20f)
        val power = vol.coerceIn(5f, 60f)
        p.edit().putFloat(POWER_HEIGHT, power).putInt(POWER_LEN_REV, POWER_LEN_REV_NOW).apply()
        mPowerHalfHeight = power
        Log.d("DentV2", "power length independent: $power")
    }

    fun preview(ctx: Context): Boolean = mPreview ?: prefs(ctx).getBoolean(PREVIEW, true).also { mPreview = it }
    fun setPreview(ctx: Context, v: Boolean) {
        mPreview = v
        prefs(ctx).edit().putBoolean(PREVIEW, v).apply()
    }

    fun powerOn(ctx: Context): Boolean = mPowerOn ?: prefs(ctx).getBoolean(POWER_ON, true).also { mPowerOn = it }
    fun setPowerOn(ctx: Context, v: Boolean, persist: Boolean = true) {
        mPowerOn = v
        if (persist) prefs(ctx).edit().putBoolean(POWER_ON, v).apply()
    }

    /** Depth multiplier for volume / crown keys, 0.3 .. 2.0, default 1.0 */
    fun depth(ctx: Context): Float = mDepth ?: prefs(ctx).getFloat(DEPTH, 1.0f).also { mDepth = it }
    fun setDepth(ctx: Context, v: Float, persist: Boolean = true) {
        val c = v.coerceIn(0.3f, 2.0f)
        mDepth = c
        if (persist) prefs(ctx).edit().putFloat(DEPTH, c).apply()
    }

    /** Independent power-key depth multiplier, no longer tied to crown/volume. */
    fun powerDepth(ctx: Context): Float =
        mPowerDepth ?: prefs(ctx).getFloat(POWER_DEPTH, depth(ctx)).also { mPowerDepth = it }

    fun setPowerDepth(ctx: Context, v: Float, persist: Boolean = true) {
        val c = v.coerceIn(0.3f, 2.0f)
        mPowerDepth = c
        if (persist) prefs(ctx).edit().putFloat(POWER_DEPTH, c).apply()
    }

    fun depthFor(ctx: Context, fromPower: Boolean): Float =
        if (fromPower) powerDepth(ctx) else depth(ctx)

    /** Half-height in dp, 5 .. 60, default 20 */
    fun halfHeightDp(ctx: Context): Float = mHalfHeight ?: prefs(ctx).getFloat(HEIGHT, 20f).also { mHalfHeight = it }
    fun setHalfHeightDp(ctx: Context, v: Float, persist: Boolean = true) {
        val c = v.coerceIn(5f, 60f)
        mHalfHeight = c
        if (persist) prefs(ctx).edit().putFloat(HEIGHT, c).apply()
    }

    /** Independent power-key half-height in dp, 5 .. 60, default 20. */
    fun powerHalfHeightDp(ctx: Context): Float =
        mPowerHalfHeight ?: prefs(ctx).getFloat(POWER_HEIGHT, 20f).also { mPowerHalfHeight = it }

    fun setPowerHalfHeightDp(ctx: Context, v: Float, persist: Boolean = true) {
        val c = v.coerceIn(5f, 60f)
        mPowerHalfHeight = c
        if (persist) prefs(ctx).edit().putFloat(POWER_HEIGHT, c).apply()
    }

    fun halfHeightFor(ctx: Context, fromPower: Boolean): Float =
        if (fromPower) powerHalfHeightDp(ctx) else halfHeightDp(ctx)

    fun posUp(ctx: Context): Float = mPosUp ?: prefs(ctx).getFloat(POS_UP, 0.247f).also { mPosUp = it }
    fun setPosUp(ctx: Context, v: Float, persist: Boolean = true) {
        val c = v.coerceIn(0.05f, 0.95f)
        mPosUp = c
        if (persist) prefs(ctx).edit().putFloat(POS_UP, c).apply()
    }

    fun posDown(ctx: Context): Float = mPosDown ?: prefs(ctx).getFloat(POS_DOWN, 0.30f).also { mPosDown = it }
    fun setPosDown(ctx: Context, v: Float, persist: Boolean = true) {
        val c = v.coerceIn(0.05f, 0.95f)
        mPosDown = c
        if (persist) prefs(ctx).edit().putFloat(POS_DOWN, c).apply()
    }

    fun posPower(ctx: Context): Float = mPosPower ?: prefs(ctx).getFloat(POS_POWER, 0.40f).also { mPosPower = it }
    fun setPosPower(ctx: Context, v: Float, persist: Boolean = true) {
        val c = v.coerceIn(0.05f, 0.95f)
        mPosPower = c
        if (persist) prefs(ctx).edit().putFloat(POS_POWER, c).apply()
    }

    fun posFor(ctx: Context, keyCode: Int, fromPower: Boolean): Float = when (keyCode) {
        24, 115 -> posUp(ctx)
        25, 114 -> posDown(ctx)
        116, 142 -> posPower(ctx)
        else -> if (fromPower) posPower(ctx) else posUp(ctx)
    }

    /** Backward-compatible aliases for the two left/right switches in the UI. */
    fun left(ctx: Context): Boolean = edgeFor(ctx, 115) == 0 && edgeFor(ctx, 114) == 0
    fun setLeft(ctx: Context, v: Boolean, persist: Boolean = true) {
        val e = if (v) 0 else 2
        setEdge(ctx, 115, e, persist)
        setEdge(ctx, 114, e, persist)
        mLeft = v
        if (persist) prefs(ctx).edit().putBoolean(LEFT, v).apply()
    }

    fun powerLeft(ctx: Context): Boolean = edgeFor(ctx, 116) == 0
    fun setPowerLeft(ctx: Context, v: Boolean, persist: Boolean = true) {
        setEdge(ctx, 116, if (v) 0 else 2, persist)
        mPowerLeft = v
        if (persist) prefs(ctx).edit().putBoolean(POWER_LEFT, v).apply()
    }

    fun edgeFor(ctx: Context, keyCode: Int): Int = when (keyCode) {
        24, 115 -> mEdgeUp ?: prefs(ctx).getInt(EDGE_UP, 2).also { mEdgeUp = it }
        25, 114 -> mEdgeDown ?: prefs(ctx).getInt(EDGE_DOWN, 2).also { mEdgeDown = it }
        116, 142 -> mEdgePower ?: prefs(ctx).getInt(EDGE_POWER, 2).also { mEdgePower = it }
        else -> 2
    }.coerceIn(0, 3)

    fun setEdge(ctx: Context, keyCode: Int, edge: Int, persist: Boolean = true) {
        val e = edge.coerceIn(0, 3)
        val key = when (keyCode) {
            24, 115 -> { mEdgeUp = e; EDGE_UP }
            25, 114 -> { mEdgeDown = e; EDGE_DOWN }
            116, 142 -> { mEdgePower = e; EDGE_POWER }
            else -> return
        }
        if (persist) prefs(ctx).edit().putInt(key, e).apply()
    }

    /** Map a physical edge (portrait frame) to the current display edge. */
    fun mapEdge(physical: Int, rotation: Int): Int = when (Math.floorMod(rotation, 4)) {
        1 -> intArrayOf(3, 0, 1, 2)[physical]
        2 -> intArrayOf(2, 3, 0, 1)[physical]
        3 -> intArrayOf(1, 2, 3, 0)[physical]
        else -> physical
    }

    /** Whether the along-edge fraction reverses under this rotation. */
    fun flipPos(physical: Int, rotation: Int): Boolean = when (Math.floorMod(rotation, 4)) {
        1 -> physical == 1 || physical == 3
        2 -> true
        3 -> physical == 0 || physical == 2
        else -> false
    }

    fun rotation(ctx: Context): Int = try {
        @Suppress("DEPRECATION")
        (ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
    } catch (_: Throwable) { 0 }

    /** Slider value in current screen coordinates (direction always matches the display). */
    fun uiPos(ctx: Context, keyCode: Int): Float {
        val p = posFor(ctx, keyCode, keyCode == 116 || keyCode == 142)
        return if (flipPos(edgeFor(ctx, keyCode), rotation(ctx))) 1f - p else p
    }

    fun setUiPos(ctx: Context, keyCode: Int, v: Float, persist: Boolean = true) {
        val p = if (flipPos(edgeFor(ctx, keyCode), rotation(ctx))) 1f - v else v
        when (keyCode) {
            115 -> setPosUp(ctx, p, persist)
            114 -> setPosDown(ctx, p, persist)
            116, 142 -> setPosPower(ctx, p, persist)
        }
    }
}
