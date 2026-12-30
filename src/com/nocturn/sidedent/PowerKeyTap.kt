package com.nocturn.sidedent

import android.os.Binder
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Parcel
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Executed by Shizuku in shell/root identity. Reads raw evdev records from /dev/input
 * to catch KEY_POWER down/up, which Android never delivers to AccessibilityService.
 * Tracks each key independently so two keys pressed together both animate.
 */
class PowerKeyTap : Binder() {

    companion object {
        const val REGISTER = 1
        const val UNREGISTER = 2
        const val REBIND = 3
        const val ROTARY = 4
        const val DESTROY = 16777115
        const val DOWN = 1
        const val UP = 0

        private const val TAG = "DentV2"
        private const val EV_KEY = 1
        private const val EV_REL = 2
        private const val REL_WHEEL = 0
        // struct input_event size depends on the *process* time_t width:
        // 64-bit -> 24 bytes (type@16, code@18, value@20)
        // 32-bit (e.g. Wear OS armeabi-v7a) -> 16 bytes (type@8, code@10, value@12)
        private val IS64 = android.os.Process.is64Bit()
        private const val RECORD64 = 24
        private const val RECORD32 = 16
        private val RECORD = if (IS64) RECORD64 else RECORD32
        private val OFF_TYPE = if (IS64) 16 else 8
        private val OFF_CODE = OFF_TYPE + 2
        private val OFF_VALUE = OFF_TYPE + 4
        // Linux evdev codes: KEY_VOLUMEDOWN=114, KEY_VOLUMEUP=115,
        // KEY_POWER=116, KEY_SLEEP=142. Nothing else (no back / home / menu).
        private val KEY_CODES = intArrayOf(114, 115, 116, 142)
        private const val PKG = BuildTarget.PACKAGE
        private const val A11Y = BuildTarget.A11Y
    }

