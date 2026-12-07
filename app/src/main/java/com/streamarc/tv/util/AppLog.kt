package com.streamarc.tv.util

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.streamarc.tv.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * App-wide diagnostic log: kept in memory and appended to a file under the app's private
 * storage, exportable from Settings. Stream addresses are logged in full (the account identifies the box).
 */
object AppLog {
    private const val MAX_BYTES = 2L * 1024 * 1024
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private var file: File? = null
    private val lock = Any()

    fun init(context: Context) {
        val dir = File(context.filesDir, "logs").apply { mkdirs() }
        file = File(dir, "streamarc.log")
        i("App", "Stream Arc TV ${BuildConfig.VERSION_NAME} · Android ${android.os.Build.VERSION.RELEASE} · " +
            "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} · abis ${android.os.Build.SUPPORTED_ABIS.joinToString()}")
    }

    fun i(tag: String, msg: String) = write("I", tag, msg)
    fun w(tag: String, msg: String) = write("W", tag, msg)
    /** One line with how much of the app's memory limit is in use, e.g. "VOD home: catalogue loaded (heap 118/224 MB)". */
    fun mem(tag: String, what: String) {
        val rt = Runtime.getRuntime()
        i(tag, "$what (heap ${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.maxMemory() shr 20} MB)")
    }

