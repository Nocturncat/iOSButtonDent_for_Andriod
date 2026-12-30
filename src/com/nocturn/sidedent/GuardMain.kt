package com.nocturn.sidedent

import android.os.Build
import android.util.Log
import java.io.File

/**
 * Standalone shell-uid watchdog, launched via app_process so it is not tied to
 * the Shizuku server's process lifetime. Keeps Shizuku alive after OEM lock-screen
 * cleaners kill the Shizuku manager app, and keeps the accessibility binding intact.
 */
object GuardMain {
    private const val TAG = "DentGuard"
    private const val A11Y = BuildTarget.A11Y

    private fun sh(cmd: String): String {
        return try {
            val p = ProcessBuilder("/system/bin/sh", "-c", cmd)
                .redirectErrorStream(true).start()
            val out: String
            p.inputStream.bufferedReader().use { r -> out = r.readText() }
            p.waitFor()
            out
        } catch (_: Throwable) {
            ""
        }
    }

    private fun shizukuAlive(): Boolean = sh("pidof shizuku_server").trim().isNotEmpty()

    private fun screenOn(): Boolean =
        sh("dumpsys power | grep -m1 mWakefulness").contains("Awake", ignoreCase = true)

    private fun starter(): String? {
        val apk = sh("pm path moe.shizuku.privileged.api").trim().removePrefix("package:")
        if (apk.isEmpty()) return null
        val parent = File(apk).parent ?: return null
        val abi = when (Build.SUPPORTED_ABIS.firstOrNull() ?: "") {
            "arm64-v8a" -> "arm64"
            "armeabi-v7a", "armeabi" -> "arm"
            "x86_64" -> "x64"
            "x86" -> "x86"
            else -> "arm64"
        }
        val candidates = listOf("lib/$abi/libshizuku.so", "lib/arm/libshizuku.so", "lib/arm64/libshizuku.so")
        return candidates.map { File(parent, it) }
            .firstOrNull { it.exists() && it.canExecute() }?.absolutePath
    }

    private fun startShizuku() {
        val path = starter() ?: run { Log.w(TAG, "starter not found"); return }
        try {
            val p = ProcessBuilder(path).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().use { it.readText() }
            p.waitFor()
            Log.d(TAG, "restart shizuku: ${out.trim().takeLast(180)}")
        } catch (t: Throwable) {
            Log.w(TAG, "restart shizuku failed: ${t.message}")
        }
    }

    private fun ensureA11y() {
        val cur = sh("settings get secure enabled_accessibility_services").trim()
        if (!cur.contains(A11Y)) {
            val next = if (cur.isEmpty() || cur == "null") A11Y else "$cur:$A11Y"
            sh("settings put secure enabled_accessibility_services '$next'")
            sh("settings put secure accessibility_enabled 1")
            Log.d(TAG, "accessibility restored")
        }
    }

    private fun harden() {
        sh("cmd deviceidle whitelist +moe.shizuku.privileged.api")
        sh("cmd deviceidle whitelist +${BuildTarget.PACKAGE}")
        sh("cmd appops set moe.shizuku.privileged.api RUN_IN_BACKGROUND allow")
        sh("cmd appops set moe.shizuku.privileged.api RUN_ANY_IN_BACKGROUND allow")
        sh("am set-standby-bucket moe.shizuku.privileged.api active")
    }

    @JvmStatic
    fun main(args: Array<String>) {
        Log.d(TAG, "guard started uid=${android.os.Process.myUid()}")
        harden()
        var lastStart = 0L
        while (true) {
            try {
                if (!shizukuAlive()) {
                    val now = System.currentTimeMillis()
                    if (now - lastStart >= 8000L) {
                        lastStart = now
                        Log.d(TAG, "shizuku missing, screenOn=${screenOn()}")
                        startShizuku()
                    }
                } else {
                    ensureA11y()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "loop: ${t.message}")
            }
            Thread.sleep(2500)
        }
    }
}
