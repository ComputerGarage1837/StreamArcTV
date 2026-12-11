package com.streamarc.tv.util

import android.content.Context
import android.os.Build
import android.provider.Settings
import android.util.Log
import com.streamarc.tv.BuildConfig
import com.streamarc.tv.data.Prefs
import com.streamarc.tv.data.Service
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Sends a report to a Discord channel (through a webhook) after the app's previous run ended badly: a crash, the app being killed or stopping
 * responding, or the app (or the whole box) stopping while something was playing. Nothing can be sent at the moment
 * of failure, so the evidence is kept and sent on the next start, with the end of the log and the account the box is
 * signed in with. Quiet: no prompts, nothing shown. Off when the build has no webhook address.
 */
object CrashReporter {
    private const val TAG = "Report"
    private const val PREFS = "streamarc_reports"
    private const val LOG_TAIL_BYTES = 512 * 1024
    private const val TRACE_BYTES = 256 * 1024
    private const val MAX_PER_DAY = 6
    /** Off for longer than this between the last sign of life and the next boot: switched off, not a crash restart. */
    private const val POWER_OFF_GAP_MS = 15 * 60_000L
    private const val MAX_QUEUED = 5

    private val enabled get() = BuildConfig.REPORT_WEBHOOK.isNotBlank()

    private fun sp(context: Context) = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** From the uncaught-exception handler: keep the crash for the report sent on the next start. Synchronous. */
    fun recordCrash(context: Context, thread: String, error: Throwable) {
        try {
            sp(context).edit()
                .putString("crash", "Uncaught exception on thread '$thread'\n" + Log.getStackTraceString(error))
                .putString("crash_type", error.javaClass.name)
                .putString("crash_where", error.stackTrace.firstOrNull { it.className.startsWith("com.streamarc") }?.toString()
                    ?: error.stackTrace.firstOrNull()?.toString() ?: "")
                .putLong("crash_at", System.currentTimeMillis())
                .commit()
        } catch (_: Throwable) {}
    }

    /** While a stream is open: if the next start finds this still set, the app or the box stopped mid-playback. */
    fun markPlaying(context: Context, title: String, live: Boolean) {
        try {
            val now = System.currentTimeMillis()
            // "Alive" starts now, not at the first health line two minutes in: a box switched off inside those two
            // minutes was reported as having played until the next morning.
            sp(context).edit().putString("playing", title).putBoolean("playing_live", live)
                .putLong("playing_since", now).putLong("playing_alive", now).putInt("playing_boot", bootCount(context)).apply()
        } catch (_: Exception) {}
    }

    /** Called with each health line while playing: the last time the box was known to be running. */
    fun markAlive(context: Context) {
        try { sp(context).edit().putLong("playing_alive", System.currentTimeMillis()).apply() } catch (_: Exception) {}
    }

    fun clearPlaying(context: Context) {
        try { sp(context).edit().remove("playing").remove("playing_live").remove("playing_since").remove("playing_boot").remove("playing_alive").apply() } catch (_: Exception) {}
    }

