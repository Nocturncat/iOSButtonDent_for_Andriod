package com.nocturn.sidedent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restores the key watcher after boot / package replacement / memory cleanup,
 * without launching any visible activity or recent-task entry.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_LOCKED_BOOT_COMPLETED &&
            action != Intent.ACTION_USER_UNLOCKED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != ACTION_WAKE
        ) return

        val ctx = context.applicationContext
        Settings.migrate(ctx)
        PowerBridge.init(ctx)
        if (Settings.powerOn(ctx)) PowerBridge.start(ctx)
        try {
            ctx.sendBroadcast(Intent("rikka.shizuku.intent.action.REQUEST_BINDER")
                .setPackage("moe.shizuku.privileged.api"))
        } catch (_: Throwable) {}
        Log.d("DentV2", "boot receiver action=$action a11y=${KeyWatchService.enabled} shizuku=${PowerBridge.available()}")
    }

    companion object {
        const val ACTION_WAKE = "${BuildTarget.PACKAGE}.ACTION_WAKE"
    }
}
