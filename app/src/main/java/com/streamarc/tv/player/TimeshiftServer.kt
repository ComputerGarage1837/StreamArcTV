package com.streamarc.tv.player

import android.content.Context
import android.os.StatFs
import android.os.SystemClock
import android.util.Log
import com.streamarc.tv.util.AppLog
import com.streamarc.tv.data.XtreamApi
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * Storage-backed timeshift for a live MPEG-TS stream.
 *
 * Keeps downloading the channel into chunk files in the app cache no matter what the player
 * does, and serves those bytes back to the player over a loopback HTTP connection at whatever
 * pace it reads. Pausing the player therefore never stops the download, and resuming carries on
 * from the same byte. Chunks older than [windowMs] (or the oldest ones when storage runs low)
 * are deleted; a reader that has fallen off the back of the window jumps forward to the oldest
 * data that is left.
 */
class TimeshiftServer(context: Context, private val upstream: String, private val windowMs: Long) {

    private class Chunk(val start: Long, val file: File, val createdAt: Long)

    /**
     * This channel's own folder. Each relay used to share one folder, and closing the previous channel deleted
     * everything in it from a background thread while the next channel was already writing there: the new
     * channel's first chunks could vanish under it (playback errors), and the space of a deleted file that was
     * still open stayed in use until it was closed.
     */
    private val dir = File(File(context.cacheDir, DIR), "s${System.nanoTime()}").apply { mkdirs(); active.add(name) }
    private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
    /**
     * Plays from just behind the newest data. At the moment the channel is opened that is the
     * start of the stored stream; on any later (re)connection it is the live point, so a player
     * that reloads after a stall lands at live instead of at the oldest stored minute.
     */
    val localUrl = "http://127.0.0.1:${socket.localPort}/live.ts"

    /** Plays from an absolute byte offset into the stored stream. */
    fun urlFrom(offset: Long) = "http://127.0.0.1:${socket.localPort}/live.ts?from=$offset"

    /** Plays from just behind the newest data. */
    fun urlLive() = "http://127.0.0.1:${socket.localPort}/live.ts?from=live"

    /**
     * How much of the storage this channel may use: the 60-minute window of a high-bitrate channel can be many
     * gigabytes, so it is held to 60% of what is free beyond the 1 GB kept back for the system, and shrinks the window
     * instead of filling the box's storage (a full /data partition can make the whole unit unstable).
     */
    private val maxTotal: Long = run {
        val usable = (freeBytes() - MIN_FREE_BYTES).coerceAtLeast(0L)
        minOf(MAX_TOTAL_BYTES, (usable * 6 / 10).coerceAtLeast(256L * 1024 * 1024)).also {
            AppLog.i(TAG, "storage budget ${it shr 20} MB (free ${freeBytes() shr 20} MB, window ${windowMs / 60_000} min)")
        }
    }

    private val lock = Object()
    private val chunks = ArrayList<Chunk>()          // oldest first
    private var written = 0L                          // absolute end of the data
    private var base = 0L                             // absolute start of the oldest chunk
    private var firstByteAt = 0L
    @Volatile private var closed = false
    @Volatile private var failed = false
    @Volatile private var call: Call? = null
    @Volatile var readerPos = 0L; private set
    /** Set when a reader had to skip forward because the data it wanted was already dropped. */
    @Volatile var jumped = false
    /** Absolute byte offset the most recent reader connection started from. */
    @Volatile var lastStart = 0L; private set
    /** Bumped when the upstream connection was re-established after a drop (see [serve]). */
    /** Bumped when the upstream connection was re-established after a drop (see [serve]); the player watches it. */
    @Volatile var generation = 0; private set
    /** Set when the home network is blocking the stream server ("host → private address"); see [Diagnose.privateRedirect]. */
    @Volatile var blockedBy: String? = null; private set
    private var lastResetAt = 0L
    private var reconnecting = false

    /** Own connection pool (so closing this channel cuts only its connection), sharing the threads of [baseClient]. */
    private val client = baseClient.newBuilder().connectionPool(okhttp3.ConnectionPool(1, 10, TimeUnit.SECONDS)).build()

    private val openedAt = SystemClock.elapsedRealtime()
    /** The relay that was most recent when this one opened; its hang-up is awaited before connecting. */
    private val previousHangUp = lastHangUp
    private val hungUp = java.util.concurrent.CountDownLatch(1).also { lastHangUp = it }