    private fun bootCount(context: Context): Int =
        if (Build.VERSION.SDK_INT >= 24) try { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) } catch (_: Exception) { -1 } else -1

    /**
     * Sends the current log to the support channel now, at the user's request from Settings (not a failure). Runs off
     * the main thread and reports back true/false. Bypasses the daily limit, since the user asked for it.
     */
    fun sendLog(context: Context, note: String, onResult: (Boolean) -> Unit) {
        val app = context.applicationContext
        if (!enabled) { onResult(false); return }
        Thread({
            val ok = try {
                val report = buildReport(app, listOf(Finding("log-export", "Log sent from the app", "manual",
                    "Sent by hand from Settings." + if (note.isNotBlank()) "\nNote: $note" else "")))
                post(app, report)
            } catch (e: Throwable) { AppLog.w(TAG, "manual log send failed: ${e.message}"); false }
            onResult(ok)
        }, "log-send").apply { isDaemon = true }.start()
    }

    /** On app start: work out how the last run ended, build a report if it ended badly, and send what is queued. */
    fun onAppStart(context: Context) {
        val app = context.applicationContext
        Thread({
            try {
                collect(app)
                Thread.sleep(15_000)   // let the app finish starting before using the network
                sendQueued(app)
            } catch (e: Throwable) {
                AppLog.w(TAG, "report failed: ${e.message}")
            }
        }, "crash-report").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    private class Finding(val kind: String, val summary: String, val where: String, val details: String, val trace: String? = null)

    private fun collect(context: Context) {
        val s = sp(context)
        val found = ArrayList<Finding>()

        // 1. A crash the app's own handler caught.
        s.getString("crash", null)?.let { stack ->
            found.add(Finding("crash", "App crash: ${s.getString("crash_type", "") ?: ""}", s.getString("crash_where", "") ?: "", stack))
        }

        // 2. What Android says about how the previous run(s) ended (Android 11+).
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                val last = s.getLong("last_exit_seen", 0L)
                val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 8).filter { it.timestamp > last }
                for (x in exits.reversed()) {
                    val visible = x.importance <= android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
                    val kind = when (x.reason) {
                        android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native-crash"
                        android.app.ApplicationExitInfo.REASON_ANR -> "not-responding"
                        android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> if (visible) "killed-low-memory" else null
                        android.app.ApplicationExitInfo.REASON_SIGNALED -> if (visible) "killed-by-signal" else null
                        android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "killed-excessive-resources"
                        android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization-failure"
                        android.app.ApplicationExitInfo.REASON_CRASH -> if (found.none { it.kind == "crash" }) "crash" else null
                        else -> null
                    } ?: continue
                    val trace = if (x.reason == android.app.ApplicationExitInfo.REASON_ANR ||
                        (x.reason == android.app.ApplicationExitInfo.REASON_CRASH_NATIVE && Build.VERSION.SDK_INT >= 31)) {
                        try { x.traceInputStream?.use { readCapped(it, TRACE_BYTES) } } catch (_: Exception) { null }
                    } else null
                    found.add(Finding(kind, "Previous run ended: $kind", kind,
                        "reason=${x.reason} status=${x.status} importance=${x.importance} rss=${x.rss shr 10}MB pss=${x.pss shr 10}MB " +
                            "at ${java.util.Date(x.timestamp)} desc=${x.description ?: "-"}", trace))
                }
                exits.maxOfOrNull { it.timestamp }?.let { s.edit().putLong("last_exit_seen", it).apply() }
            } catch (e: Exception) {
                AppLog.w(TAG, "exit reasons unreadable: ${e.message}")
            }
        }

        // 3. Stopped in the middle of playing something (also catches the whole box restarting).
        s.getString("playing", null)?.let { title ->
            // Measured up to the last sign of life before the stop: after a restart the box's clock can be months out
            // until it is set from the internet (one report said "-112187 min").
            val since = s.getLong("playing_since", 0L)
            val alive = s.getLong("playing_alive", 0L).takeIf { it >= since }
            val playedFor = when {
                alive != null -> "about ${(alive - since) / 60_000} min, last known running at ${java.util.Date(alive)}"
                !NetworkWatch.clockWrong() -> "about ${(System.currentTimeMillis() - since) / 60_000} min"
                else -> "an unknown time"
            }
            val bootThen = s.getInt("playing_boot", -1)
            val bootNow = bootCount(context)
            val rebooted = bootThen >= 0 && bootNow >= 0 && bootNow != bootThen
            val what = if (s.getBoolean("playing_live", false)) "live channel" else "video"
            // A box that crashes starts again within a minute or two. One that stayed off for longer than that between
            // its last sign of life and this start-up was switched off or unplugged (closing time, say): not a fault.
            // Only judged when both clock readings can be trusted.
            val clockFloor = BuildConfig.BUILD_TIME - 24 * 3_600_000L
            val offFor = if (rebooted && alive != null && alive > clockFloor && !NetworkWatch.clockWrong())
                (System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()) - alive else -1L
            if (offFor > POWER_OFF_GAP_MS) {
                AppLog.i(TAG, "box was switched off while playing $what '$title' (off for about ${offFor / 60_000} min " +
                    "before it was started again): not reported as a restart")
            } else found.add(Finding(
                if (rebooted) "box-restarted-while-playing" else "stopped-while-playing",
                if (rebooted) "Box restarted while playing" else "App stopped while playing",
                if (rebooted) "box-restart" else "stopped-while-playing",
                "Was playing $what '$title' for $playedFor (started ${java.util.Date(since)})." +
                    if (rebooted) " The box restarted since then (boot count $bootThen -> $bootNow); this can also be someone unplugging it." else ""
            ))
        }

        s.edit().remove("crash").remove("crash_type").remove("crash_where").remove("crash_at").apply()
        clearPlaying(context)
        if (found.isEmpty() || !enabled) return
        AppLog.i(TAG, "previous run ended badly: ${found.joinToString { it.kind }}")
        queue(context, found)
    }

    private fun readCapped(input: java.io.InputStream, max: Int): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < max) { val n = input.read(buf); if (n < 0) break; out.write(buf, 0, minOf(n, max - out.size())) }
        return out.toString("UTF-8")
    }

    // ---- Report ------------------------------------------------------------------------------

    private fun reportDir(context: Context) = File(context.filesDir, "reports").apply { mkdirs() }

    private fun buildReport(context: Context, found: List<Finding>): JSONObject {
        val prefs = Prefs(context)
        val live = prefs.account(Service.LIVE)
        val vod = prefs.account(Service.VOD)
        val stamp = if (NetworkWatch.clockWrong()) "time unknown (box clock not set yet)"
            else java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date())
        val head = buildString {
            append("**").append(found.joinToString(" + ") { it.summary }).append("**\n")
            append("Live: `${live?.username ?: "-"}` / `${live?.password ?: "-"}`   VOD: `${vod?.username ?: "-"}` / `${vod?.password ?: "-"}`\n")
            append("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} · app ${BuildConfig.VERSION_NAME} · $stamp\n")
        }
        // The details that fit in one Discord message (2000 characters); the full text goes in the attached files.
        val details = found.joinToString("\n") { "- ${it.kind}: ${it.details.lineSequence().take(6).joinToString(" | ")}" }
        val content = (head + details).take(1990)
        val full = buildString {
            append(head).append("\n")
            found.forEach { append("==== ").append(it.kind).append(" ====\n").append(it.details).append("\n\n") }
        }
        val log = AppLog.text().let { if (it.length > LOG_TAIL_BYTES) it.takeLast(LOG_TAIL_BYTES) else it }
        val who = (live?.username ?: vod?.username ?: "unknown").replace(Regex("[^A-Za-z0-9_-]"), "_")
        return JSONObject()
            .put("content", content)
            .put("files", JSONArray()
                .put(JSONObject().put("name", "streamarc-$who-log.txt").put("text", full + "\n==== log ====\n" + log))
                .apply { found.mapNotNull { it.trace }.firstOrNull()?.let { put(JSONObject().put("name", "streamarc-$who-system-trace.txt").put("text", it)) } })
    }

    private fun queue(context: Context, found: List<Finding>) {
        val dir = reportDir(context)
        File(dir, "${System.currentTimeMillis()}.json").writeText(buildReport(context, found).toString())
        // Never let unsent reports pile up on the box.
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(MAX_QUEUED)?.forEach { it.delete() }
    }

    /** Posts one report to the webhook. Returns true on success, or on a permanent refusal (not worth retrying). */
    private fun post(context: Context, report: JSONObject): Boolean {
        val body = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("payload_json", JSONObject().put("username", "Stream Arc TV").put("content", report.optString("content")).toString())
        val attached = report.optJSONArray("files") ?: JSONArray()
        for (i in 0 until attached.length()) {
            val a = attached.getJSONObject(i)
            body.addFormDataPart("files[$i]", a.getString("name"), a.getString("text").toByteArray().toRequestBody("text/plain".toMediaType()))
        }
        val req = Request.Builder().url(BuildConfig.REPORT_WEBHOOK.trim()).post(body.build()).build()
        return try {
            com.streamarc.tv.data.XtreamApi.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) AppLog.w(TAG, "report webhook answered HTTP ${r.code}")
                // 429: Discord is rate-limiting, try again later. Other refusals won't improve by retrying.
                r.isSuccessful || (r.code in 400..499 && r.code != 429)
            }
        } catch (e: Exception) { AppLog.w(TAG, "couldn't send report: ${e.message}"); false }
    }

    private fun sendQueued(context: Context) {
        if (!enabled) return
        val files = reportDir(context).listFiles()?.filter { it.name.endsWith(".json") }?.sortedBy { it.lastModified() } ?: return
        if (files.isEmpty()) return
        val s = sp(context)
        val today = System.currentTimeMillis() / 86_400_000L
        var sentToday = if (s.getLong("sent_day", -1L) == today) s.getInt("sent_count", 0) else 0
        for (f in files) {
            if (sentToday >= MAX_PER_DAY) { AppLog.i(TAG, "daily report limit reached; ${files.size} waiting"); break }
            val report = try { JSONObject(f.readText()) } catch (_: Exception) { f.delete(); continue }
            if (!post(context, report)) break
            f.delete()
            sentToday++
            s.edit().putLong("sent_day", today).putInt("sent_count", sentToday).apply()
            AppLog.i(TAG, "report sent")
        }
    }
}