    private val stopped = AtomicBoolean(false)
    private val readers = ArrayList<Thread>()
    private var callback: Messenger? = null
    private val downAt = HashMap<Int, Long>()
    private val lastDown = HashMap<Int, Long>()
    private var deathRecipient: IBinder.DeathRecipient? = null

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            REGISTER -> {
                val cb = Messenger(data.readStrongBinder())
                synchronized(this) {
                    // Keep exactly one death recipient: duplicate registrations
                    // used to fire several simultaneous rebinds after cleanup.
                    val old = callback
                    val dr = deathRecipient
                    if (old != null && dr != null) {
                        try { old.binder.unlinkToDeath(dr, 0) } catch (_: Throwable) {}
                    }
                    callback = cb
                    val ndr = IBinder.DeathRecipient { reviveHost() }
                    try { cb.binder.linkToDeath(ndr, 0); deathRecipient = ndr } catch (_: Throwable) {}
                }
                start()
                reply?.writeInt(1)
                return true
            }
            UNREGISTER -> {
                stop()
                reply?.writeInt(1)
                return true
            }
            REBIND -> {
                rebindA11y()
                reply?.writeInt(1)
                return true
            }
            DESTROY -> {
                stop()
                System.exit(0)
                return true
            }
            else -> return super.onTransact(code, data, reply, flags)
        }
    }

    private fun start() {
        if (readers.isNotEmpty()) return
        stopped.set(false)
        val all = File("/dev/input").listFiles { _, name ->
            name.startsWith("event") && name.drop(5).all(Char::isDigit)
        }?.sortedBy { it.name } ?: emptyList()
        // On tablets, external keyboards / consumer controls also declare VOLUME/POWER
        // keys; only watch devices whose EV_KEY set is limited to the physical keys.
        val physical = all.filter { dev ->
            val info = sh("getevent -il ${dev.path}")
            alwaysPhysical.any { info.contains(it) } || isPhysicalKeyDevice(info)
        }
        val devices = if (physical.isNotEmpty()) physical else all
        Log.d(TAG, "evdev devices=${devices.map { it.name }} (of ${all.size}) physical=${physical.size} record=$RECORD is64=$IS64")
        for (dev in devices) {
            val t = Thread({ read(dev) }, "dent-evdev-${dev.name}").apply { isDaemon = true }
            readers.add(t)
            t.start()
        }
        Thread({
            while (!stopped.get()) {
                Thread.sleep(400)
                synchronized(this) {
                    val now = SystemClock.uptimeMillis()
                    val stuck = downAt.filter { now - it.value > 6000 }.map { it.key }
                    for (code in stuck) {
                        downAt.remove(code)
                        notify(UP, code)
                    }
                }
            }
        }, "dent-watchdog").apply { isDaemon = true }.start()
        // Shell-identity guard: one-tap cleanup / force-stop removes the
        // accessibility binding and kills the host process. Re-write the
        // secure setting so system_server rebinds the service automatically.
        Thread({
            while (!stopped.get()) {
                try {
                    Thread.sleep(2500)
                    if (stopped.get()) break
                    val cur = sh("settings get secure enabled_accessibility_services").trim()
                    val enabled = sh("settings get secure accessibility_enabled").trim()
                    val host = sh("pidof $PKG").trim()
                    if (cur.contains(A11Y) && enabled == "1" && host.isNotEmpty()) continue
                    guardedRebind()
                    Log.d(TAG, "guard rebind a11y host=${host.isEmpty()}")
                } catch (_: Throwable) {}
            }
        }, "dent-guard").apply { isDaemon = true }.start()
        // Shell identity: put our app in Doze / background-execution whitelists.
        Thread({ harden() }, "dent-harden").apply { isDaemon = true }.start()
    }

    private val physicalKeyNames = setOf(
        "KEY_VOLUMEDOWN", "KEY_VOLUMEUP", "KEY_POWER", "KEY_SLEEP"
    )
    /** Known physical key devices on phone / tablet / watch; never filter these out. */
    private val alwaysPhysical = listOf("mgpio-keys", "qpnp_pon", "gpio-keys")

    /** True when the device only exposes the three physical side keys. */
    private fun isPhysicalKeyDevice(out: String): Boolean {
        var inKey = false
        for (raw in out.lines()) {
            val line = raw.trim()
            if (line.startsWith("KEY (")) {
                inKey = true
                if (!allowedNames(line.substringAfter(':', ""))) return false
                continue
            }
            if (!inKey) continue
            if (line.startsWith("KEY_")) {
                if (!allowedNames(line)) return false
            } else if (line.startsWith("EV_") || line.startsWith("REL") ||
                line.startsWith("ABS") || line.startsWith("MSC") ||
                line.startsWith("LED") || line.startsWith("name:")
            ) {
                break
            }
        }
        // getevent output can be transiently empty; KEY_CODES still guards reads.
        return true
    }

    private fun allowedNames(s: String): Boolean {
        for (tok in s.split(Regex("\\s+"))) {
            if (tok.startsWith("KEY_") && tok !in physicalKeyNames) return false
        }
        return true
    }

    private fun stop() {
        stopped.set(true)
        readers.forEach { try { it.interrupt() } catch (_: Throwable) {} }
        readers.clear()
        synchronized(this) {
            downAt.clear()
            val cb = callback
            val dr = deathRecipient
            if (cb != null && dr != null) {
                try { cb.binder.unlinkToDeath(dr, 0) } catch (_: Throwable) {}
            }
            deathRecipient = null
            callback = null
        }
    }

    private fun read(dev: File) {
        var stream: FileInputStream? = null
        try {
            stream = FileInputStream(dev)
            val buf = ByteArray(RECORD)
            while (!stopped.get()) {
                var off = 0
                while (off < RECORD) {
                    val n = stream.read(buf, off, RECORD - off)
                    if (n < 0) return
                    off += n
                }
                val evType = u16(buf, OFF_TYPE)
                if (evType == EV_REL) {
                    // Wear OS rotary crown emits REL_WHEEL; forward raw ticks to
                    // the foreground settings UI so crown scrolling works reliably.
                    if (u16(buf, OFF_CODE) == REL_WHEEL) {
                        val delta = i32(buf, OFF_VALUE)
                        if (delta != 0) notifyRotary(delta)
                    }
                    continue
                }
                if (evType != EV_KEY) continue
                val code = u16(buf, OFF_CODE)
                if (code !in KEY_CODES) continue
                val value = i32(buf, OFF_VALUE)
                Log.d(TAG, "evdev key dev=${dev.name} code=$code value=$value")
                synchronized(this) {
                    val now = SystemClock.uptimeMillis()
                    if (value == 1) {
                        // Per-key debounce: a second key pressed at the same time
                        // is never blocked by the first key's state.
                        if (!downAt.containsKey(code) && now - (lastDown[code] ?: 0L) > 50) {
                            downAt[code] = now
                            lastDown[code] = now
                            notify(DOWN, code)
                        }
                    } else if (value == 0 && downAt.remove(code) != null) {
                        notify(UP, code)
                    }
                }
            }
        } catch (_: Throwable) {
        } finally {
            try { stream?.close() } catch (_: Throwable) {}
        }
    }

    private fun notify(what: Int, keyCode: Int) {
        val cb = callback ?: return
        try { cb.send(Message.obtain(null, what, keyCode, 0)) }
        catch (_: RemoteException) { callback = null }
    }

    private fun notifyRotary(delta: Int) {
        val cb = callback ?: return
        try { cb.send(Message.obtain(null, ROTARY, delta, 0)) }
        catch (_: RemoteException) { callback = null }
    }

    /** Called when the main process is killed by one-tap cleanup: rebind a11y. */
    private fun reviveHost() {
        if (stopped.get()) return
        Thread({
            try { guardedRebind(); Log.d(TAG, "revive host via shell") }
            catch (t: Throwable) { Log.w(TAG, "revive failed", t) }
        }, "dent-revive").apply { isDaemon = true }.start()
    }

    private val guardLock = Any()
    @Volatile private var lastRebind = 0L

    /** Coalesce guard / death-recipient rebinds so system_server rebinds only once. */
    private fun guardedRebind() {
        synchronized(guardLock) {
            val now = SystemClock.uptimeMillis()
            if (now - lastRebind < 4000L) return
            lastRebind = now
            rebindA11y()
        }
    }

    /** Shell side: restore the accessibility binding so system_server rebinds us. */
    private fun rebindA11y() {
        val cur = sh("settings get secure enabled_accessibility_services").trim()
        if (!cur.contains(A11Y)) {
            val next = if (cur.isEmpty() || cur == "null") A11Y else "$cur:$A11Y"
            sh("settings put secure enabled_accessibility_services '$next'")
        } else {
            // Re-write to force system_server to rebind the killed service.
            val kept = cur.split(':').filter { it.isNotBlank() && !it.contains(PKG) }.joinToString(":")
            sh("settings put secure enabled_accessibility_services '$kept'")
            sh("settings put secure enabled_accessibility_services '$cur'")
        }
        sh("settings put secure accessibility_enabled 1")
        harden()
    }

    private fun harden() {
        sh("cmd deviceidle whitelist +$PKG")
        sh("cmd appops set $PKG RUN_IN_BACKGROUND allow")
        sh("cmd appops set $PKG RUN_ANY_IN_BACKGROUND allow")
        sh("am set-standby-bucket $PKG active")
    }

    private fun sh(cmd: String): String = try {
        val p = ProcessBuilder("sh", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().use { it.readText() }
        p.waitFor()
        out.trim()
    } catch (_: Throwable) { "" }

    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8)
    private fun i32(b: ByteArray, i: Int) =
        (b[i].toInt() and 0xff) or ((b[i + 1].toInt() and 0xff) shl 8) or
            ((b[i + 2].toInt() and 0xff) shl 16) or ((b[i + 3].toInt() and 0xff) shl 24)
}
