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
    /**
     * Absolute byte offsets where a new upstream connection's data begins (oldest first). The provider restarts the
     * stream's clock on every connection, so one player item must never read across a join: a reader is ended cleanly
     * when it reaches one, and the player opens a new item from that offset (see [takeJoin]). The stored data is kept,
     * so a viewer who is paused or behind live keeps their place and their rewind buffer.
     */
    private val joins = ArrayList<Long>()
    private var blockedLogged = false
    /**
     * Chunk files that have dropped out of the window, kept for reuse (oldest first). Once the buffer is full, deleting
     * an 8 MB file and creating a new one every few seconds makes the box's storage free and reallocate space
     * non-stop, alongside the continuous writing. Boxes restarted themselves 20 to 40 minutes into exactly that phase,
     * with normal temperature and memory. Full buffers now overwrite their old files in place instead.
     */
    private val spare = ArrayDeque<File>()
    private var readerSeq = 0
    /** Where the most recent reader was ended because it reached a join; -1 when it wasn't. */
    @Volatile private var endedAtJoin = -1L
    /**
     * Set when the relay gave up because the provider never sent this channel at all. [unreachable] is true when not
     * even an HTTP answer came back (the stream server is down or does not exist), false when it answered with an error.
     */
    @Volatile var neverAnswered = false; private set
    @Volatile var unreachable = false; private set
    private var reconnecting = false
    // Download thread only.
    private var outFile: RandomAccessFile? = null
    private var chunkLen = 0L
    private val tail = ByteArray(NEEDLE_BYTES)
    private var tailLen = 0
    /** Guarded by [lock] once the download has started (the player thread reads it for the byte rate). */
    private val storedScan = PtsScanner()
    private var segStartBytes = 0L
    private var segStartAt = 0L
    private var ptsRate = 0.0

    /** Own connection pool (so closing this channel cuts only its connection), sharing the threads of [baseClient]. */
    private val client = baseClient.newBuilder().connectionPool(okhttp3.ConnectionPool(1, 10, TimeUnit.SECONDS)).build()
    private val firstClient = client.newBuilder().connectTimeout(8, TimeUnit.SECONDS).build()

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
        // A preview (or any other stream of ours) that was closed a moment ago: give the provider a moment to notice,
        // or an account that allows one connection refuses this one.
        val sinceOther = SystemClock.elapsedRealtime() - otherStreamClosedAt
        if (otherStreamClosedAt != 0L && sinceOther in 0 until SETTLE_MS) {
            try { Thread.sleep(SETTLE_MS - sinceOther) } catch (_: InterruptedException) {}
        }
        var attempt = 0
        var connections = 0
        var httpAnswer = false
        var lastFailure = 0L
        var resume: Resume? = null
        val buf = ByteArray(64 * 1024)
        while (!closed) {
            try {
                val req = Request.Builder().url(upstream).header("User-Agent", XtreamApi.USER_AGENT).header("Connection", "close").build()
                // Until the channel has connected once, do not wait long for a server that is not there.
                val c = (if (connections == 0) firstClient else client).newCall(req).also { call = it }
                val connectStart = SystemClock.elapsedRealtime()
                c.execute().use { resp ->
                    if (!resp.isSuccessful) { httpAnswer = true; throw IOException("HTTP ${resp.code}") }
                    if (connections++ == 0)
                        AppLog.i(TAG, "provider answered HTTP ${resp.code} in ${SystemClock.elapsedRealtime() - connectStart}ms" +
                            "${if (resp.request.url.host != req.url.host) " (redirected to ${resp.request.url.host})" else ""}")
                    val input = resp.body?.byteStream() ?: throw IOException("Empty body")
                    if (tailLen == NEEDLE_BYTES && storedScan.maxPts >= 0 && synchronized(lock) { reconnecting && written > base })
                        resume = Resume()
                    while (!closed) {
                        val n = input.read(buf)
                        if (n < 0) throw IOException("Stream ended")
                        val r = resume
                        if (r == null) store(buf, 0, n)
                        else {
                            val from = r.search(buf, n)
                            if (from >= 0) { resume = null; store(buf, from, n - from) }
                        }
                        attempt = 0
                    }
                }
            } catch (e: Exception) {
                resume?.discard()
                resume = null
                if (closed) break
                val now = SystemClock.elapsedRealtime()
                if (attempt == 0) lastFailure = now
                attempt++
                synchronized(lock) { reconnecting = true }
                AppLog.w(TAG, "upstream dropped (attempt $attempt): ${e.message}")
                // The provider spreads streams over several servers. On some home networks one of them is blocked (a
                // router or DNS filter answers its name with a home address), while the others play. The quick give-up
                // below stopped those channels before a retry could be sent to a server that works, so connection
                // failures of that kind leave the longer limit in charge.
                val blocked = blockedServer(e)
                if (blocked != null && !blockedLogged) {
                    blockedLogged = true
                    AppLog.w(TAG, "stream server $blocked: the network answered with a home address (a router or DNS filter " +
                        "blocking it); retrying in case the provider sends another server")
                }
                if (connections == 0 && blocked == null && now - openedAt > FIRST_GIVE_UP_MS) {
                    // Never connected: the channel is down at the provider. Retrying for 90 seconds (and then again
                    // from the screen) kept the viewer on "Buffering" for minutes before any message appeared.
                    AppLog.e(TAG, "the provider never sent this channel (${(now - openedAt) / 1000}s, $attempt attempts, " +
                        "${if (httpAnswer) "it answered with an error" else "no answer from the stream server"}); giving up")
                    unreachable = !httpAnswer
                    neverAnswered = true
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
        resume?.discard()
        try { outFile?.close() } catch (_: IOException) {}
    }

    /** Appends upstream bytes to the stored stream. Download thread only. */
    private fun store(b: ByteArray, off: Int, n: Int) {
        if (n <= 0) return
        if (outFile == null || chunkLen >= CHUNK_BYTES) {
            outFile?.close()
            val chunk = Chunk(written, File(dir, "c${written}.ts"), SystemClock.elapsedRealtime())
            // Reuse the file that left the window longest ago (kept back a chunk's time, so no reader is still on it).
            // Opening it "rw" overwrites in place without truncating; readers never read past a chunk's own end.
            val reuse = synchronized(lock) { if (spare.size >= 2) spare.removeFirst() else null }
            if (reuse != null && !reuse.renameTo(chunk.file)) reuse.delete()
            outFile = RandomAccessFile(chunk.file, "rw")
            chunkLen = 0
            synchronized(lock) { chunks.add(chunk) }
            trim()
        }
        outFile!!.write(b, off, n)
        chunkLen += n
        // Remember the newest bytes: after a reconnect they are looked for in what the provider sends again.
        if (n >= NEEDLE_BYTES) {
            System.arraycopy(b, off + n - NEEDLE_BYTES, tail, 0, NEEDLE_BYTES)
            tailLen = NEEDLE_BYTES
        } else {
            val keep = minOf(tailLen, NEEDLE_BYTES - n)
            System.arraycopy(tail, tailLen - keep, tail, 0, keep)
            System.arraycopy(b, off, tail, keep, n)
            tailLen = keep + n
        }
        synchronized(lock) {
            if (firstByteAt == 0L) {
                firstByteAt = SystemClock.elapsedRealtime()
                segStartAt = firstByteAt
                AppLog.i(TAG, "first video data ${firstByteAt - openedAt}ms after opening the channel")
            }
            if (reconnecting) {
                reconnecting = false
                // The new connection's data could not be spliced onto what is stored (see [Resume]). Letting one
                // player item read across such a point confuses the player (hours of phantom buffer, then
                // frame-dropping to catch up), so the point is recorded as a join: a reader is ended when it gets
                // there and the player carries on from it with a clean timeline. Everything stored before it stays,
                // so nobody is thrown to live.
                if (written > base) {
                    joins.add(written)
                    storedScan.reset()
                    segStartBytes = written
                    segStartAt = SystemClock.elapsedRealtime()
                    AppLog.i(TAG, "upstream reconnected; rewind buffer kept (${(written - base) shr 20} MB), stream continues at byte $written (join ${joins.size})")
                }
            }
            written += n
            storedScan.feed(b, off, n)
            lock.notifyAll()
        }
    }

    /**
     * Splices a new upstream connection onto the stored stream. A provider starts every connection some seconds back
     * (15 s on the one this was measured on) and sends that video again, byte for byte: stored as it comes, the viewer
     * saw those seconds twice at every reconnect and fell that much further behind live. So the newest stored bytes are
     * looked for in the new connection's data, and only what follows them is stored: the stream then continues without
     * a break, and no join is needed. What is read while looking is kept aside; when the data turns out not to overlap
     * (the provider resumed ahead, restarted its clock, or sent a different encode) it is stored after all, as a join.
     */
    private inner class Resume {
        private val needle = tail.copyOf()
        private val fail = IntArray(NEEDLE_BYTES)
        private var k = 0
        private val incoming = PtsScanner()
        private val spoolFile = File(dir, "resume.tmp")
        private val spool = RandomAccessFile(spoolFile, "rw").apply { setLength(0) }
        private var spooled = 0L

        init {
            var j = 0
            for (i in 1 until NEEDLE_BYTES) {
                while (j > 0 && needle[i] != needle[j]) j = fail[j - 1]
                if (needle[i] == needle[j]) j++
                fail[i] = j
            }
        }

        fun discard() {
            try { spool.close() } catch (_: IOException) {}
            spoolFile.delete()
        }

        /** Returns the index in [b] from which the bytes are new and still have to be stored, or -1 while undecided. */
        fun search(b: ByteArray, n: Int): Int {
            incoming.feed(b, 0, n)
            val have = storedScan.maxPts
            val first = incoming.firstPts
            var i = 0
            while (i < n) {
                val c = b[i++]
                while (k > 0 && needle[k] != c) k = fail[k - 1]
                if (needle[k] == c) k++
                if (k == NEEDLE_BYTES) {
                    val skipped = spooled + i
                    discard()
                    val at = synchronized(lock) { reconnecting = false; written }
                    val secs = if (first in 0..have) (have - first) / 90_000.0 else 0.0
                    AppLog.i(TAG, "upstream reconnected; skipped ${skipped shr 10} KB the provider sent again " +
                        "(about ${"%.1f".format(java.util.Locale.US, secs)}s), stream continues unbroken at byte $at")
                    return i
                }
            }
            spool.write(b, 0, n)
            spooled += n
            val why = when {
                first >= 0 && first > have -> "it resumed ahead of what is stored"
                first >= 0 && first < have - MAX_REPLAY_PTS -> "its clock restarted"
                incoming.maxPts > have + PASSED_PTS -> "what it sent again does not match what is stored"
                first < 0 && spooled > BLIND_BYTES -> "no video timestamps found"
                spooled > SPOOL_MAX_BYTES -> "no match in ${spooled shr 20} MB"
                else -> return -1
            }
            AppLog.i(TAG, "upstream reconnected; not spliced: $why")
            spool.seek(0)
            val t = ByteArray(64 * 1024)
            while (true) {
                val m = spool.read(t)
                if (m <= 0) break
                store(t, 0, m)
            }
            discard()
            return n
        }
    }

    /** Finds video timestamps (90 kHz) in an MPEG-TS byte stream that is fed to it in arbitrary pieces. */
    private class PtsScanner {
        var firstPts = -1L; private set
        var maxPts = -1L; private set
        private val head = ByteArray(HEAD)
        private var inPacket = 0   // bytes of the current packet seen so far; 0 = waiting for a sync byte

        fun reset() { firstPts = -1L; maxPts = -1L; inPacket = 0 }

        fun feed(b: ByteArray, off: Int, len: Int) {
            var i = off
            val end = off + len
            while (i < end) {
                if (inPacket == 0 && b[i] != 0x47.toByte()) { i++; continue }
                if (inPacket < HEAD) {
                    val take = minOf(HEAD - inPacket, end - i)
                    System.arraycopy(b, i, head, inPacket, take)
                    inPacket += take
                    i += take
                    if (inPacket == HEAD) parse()
                } else {
                    val take = minOf(PACKET - inPacket, end - i)
                    inPacket += take
                    i += take
                }
                if (inPacket == PACKET) inPacket = 0
            }
        }

        private fun parse() {
            val h = head
            if ((h[1].toInt() and 0x40) == 0) return                 // not the start of a PES packet
            val afc = (h[3].toInt() shr 4) and 3
            if ((afc and 1) == 0) return                             // no payload
            var q = 4
            if ((afc and 2) != 0) q += 1 + (h[4].toInt() and 0xFF)   // skip the adaptation field
            if (q + 14 > HEAD) return
            if (h[q].toInt() != 0 || h[q + 1].toInt() != 0 || h[q + 2].toInt() != 1) return
            val sid = h[q + 3].toInt() and 0xFF
            if (sid < 0xE0 || sid > 0xEF) return                     // video streams only
            if ((h[q + 7].toInt() and 0x80) == 0) return             // no PTS
            val r = q + 9
            val pts = ((h[r].toLong() and 0x0E) shl 29) or ((h[r + 1].toLong() and 0xFF) shl 22) or
                ((h[r + 2].toLong() and 0xFE) shl 14) or ((h[r + 3].toLong() and 0xFF) shl 7) or
                ((h[r + 4].toLong() and 0xFF) shr 1)
            if (firstPts < 0) firstPts = pts
            if (pts > maxPts) maxPts = pts
        }

        private companion object {
            const val PACKET = 188
            const val HEAD = 64
        }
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
                // Keep it for reuse unless storage itself is short, which needs the space back now.
                if (low || spare.size >= MAX_SPARE) oldest.file.delete() else spare.addLast(oldest.file)
                base = next.start
                joins.removeAll { it <= base }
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
                val mySeq = synchronized(lock) { endedAtJoin = -1L; ++readerSeq }
                // This connection's data must come from one upstream connection: it ends at the first join after here.
                var segStart = start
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
                        while (!closed && !failed && pos >= written) lock.wait(250)
                        if (closed) return
                        if (failed && pos >= written) {
                            // Cut the connection hard (RST rather than a clean end of stream) so the
                            // player treats it as an error instead of "ended".
                            try { sock.setSoLinger(true, 0) } catch (_: Exception) {}
                            return
                        }
                        if (pos < base) { pos = base; segStart = pos; jumped = true }
                        val join = joins.firstOrNull { it > segStart } ?: Long.MAX_VALUE
                        if (pos >= join) {
                            // End of this upstream connection's data. A clean end of stream lets the player finish
                            // what it has buffered and then ask where to carry on (takeJoin), so nothing is skipped.
                            if (mySeq == readerSeq) endedAtJoin = join
                            raf?.close()
                            return
                        }
                        chunk = chunks.last { it.start <= pos }
                        val chunkEnd = chunks.getOrNull(chunks.indexOf(chunk) + 1)?.start ?: written
                        avail = minOf(chunkEnd, written, join) - pos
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
    fun rateBytesPerMs(): Double = synchronized(lock) { rateLocked() }

    /**
     * Bytes per millisecond of video. Measured from the video timestamps of what is stored, because bytes per second of
     * wall clock is wrong whenever the provider stalls, bursts or resends: after a 30 s stall it made ten seconds
     * behind live read as half a minute and shrank the cushion that "live" starts with. Wall clock is only the
     * fallback until a few seconds of timestamps have been seen. Call with [lock] held.
     */
    private fun rateLocked(): Double {
        if (written == 0L || firstByteAt == 0L) return 0.0
        val now = SystemClock.elapsedRealtime()
        val contentMs = if (storedScan.firstPts >= 0) (storedScan.maxPts - storedScan.firstPts) / 90 else 0L
        // A clock that jumps inside one connection would make the span meaningless: only trust a plausible one.
        if (contentMs >= 3_000L && contentMs <= (now - segStartAt) * 3 + 60_000L) ptsRate = (written - segStartBytes).toDouble() / contentMs
        if (ptsRate > 0.0) return ptsRate
        return written.toDouble() / (now - firstByteAt).coerceAtLeast(1L)
    }

    /**
     * When the player's item has ended: the byte offset to carry on from if that was because its reader reached a
     * join (the provider restarted the stream), or -1 if it ended for another reason. Clears the mark.
     */
    fun takeJoin(): Long = synchronized(lock) { endedAtJoin.also { endedAtJoin = -1L } }

    /** Byte offset a little behind the newest data, so playback from there has something to read. */
    private fun liveOffset(): Long = liveStartOffset()

    /**
     * Where "live" playback starts: about [LIVE_HEADROOM_MS] behind the newest data (at least [LIVE_HEADROOM] bytes).
     * Starting only half a megabyte behind left a 1080p channel under a second of slack, and it stalled every couple
     * of seconds after the provider restarted a stream. Three seconds was still too little: a player that close to
     * the newest byte ran dry whenever the provider's delivery paused briefly (stalls 1, 7 and 19 seconds after
     * skipping forward to live, and 14 seconds after "go live", on a 1080p channel).
     * Never before the newest join, so going live right after the provider restarted doesn't start in the old data.
     */
    fun liveStartOffset(): Long = synchronized(lock) {
        val rate = rateLocked()
        val headroom = maxOf(LIVE_HEADROOM, (rate * LIVE_HEADROOM_MS).toLong())
        (written - headroom).coerceAtLeast(joins.lastOrNull() ?: base).coerceAtLeast(base)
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
        private const val MAX_SPARE = 3
        private const val MIN_FREE_BYTES = 1L * 1024 * 1024 * 1024   // keep at least 1 GB free
        private const val MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024  // hard ceiling per channel
        private const val GIVE_UP_MS = 90_000L
        /** How long a channel that has never connected is tried for before it is reported as not answering. */
        private const val FIRST_GIVE_UP_MS = 15_000L

        private val connectTarget = Regex("""([A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)*\.[A-Za-z]{2,})/(\d{1,3}(?:\.\d{1,3}){3}):\d+""")

        /** "server → 192.168.4.1" when a connection failed because a public server name led to a home-network address. */
        fun blockedServer(e: Throwable): String? {
            var t: Throwable? = e
            var n = 0
            while (t != null && n++ < 8) {
                connectTarget.find(t.message ?: "")?.let { m ->
                    val o = m.groupValues[2].split('.').mapNotNull { it.toIntOrNull() }
                    val private = o.size == 4 && (o[0] == 10 || o[0] == 127 || (o[0] == 192 && o[1] == 168) ||
                        (o[0] == 172 && o[1] in 16..31) || (o[0] == 169 && o[1] == 254))
                    if (private) return "${m.groupValues[1]} → ${m.groupValues[2]}"
                }
                t = if (t.cause === t) null else t.cause
            }
            return null
        }
        private const val SETTLE_MS = 300L
        private const val LIVE_HEADROOM = 512L * 1024
        /** How far behind the newest data "live" playback starts; the player counts anything within it as live. */
        const val LIVE_HEADROOM_MS = 10_000L
        /** How many of the newest stored bytes are looked for in a new connection (16 TS packets). */
        private const val NEEDLE_BYTES = 188 * 16
        private const val MAX_REPLAY_PTS = 120L * 90_000
        private const val PASSED_PTS = 2L * 90_000
        private const val BLIND_BYTES = 4L * 1024 * 1024
        private const val SPOOL_MAX_BYTES = 96L * 1024 * 1024
        private const val NO_DATA_WARN_MS = 10_000L

        /** Counts down when the most recent relay has hung up on the provider; the next relay waits for it. */
        @Volatile private var lastHangUp: java.util.concurrent.CountDownLatch? = null

        @Volatile private var otherStreamClosedAt = 0L

        /** Call when another stream of this account (the guide's preview) has just been closed. */
        fun noteOtherStreamClosed() { otherStreamClosedAt = SystemClock.elapsedRealtime() }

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
