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
import java.util.UUID

/**
 * Sends a report to Sentry after the app's previous run ended badly: a crash, the app being killed or stopping
 * responding, or the app (or the whole box) stopping while something was playing. Nothing can be sent at the moment
 * of failure, so the evidence is kept and sent on the next start, with the end of the log and the account the box is
 * signed in with. Quiet: no prompts, nothing shown. Off when the build has no Sentry DSN.
 */
object CrashReporter {
    private const val TAG = "Report"
    private const val PREFS = "streamarc_reports"
    private const val LOG_TAIL_BYTES = 512 * 1024
    private const val TRACE_BYTES = 256 * 1024
    private const val MAX_PER_DAY = 6
    private const val MAX_QUEUED = 5

    private val enabled get() = BuildConfig.SENTRY_DSN.isNotBlank()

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
            sp(context).edit().putString("playing", title).putBoolean("playing_live", live)
                .putLong("playing_since", System.currentTimeMillis()).putInt("playing_boot", bootCount(context)).apply()
        } catch (_: Exception) {}
    }

    fun clearPlaying(context: Context) {
        try { sp(context).edit().remove("playing").remove("playing_live").remove("playing_since").remove("playing_boot").apply() } catch (_: Exception) {}
    }

    private fun bootCount(context: Context): Int =
        if (Build.VERSION.SDK_INT >= 24) try { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT) } catch (_: Exception) { -1 } else -1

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
            val mins = (System.currentTimeMillis() - s.getLong("playing_since", 0L)) / 60_000
            val bootThen = s.getInt("playing_boot", -1)
            val bootNow = bootCount(context)
            val rebooted = bootThen >= 0 && bootNow >= 0 && bootNow != bootThen
            val what = if (s.getBoolean("playing_live", false)) "live channel" else "video"
            found.add(Finding(
                if (rebooted) "box-restarted-while-playing" else "stopped-while-playing",
                if (rebooted) "Box restarted while playing" else "App stopped while playing",
                if (rebooted) "box-restart" else "stopped-while-playing",
                "Was playing $what '$title' for about $mins min (started ${java.util.Date(s.getLong("playing_since", 0L))})." +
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

    // ---- Envelope ------------------------------------------------------------------------------

    private fun reportDir(context: Context) = File(context.filesDir, "reports").apply { mkdirs() }

    private fun queue(context: Context, found: List<Finding>) {
        val prefs = Prefs(context)
        val live = prefs.account(Service.LIVE)
        val vod = prefs.account(Service.VOD)
        val main = found.first()
        val eventId = UUID.randomUUID().toString().replace("-", "")
        val tags = JSONObject()
            .put("app", "android")
            .put("reason", main.kind)
            .put("box", "${Build.MANUFACTURER} ${Build.MODEL}")
            .put("android", Build.VERSION.RELEASE)
            .put("live_user", live?.username ?: "-").put("live_pass", live?.password ?: "-")
            .put("vod_user", vod?.username ?: "-").put("vod_pass", vod?.password ?: "-")
        val who = live?.username ?: vod?.username ?: "unknown"
        val event = JSONObject()
            .put("event_id", eventId)
            .put("timestamp", System.currentTimeMillis() / 1000.0)
            .put("platform", "java")
            .put("level", if (main.kind == "stopped-while-playing" || main.kind == "box-restarted-while-playing") "error" else "fatal")
            .put("logger", "streamarc")
            .put("release", "streamarctv-android@${BuildConfig.VERSION_NAME}")
            .put("environment", "production")
            .put("message", JSONObject().put("formatted", found.joinToString(" + ") { it.summary } + " ($who)"))
            .put("fingerprint", JSONArray().put(main.kind).put(main.where))
            .put("tags", tags)
            .put("user", JSONObject().put("id", who).put("username", who))
            .put("contexts", JSONObject()
                .put("device", JSONObject().put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL)
                    .put("memory_size", Runtime.getRuntime().maxMemory()))
                .put("os", JSONObject().put("name", "Android").put("version", Build.VERSION.RELEASE)))
            .put("extra", JSONObject().apply {
                found.forEachIndexed { i, f -> put("finding_${i + 1}_${f.kind}", f.details.take(16_000)) }
                put("live_account", "${live?.username ?: "-"} / ${live?.password ?: "-"}")
                put("vod_account", "${vod?.username ?: "-"} / ${vod?.password ?: "-"}")
            })

        val log = AppLog.text().let { if (it.length > LOG_TAIL_BYTES) it.takeLast(LOG_TAIL_BYTES) else it }
        val items = ArrayList<Triple<JSONObject, ByteArray, Unit>>()
        val eventBytes = event.toString().toByteArray()
        items.add(Triple(JSONObject().put("type", "event").put("length", eventBytes.size).put("content_type", "application/json"), eventBytes, Unit))
        val logBytes = log.toByteArray()
        items.add(Triple(JSONObject().put("type", "attachment").put("length", logBytes.size)
            .put("filename", "streamarc-log.txt").put("content_type", "text/plain"), logBytes, Unit))
        found.mapNotNull { it.trace }.firstOrNull()?.let { t ->
            val b = t.toByteArray()
            items.add(Triple(JSONObject().put("type", "attachment").put("length", b.size)
                .put("filename", "system-trace.txt").put("content_type", "text/plain"), b, Unit))
        }
        val out = ByteArrayOutputStream()
        out.write(JSONObject().put("event_id", eventId).put("dsn", BuildConfig.SENTRY_DSN).toString().toByteArray())
        out.write('\n'.code)
        for ((header, body, _) in items) {
            out.write(header.toString().toByteArray()); out.write('\n'.code)
            out.write(body); out.write('\n'.code)
        }
        val dir = reportDir(context)
        File(dir, "$eventId.envelope").writeBytes(out.toByteArray())
        // Never let unsent reports pile up on the box.
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(MAX_QUEUED)?.forEach { it.delete() }
    }

    private fun sendQueued(context: Context) {
        if (!enabled) return
        val files = reportDir(context).listFiles()?.sortedBy { it.lastModified() } ?: return
        if (files.isEmpty()) return
        val dsn = parseDsn(BuildConfig.SENTRY_DSN) ?: run { AppLog.w(TAG, "bad Sentry DSN"); return }
        val s = sp(context)
        val today = System.currentTimeMillis() / 86_400_000L
        var sentToday = if (s.getLong("sent_day", -1L) == today) s.getInt("sent_count", 0) else 0
        for (f in files) {
            if (sentToday >= MAX_PER_DAY) { AppLog.i(TAG, "daily report limit reached; ${files.size} waiting"); break }
            val req = Request.Builder().url(dsn.first)
                .header("X-Sentry-Auth", "Sentry sentry_version=7, sentry_client=streamarc-android/${BuildConfig.VERSION_NAME}, sentry_key=${dsn.second}")
                .post(f.readBytes().toRequestBody("application/x-sentry-envelope".toMediaType()))
                .build()
            val ok = try {
                com.streamarc.tv.data.XtreamApi.client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) AppLog.w(TAG, "Sentry answered HTTP ${r.code}")
                    r.isSuccessful || r.code in 400..499   // a rejected report won't get better by retrying
                }
            } catch (e: Exception) { AppLog.w(TAG, "couldn't send report: ${e.message}"); false }
            if (!ok) break
            f.delete()
            sentToday++
            s.edit().putLong("sent_day", today).putInt("sent_count", sentToday).apply()
            AppLog.i(TAG, "report sent")
        }
    }

    /** "https://KEY@HOST/PROJECT" -> (envelope endpoint, KEY). */
    private fun parseDsn(dsn: String): Pair<String, String>? {
        val m = Regex("^(https?)://([^@:/]+)(?::[^@]*)?@([^/]+)/(?:(.*)/)?(\\d+)$").find(dsn.trim()) ?: return null
        val (scheme, key, host, path, project) = m.destructured
        val prefix = if (path.isBlank()) "" else "/$path"
        return "$scheme://$host$prefix/api/$project/envelope/" to key
    }
}