    init {
        Thread(::downloadLoop, "timeshift-download").apply { isDaemon = true }.start()
        Thread({
            try { Thread.sleep(NO_DATA_WARN_MS) } catch (_: InterruptedException) {}
            if (!closed && synchronized(lock) { written } == 0L)
                AppLog.w(TAG, "no data from the provider ${NO_DATA_WARN_MS / 1000}s after opening the channel (still connecting, or the account's connection is still held by the previous channel)")
        }, "timeshift-nodata").apply { isDaemon = true }.start()
        Thread(::acceptLoop, "timeshift-accept").apply { isDaemon = true }.start()
    }

    // ---- Download side ----------------------------------------------------------

    private fun downloadLoop() {
        // On accounts that allow one connection the provider refuses (or holds) a new channel while the previous
        // channel's connection is still open, so let the previous relay finish hanging up first.
        previousHangUp?.let { latch ->
            if (latch.count > 0) {
                val waitStart = SystemClock.elapsedRealtime()
                try { latch.await(3, TimeUnit.SECONDS) } catch (_: InterruptedException) {}
                AppLog.i(TAG, "waited ${SystemClock.elapsedRealtime() - waitStart}ms for the previous channel to hang up")
            }
        }
        var attempt = 0
        var connections = 0
        var lastFailure = 0L
        var raf: RandomAccessFile? = null
        var chunkLen = 0L
        val buf = ByteArray(64 * 1024)
        while (!closed) {
            try {
                val req = Request.Builder().url(upstream).header("User-Agent", XtreamApi.USER_AGENT).header("Connection", "close").build()
                val c = client.newCall(req).also { call = it }
                val connectStart = SystemClock.elapsedRealtime()
                c.execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    if (connections++ == 0)
                        AppLog.i(TAG, "provider answered HTTP ${resp.code} in ${SystemClock.elapsedRealtime() - connectStart}ms" +
                            "${if (resp.request.url.host != req.url.host) " (redirected to ${resp.request.url.host})" else ""}")
                    val input = resp.body?.byteStream() ?: throw IOException("Empty body")
                    while (!closed) {
                        val n = input.read(buf)
                        if (n < 0) throw IOException("Stream ended")
                        if (raf == null || chunkLen >= CHUNK_BYTES) {
                            raf?.close()
                            val chunk = Chunk(written, File(dir, "c${written}.ts"), SystemClock.elapsedRealtime())
                            raf = RandomAccessFile(chunk.file, "rw")
                            chunkLen = 0
                            synchronized(lock) { chunks.add(chunk) }
                            trim()
                        }
                        raf!!.write(buf, 0, n)
                        chunkLen += n
                        synchronized(lock) {
                            if (firstByteAt == 0L) {
                                firstByteAt = SystemClock.elapsedRealtime()
                                AppLog.i(TAG, "first video data ${firstByteAt - openedAt}ms after opening the channel")
                            }
                            written += n
                            if (reconnecting) {
                                reconnecting = false
                                // A fresh upstream connection restarts the stream's clock. Splicing it
                                // onto the old bytes confuses the player (hours of phantom buffer,
                                // then frame-dropping to catch up), so readers are told to reconnect
                                // and start a clean timeline at the live point. Rate-limited so a
                                // panel that drops the stream every few seconds doesn't cause a
                                // restart storm.
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastResetAt > RESET_MIN_INTERVAL_MS) {
                                    lastResetAt = now
                                    generation++
                                    AppLog.i(TAG, "upstream reconnected; readers restart at live (generation $generation)")
                                } else {
                                    AppLog.i(TAG, "upstream reconnected; spliced (reset ${(now - lastResetAt) / 1000}s ago)")
                                }
                            }
                            lock.notifyAll()
                        }
                        attempt = 0
                    }
                }
            } catch (e: Exception) {
                if (closed) break
                val now = SystemClock.elapsedRealtime()
                if (attempt == 0) lastFailure = now
                attempt++
                synchronized(lock) { reconnecting = true }
                AppLog.w(TAG, "upstream dropped (attempt $attempt): ${e.message}")
                val blocked = com.streamarc.tv.data.Diagnose.privateRedirect(e)
                if (blocked != null && attempt >= 2) {
                    // The network answers the stream server's name with a home-network address (a router or DNS filter
                    // blocking it). Retrying for 90 seconds cannot help; say so now.
                    blockedBy = blocked
                    AppLog.e(TAG, "the home network is blocking the stream server ($blocked); giving up")
                    failed = true
                    synchronized(lock) { lock.notifyAll() }
                    break
                }
                if (now - lastFailure > GIVE_UP_MS) {
                    AppLog.e(TAG, "upstream gone for ${(now - lastFailure) / 1000}s; giving up")
                    failed = true
                    synchronized(lock) { lock.notifyAll() }
                    break
                }
                try { Thread.sleep((1000L * attempt).coerceAtMost(5000L)) } catch (_: InterruptedException) { break }
            }
        }
        try { raf?.close() } catch (_: IOException) {}
    }

    /** Drops chunks that are entirely older than the window, or the oldest ones when storage is short. */
    private fun trim() {
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            while (chunks.size > 1) {
                val oldest = chunks[0]
                val next = chunks[1]
                val stale = next.createdAt < now - windowMs
                val total = written - base
                val low = freeBytes() < MIN_FREE_BYTES || total > maxTotal
                if (!stale && !low) break
                chunks.removeAt(0)
                oldest.file.delete()
                base = next.start
            }
        }
    }

    private fun freeBytes(): Long = try { StatFs(dir.path).availableBytes } catch (_: Exception) { Long.MAX_VALUE }

    // ---- Serving side -----------------------------------------------------------

    private fun acceptLoop() {
        while (!closed) {
            val s = try { socket.accept() } catch (_: IOException) { break }
            Thread({ serve(s) }, "timeshift-serve").apply { isDaemon = true }.start()
        }
    }

    private fun serve(s: Socket) {
        s.use { sock ->
            try {
                sock.tcpNoDelay = true
                val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                var start = 0L
                var ranged = false
                var first = true
                while (true) {
                    val line = reader.readLine() ?: return
                    if (line.isEmpty()) break
                    if (first) {
                        first = false
                        val from = Regex("[?&]from=(\\d+|live)").find(line)?.groupValues?.get(1)
                        start = if (from == null || from == "live") liveOffset() else from.toLong()
                        continue
                    }
                    if (line.startsWith("Range:", ignoreCase = true)) {
                        Regex("bytes=(\\d+)-").find(line)?.groupValues?.get(1)?.toLongOrNull()?.let { start += it; ranged = true }
                    }
                }
                if (failed) {
                    // The upstream is gone for good. Handing each new connection the last half-second of video and then
                    // cutting it made the player reconnect about 20 times a second (230 times in 11 s in one log, each
                    // with a stack trace that pushed everything else out of the log). Refuse it instead: the player
                    // then reports an error and the screen's own retry, with its back-off, takes over.
                    sock.getOutputStream().write("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.ISO_8859_1))
                    return
                }
                lastStart = start
                val myGeneration = generation
                val out = sock.getOutputStream()
                val status = if (ranged) "206 Partial Content" else "200 OK"
                out.write(("HTTP/1.1 $status\r\nContent-Type: video/mp2t\r\nAccept-Ranges: bytes\r\n" +
                    "Cache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray(Charsets.ISO_8859_1))

                var pos = start
                var raf: RandomAccessFile? = null
                var current: Chunk? = null
                val buf = ByteArray(64 * 1024)
                while (!closed) {
                    val chunk: Chunk
                    val avail: Long
                    synchronized(lock) {
                        while (!closed && !failed && pos >= written && generation == myGeneration) lock.wait(250)
                        if (closed) return
                        if ((failed && pos >= written) || generation != myGeneration) {
                            // Cut the connection hard (RST rather than a clean end of stream) so the
                            // player treats it as an error and reloads at live, instead of "ended".
                            try { sock.setSoLinger(true, 0) } catch (_: Exception) {}
                            return
                        }
                        if (pos < base) { pos = base; jumped = true }
                        chunk = chunks.last { it.start <= pos }
                        val chunkEnd = chunks.getOrNull(chunks.indexOf(chunk) + 1)?.start ?: written
                        avail = minOf(chunkEnd, written) - pos
                    }
                    if (avail <= 0) continue
                    if (current !== chunk) {
                        raf?.close()
                        raf = RandomAccessFile(chunk.file, "r")
                        current = chunk
                    }
                    raf!!.seek(pos - chunk.start)
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), avail).toInt())
                    if (n <= 0) continue
                    out.write(buf, 0, n)
                    pos += n
                    readerPos = pos
                }
                raf?.close()
            } catch (_: Exception) {
                // Player closed the connection or storage vanished; the player will reconnect if it wants to.
            }
        }
    }

    // ---- Status -----------------------------------------------------------------

    /** Absolute end of the stored data. */
    fun writtenBytes(): Long = synchronized(lock) { written }

    /** Absolute start of the oldest stored data. */
    fun baseBytes(): Long = synchronized(lock) { base }

    /** Average stream rate seen so far, in bytes per millisecond (0 until data arrives). */
    fun rateBytesPerMs(): Double = synchronized(lock) {
        if (written == 0L || firstByteAt == 0L) return 0.0
        val elapsed = (SystemClock.elapsedRealtime() - firstByteAt).coerceAtLeast(1L)
        written.toDouble() / elapsed
    }

    /** Byte offset a little behind the newest data, so playback from there has something to read. */
    private fun liveOffset(): Long = liveStartOffset()

    /**
     * Where "live" playback starts: about [LIVE_HEADROOM_MS] behind the newest data (at least [LIVE_HEADROOM] bytes).
     * Starting only half a megabyte behind left a 1080p channel under a second of slack, and it stalled every couple
     * of seconds after the provider restarted a stream.
     */
    fun liveStartOffset(): Long = synchronized(lock) {
        val rate = if (written == 0L || firstByteAt == 0L) 0.0
            else written.toDouble() / (SystemClock.elapsedRealtime() - firstByteAt).coerceAtLeast(1L)
        val headroom = maxOf(LIVE_HEADROOM, (rate * LIVE_HEADROOM_MS).toLong())
        (written - headroom).coerceAtLeast(base)
    }

    /**
     * Stops the download and the server and deletes this channel's files. Returns at once: cancelling the upstream
     * call and closing its (TLS) connection can block while that connection is mid-handshake, which on the main
     * thread froze the app ("not responding") when a channel failed to start, so that work runs on its own thread.
     */
    fun close() {
        closed = true
        synchronized(lock) { lock.notifyAll() }
        Thread({
            try { call?.cancel() } catch (_: Exception) {}
            try { client.connectionPool.evictAll() } catch (_: Exception) {}
            hungUp.countDown()
            try { socket.close() } catch (_: IOException) {}
            synchronized(lock) { lock.notifyAll() }
            dir.deleteRecursively()
            active.remove(dir.name)
        }, "timeshift-close").apply { start() }
    }

    companion object {
        private const val TAG = "Timeshift"
        private const val DIR = "timeshift"
        private const val CHUNK_BYTES = 8L * 1024 * 1024
        private const val MIN_FREE_BYTES = 1L * 1024 * 1024 * 1024   // keep at least 1 GB free
        private const val MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024  // hard ceiling per channel
        private const val GIVE_UP_MS = 90_000L
        private const val RESET_MIN_INTERVAL_MS = 10_000L
        private const val LIVE_HEADROOM = 512L * 1024
        private const val LIVE_HEADROOM_MS = 3_000L
        private const val NO_DATA_WARN_MS = 10_000L

        /** Counts down when the most recent relay has hung up on the provider; the next relay waits for it. */
        @Volatile private var lastHangUp: java.util.concurrent.CountDownLatch? = null

        /** Folders of relays that are open in this process; [cleanup] leaves them alone. */
        private val active: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

        private val baseClient by lazy {
            com.streamarc.tv.util.Tls.withExtraRoots(OkHttpClient.Builder())
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .followRedirects(true).followSslRedirects(true)
                .build()
        }

        /** Removes leftovers from a previous run (crash, task kill, power loss), including old-style loose chunks. */
        fun cleanup(context: Context) {
            File(context.cacheDir, DIR).listFiles()?.forEach { if (it.name !in active) it.deleteRecursively() }
        }

        fun freeSpaceBytes(context: Context): Long =
            try { StatFs(context.cacheDir.path).availableBytes } catch (_: Exception) { 0L }
    }
}