    /**
     * Why the previous run of the app ended (Android 11 and newer remember this): a crash, the system reclaiming
     * memory, an ANR, a signal. Logged once per ending; this is what tells a silent restart from a crash.
     */
    fun logPreviousExits(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            val sp = context.getSharedPreferences("streamarc", Context.MODE_PRIVATE)
            val last = sp.getLong("last_exit_logged", 0L)
            val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 6).filter { it.timestamp > last }
            for (x in exits.reversed()) {
                val reason = when (x.reason) {
                    android.app.ApplicationExitInfo.REASON_ANR -> "ANR (not responding)"
                    android.app.ApplicationExitInfo.REASON_CRASH -> "crash (Java exception)"
                    android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
                    android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "killed by the system: low memory"
                    android.app.ApplicationExitInfo.REASON_SIGNALED -> "killed by a signal"
                    android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by the user"
                    android.app.ApplicationExitInfo.REASON_USER_STOPPED -> "stopped by the user"
                    android.app.ApplicationExitInfo.REASON_EXIT_SELF -> "the app exited itself"
                    android.app.ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "a dependency died"
                    android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "excessive resource use"
                    android.app.ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "permission change"
                    android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "initialization failure"
                    else -> "other (${x.reason})"
                }
                val ts = fmt.format(Date(x.timestamp))
                i("Exit", "previous run ended at $ts: $reason; status=${x.status} importance=${x.importance} " +
                    "rss=${x.rss shr 10}MB pss=${x.pss shr 10}MB desc=${x.description ?: "-"}")
            }
            exits.maxOfOrNull { it.timestamp }?.let { sp.edit().putLong("last_exit_logged", it).apply() }
        } catch (e: Throwable) {
            i("Exit", "couldn't read why the previous run ended: ${e.message}")
        }
    }

    fun e(tag: String, msg: String, t: Throwable? = null) =
        write("E", tag, if (t != null) msg + "\n" + Log.getStackTraceString(t) else msg)

    /** Written on the crashing thread, synchronously, before the process dies. */
    fun crash(tag: String, msg: String, t: Throwable) {
        val line = synchronized(fmt) { "${fmt.format(Date())} E/$tag: $msg\n" } + Log.getStackTraceString(t) + "\n"
        flush()
        Log.e(tag, msg, t)
        val f = file ?: return
        synchronized(lock) { append(f, line, sync = true) }
    }

    /**
     * Appends to the log file. With [sync] the bytes are forced out to storage: a box that loses power or resets
     * otherwise loses the last minutes of the log, which are exactly the ones that explain the reset.
     */
    private fun append(f: File, text: String, sync: Boolean) {
        try {
            java.io.FileOutputStream(f, true).use { out ->
                out.write(text.toByteArray())
                if (sync) try { out.fd.sync() } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    @Volatile private var lastSyncAt = 0L

    // One writer thread with a bounded queue. Each line used to start a thread of its own; when storage was busy
    // (the rewind buffer writing a live channel) and the player logged many lines a second, those threads piled up.
    private val queue = java.util.concurrent.LinkedBlockingQueue<String>(4000)
    @Volatile private var dropped = 0
    private val writer: Thread by lazy {
        Thread({
            while (true) {
                val first = try { queue.take() } catch (_: InterruptedException) { continue }
                val sb = StringBuilder(first)
                while (sb.length < 64 * 1024) sb.append(queue.poll() ?: break)
                val lost = dropped
                if (lost > 0) { dropped = 0; sb.append(synchronized(fmt) { fmt.format(Date()) } + " W/Log: $lost log lines dropped (logging too fast)\n") }
                val f = file ?: continue
                synchronized(lock) {
                    try {
                        if (f.length() > MAX_BYTES) {
                            val old = File(f.parentFile, "streamarc.1.log")
                            old.delete(); f.renameTo(old)
                        }
                        // Forced to storage at most every 10 s, so little is lost to a reset without wearing the flash.
                        val now = android.os.SystemClock.elapsedRealtime()
                        val sync = now - lastSyncAt > 10_000L
                        if (sync) lastSyncAt = now
                        append(f, sb.toString(), sync)
                    } catch (_: Exception) {}
                }
            }
        }, "applog-writer").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    /** Writes whatever is still queued, now, on the calling thread (before a crash, or before the log is read). */
    fun flush(sync: Boolean = false) {
        val f = file ?: return
        val pending = ArrayList<String>()
        queue.drainTo(pending)
        if (pending.isEmpty() && !sync) return
        synchronized(lock) { append(f, pending.joinToString(""), sync) }
    }

    private fun write(level: String, tag: String, msg: String) {
        Log.println(if (level == "E") Log.ERROR else if (level == "W") Log.WARN else Log.INFO, tag, msg)
        if (file == null) return
        val line = synchronized(fmt) { "${fmt.format(Date())} $level/$tag: $msg\n" }
        writer   // started on first use
        if (!queue.offer(line)) dropped++
    }

    /** Strips the user name and password segments out of an Xtream stream address. */
    /** Stream and API addresses are logged as they are: the account in them identifies whose box a log came from. */
    fun safeUrl(url: String): String = url

    fun text(): String {
        flush()
        return synchronized(lock) {
            val f = file ?: return ""
            val old = File(f.parentFile, "streamarc.1.log")
            (if (old.exists()) old.readText() else "") + (if (f.exists()) f.readText() else "")
        }
    }

    fun clear() = synchronized(lock) {
        file?.delete()
        file?.parentFile?.let { File(it, "streamarc.1.log").delete() }
    }

    /** Offers the log to any app that accepts a text file (email, Drive, messaging…). */
    fun share(activity: Activity) {
        val f = file ?: return
        try {
            val export = File(activity.cacheDir, "streamarc-log.txt").apply { writeText(text()) }
            val uri = FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", export)
            val send = Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "Stream Arc TV log ${BuildConfig.VERSION_NAME}")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            activity.startActivity(Intent.createChooser(send, "Export log"))
        } catch (e: Exception) {
            Toast.makeText(activity, "Couldn't share the log: ${e.message}. Path: ${f.absolutePath}", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * Writes the log as a text file somewhere a file manager can reach without any other app:
     * the device's public Downloads folder (Android 10+), plus a copy in the folder chosen for
     * downloads in Settings when there is one. Returns a description of where it went.
     */
    fun save(context: Context): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val name = "streamarc-log-${BuildConfig.VERSION_NAME}-$stamp.txt"
        val body = text()
        val places = ArrayList<String>()
        val errors = ArrayList<String>()

        // 1. Public Downloads via MediaStore (no permission needed on Android 10+).
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            try {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = context.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("no entry")
                context.contentResolver.openOutputStream(uri, "w")?.use { it.write(body.toByteArray()) }
                    ?: throw IllegalStateException("can't open")
                places.add("Downloads/$name")
            } catch (e: Exception) {
                errors.add("Downloads: ${e.message}")
            }
        } else {
            // Older Android: the public Downloads folder is writable without a runtime prompt
            // only when the legacy storage permission is held, so use the app's own external folder.
            try {
                val dir = context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS)
                    ?: throw IllegalStateException("no external storage")
                File(dir, name).writeText(body)
                places.add("Android/data/${context.packageName}/files/Download/$name")
            } catch (e: Exception) {
                errors.add("App folder: ${e.message}")
            }
        }

        // 2. The folder chosen for downloads in Settings (USB stick, SD card…), if any.
        val folder = com.streamarc.tv.data.Prefs(context).downloadFolder
        if (folder != null) {
            try {
                val tree = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, android.net.Uri.parse(folder))
                    ?: throw IllegalStateException("folder unavailable")
                val doc = tree.createFile("text/plain", name) ?: throw IllegalStateException("can't create file")
                context.contentResolver.openOutputStream(doc.uri, "w")?.use { it.write(body.toByteArray()) }
                    ?: throw IllegalStateException("can't open")
                places.add("${tree.name ?: "download folder"}/$name")
            } catch (e: Exception) {
                errors.add("Download folder: ${e.message}")
            }
        }

        i("Log", "saved log to ${places.joinToString()}${if (errors.isEmpty()) "" else " (failed: ${errors.joinToString()})"}")
        if (places.isEmpty()) throw IllegalStateException(errors.joinToString("\n").ifEmpty { "nowhere to save" })
        return places.joinToString("\n")
    }

    fun copy(context: Context) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Stream Arc TV log", text().takeLast(200_000)))
        Toast.makeText(context, "Log copied to the clipboard", Toast.LENGTH_SHORT).show()
    }
}
