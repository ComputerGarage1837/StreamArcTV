package com.streamarc.tv.util

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import java.io.File

/**
 * Extra lines for the diagnostic log that explain whole-box problems the app can't see directly:
 * how hot the box is, whether it restarted since the app last ran, and what the app was doing
 * when its screen froze (Android's own record of a freeze is often gone by the time it is read).
 */
object Diagnostics {
    private const val TAG = "Box"

    /** Hottest sensor the box exposes, e.g. "71°C", or "?" when none can be read. */
    fun temperature(): String = try {
        File("/sys/class/thermal").listFiles()?.mapNotNull { z ->
            try { File(z, "temp").takeIf { it.canRead() }?.readText()?.trim()?.toLongOrNull() } catch (_: Exception) { null }
        }?.filter { it > 0 }?.maxOrNull()?.let { t -> "${if (t > 1000) t / 1000 else t}°C" } ?: "?"
    } catch (_: Exception) { "?" }

    /** Android's throttling verdict (Android 10+): none, light, moderate, severe, critical, emergency, shutdown. */
    fun thermalStatus(context: Context): String {
        if (Build.VERSION.SDK_INT < 29) return "?"
        return try {
            thermalName((context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).currentThermalStatus)
        } catch (_: Exception) { "?" }
    }

    private fun thermalName(s: Int) = when (s) {
        0 -> "none"; 1 -> "light"; 2 -> "moderate"; 3 -> "severe"; 4 -> "critical"; 5 -> "emergency"; 6 -> "shutdown"
        else -> "status $s"
    }

    private fun bootCount(context: Context): Int =
        if (Build.VERSION.SDK_INT >= 24) try { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) } catch (_: Exception) { -1 } else -1

    private fun minutes(ms: Long): String = if (ms >= 3_600_000) "${ms / 3_600_000} h ${(ms / 60_000) % 60} min" else "${ms / 60_000} min"

    /**
     * One line at app start: how long the box has been on, whether it restarted since the app last ran (a box that
     * resets mid-programme shows up here, since Android records no exit reason for a power loss), memory, storage
     * and temperature. Lines written just after a restart can carry a wrong date until the box sets its clock; the
     * uptime here tells those apart.
     */
    fun logStartup(context: Context) {
        try {
            val sp = context.getSharedPreferences("streamarc_diag", Context.MODE_PRIVATE)
            val boot = bootCount(context)
            val lastBoot = sp.getInt("boot", -1)
            sp.edit().putInt("boot", boot).apply()
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val storage = try { android.os.StatFs(context.cacheDir.path).availableBytes shr 20 } catch (_: Exception) { -1L }
            val restarted = when {
                boot < 0 || lastBoot < 0 -> "unknown"
                boot != lastBoot -> "YES (boot $lastBoot -> $boot)"
                else -> "no"
            }
            AppLog.i(TAG, "up ${minutes(SystemClock.elapsedRealtime())}, restarted since the app last ran: $restarted; " +
                "RAM ${mi.totalMem shr 20} MB (free ${mi.availMem shr 20} MB${if (mi.lowMemory) ", LOW" else ""}" +
                "${if (am.isLowRamDevice) ", low-RAM device" else ""}), storage free $storage MB, " +
                "temp ${temperature()} (thermal ${thermalStatus(context)}); build ${Build.FINGERPRINT} hw ${Build.HARDWARE}")
        } catch (e: Throwable) {
            AppLog.w(TAG, "startup check failed: ${e.message}")
        }
    }

    /** Logs every change in Android's throttling level as it happens (Android 10+). */
    fun watchThermal(context: Context) {
        if (Build.VERSION.SDK_INT < 29) return
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pm.addThermalStatusListener { s ->
                val line = "thermal status now ${thermalName(s)} (temp ${temperature()})"
                if (s >= 3) AppLog.w(TAG, line) else AppLog.i(TAG, line)
            }
        } catch (e: Throwable) {
            AppLog.w(TAG, "thermal listener not available: ${e.message}")
        }
    }

    /**
     * Watches the main thread from a background thread. When it stops answering for [FREEZE_MS], the main thread's
     * stack is written to the log straight away (and forced to storage), so a freeze shows exactly where the app was
     * stuck even when Android later throws its own record away or the box resets.
     */
    fun watchFreezes() {
        val main = Handler(Looper.getMainLooper())
        Thread({
            while (true) {
                val answered = java.util.concurrent.atomic.AtomicBoolean(false)
                val sent = SystemClock.uptimeMillis()
                main.post { answered.set(true) }
                try { Thread.sleep(FREEZE_MS) } catch (_: InterruptedException) { return@Thread }
                if (answered.get()) continue
                val stack = Looper.getMainLooper().thread.stackTrace.joinToString("\n") { "\tat $it" }
                AppLog.w("Freeze", "screen not responding for ${FREEZE_MS / 1000}s; main thread is at:\n$stack")
                AppLog.flush(sync = true)
                // Wait for the ping to run before sending another, so a long freeze is reported once.
                while (!answered.get()) {
                    try { Thread.sleep(250) } catch (_: InterruptedException) { return@Thread }
                }
                AppLog.i("Freeze", "screen responding again after ${(SystemClock.uptimeMillis() - sent) / 1000}s")
            }
        }, "freeze-watch").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    private const val FREEZE_MS = 3_000L
}
