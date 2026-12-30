package com.nocturn.sidedent

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Messenger
import android.os.Parcel
import android.util.Log
import rikka.shizuku.Shizuku

/** Main-process Shizuku client; forwards power-key down/up to [DentLayer]. */
object PowerBridge {
    const val PERMISSION_REQUEST = 3107
    private const val TAG = "DentV2"

    private var app: Context? = null
    private var wantRunning = false
    private var bound = false
    private var binding = false
    private var rebindOnBind = false
    private var args: Shizuku.UserServiceArgs? = null
    private var conn: ServiceConnection? = null
    private var remote: IBinder? = null

    private val callback = Handler(Looper.getMainLooper()) { msg ->
        val ctx = app ?: return@Handler true
        val fromPower = msg.arg1 == 116 || msg.arg1 == 142
        Log.d(TAG, "key callback what=${msg.what} code=${msg.arg1}")
        if (msg.what == PowerKeyTap.DOWN) DentLayer.press(fromPower, ctx, msg.arg1)
        else if (msg.what == PowerKeyTap.UP) DentLayer.release(msg.arg1)
        else if (msg.what == PowerKeyTap.ROTARY) HomeActivity.onRotary?.invoke(msg.arg1)
        true
    }

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        if (wantRunning && granted()) bind()
    }
    private val binderDead = Shizuku.OnBinderDeadListener { bound = false; binding = false }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { _, result ->
        if (result == PackageManager.PERMISSION_GRANTED && wantRunning && granted()) bind()
    }
    private var listenersAdded = false

    fun available(): Boolean = try {
        val pre = Shizuku.isPreV11()
        val binder = if (pre) null else Shizuku.getBinder()
        val ping = binder != null && Shizuku.pingBinder()
        Log.d(TAG, "shizuku check preV11=$pre binder=$binder ping=$ping")
        ping
    } catch (t: Throwable) {
        Log.w(TAG, "shizuku ping failed", t)
        false
    }
    fun granted(): Boolean = try { available() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED } catch (_: Throwable) { false }
    fun uid(): Int = try { if (available()) Shizuku.getUid() else -1 } catch (_: Throwable) { -1 }

    /** True when the kernel-level /dev/input reader is active for all three keys. */
    fun active(): Boolean = bound && granted()

    fun init(ctx: Context) {
        app = ctx.applicationContext
        if (listenersAdded) return
        listenersAdded = true
        try {
            // Required so ShizukuProvider actively fetches the binder from the manager.
            Log.d(TAG, "requesting shizuku binder")
            rikka.shizuku.ShizukuProvider.requestBinderForNonProviderProcess(ctx)
        } catch (t: Throwable) { Log.e(TAG, "requestBinder failed", t) }
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceived)
            Shizuku.addBinderDeadListener(binderDead)
            Shizuku.addRequestPermissionResultListener(permissionResult)
        } catch (t: Throwable) { Log.w(TAG, "shizuku listeners", t) }
    }

    fun requestPermission() {
        try {
            if (available() && !granted()) Shizuku.requestPermission(PERMISSION_REQUEST)
        } catch (t: Throwable) { Log.w(TAG, "shizuku request", t) }
    }

    fun start(ctx: Context) {
        app = ctx.applicationContext
        wantRunning = true
        init(ctx)
        if (!KeyWatchService.enabled) rebindOnBind = true
        if (granted()) bind()
    }

    /** Ask the shell-side reader to restore the accessibility binding. */
    fun rebindA11y(): Boolean {
        val b = remote ?: return false
        return try {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try { b.transact(PowerKeyTap.REBIND, data, reply, 0) }
            finally { data.recycle(); reply.recycle() }
            Log.d(TAG, "a11y rebind requested")
            true
        } catch (t: Throwable) { Log.w(TAG, "a11y rebind failed", t); false }
    }

    fun stop() {
        wantRunning = false
        unbind()
    }

    @Synchronized
    private fun bind() {
        val ctx = app ?: return
        if (bound || binding) return
        binding = true
        val a = Shizuku.UserServiceArgs(ComponentName(ctx.packageName, PowerKeyTap::class.java.name))
            .tag("dent-power").version(1).daemon(true).processNameSuffix("power")
        val c = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                if (binder == null || !wantRunning) { binding = false; return }
                if (bound) { binding = false; return }
                try {
                    val data = Parcel.obtain()
                    val reply = Parcel.obtain()
                    try {
                        data.writeStrongBinder(Messenger(callback).binder)
                        binder.transact(PowerKeyTap.REGISTER, data, reply, 0)
                    } finally {
                        data.recycle()
                        reply.recycle()
                    }
                    remote = binder
                    bound = true
                    binding = false
                    Log.d(TAG, "shizuku reader bound, uid=${uid()}")
                    // After a force-stop the accessibility binding is gone; let
                    // the shell-side guard restore it without any user action.
                    if (rebindOnBind || !KeyWatchService.enabled) {
                        rebindOnBind = false
                        rebindA11y()
                    }
                } catch (t: Throwable) {
                    bound = false
                    binding = false
                    Log.e(TAG, "shizuku register failed", t)
                }
            }
            override fun onServiceDisconnected(name: ComponentName?) {
                bound = false
                remote = null
                DentLayer.release()
            }
        }
        args = a
        conn = c
        try { Shizuku.bindUserService(a, c) }
        catch (t: Throwable) { binding = false; Log.e(TAG, "shizuku bind failed", t) }
    }

    @Synchronized
    private fun unbind() {
        val a = args
        val c = conn
        val b = remote
        args = null
        conn = null
        remote = null
        bound = false
        binding = false
        rebindOnBind = false
        // Mark shutdown before unbinding so the death recipient does not revive
        // the service when the user intentionally disables the power key.
        if (b != null) {
            try {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try { b.transact(PowerKeyTap.UNREGISTER, data, reply, 0) } finally {
                    data.recycle(); reply.recycle()
                }
            } catch (_: Throwable) {}
        }
        if (a != null && c != null) {
            try { Shizuku.unbindUserService(a, c, false) } catch (_: Throwable) {}
        }
    }
}
