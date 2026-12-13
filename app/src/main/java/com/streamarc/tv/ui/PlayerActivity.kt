package com.streamarc.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import java.io.IOException
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import com.streamarc.tv.R
import com.streamarc.tv.data.BufferLevel
import com.streamarc.tv.data.Episode
import com.streamarc.tv.data.Prefs
import com.streamarc.tv.data.SeriesCache
import com.streamarc.tv.data.Service
import com.streamarc.tv.transfer.Folders
import com.streamarc.tv.transfer.TransferStore
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import com.streamarc.tv.data.WatchProgress
import com.streamarc.tv.data.XtreamApi
import com.streamarc.tv.databinding.ActivityPlayerBinding
import com.streamarc.tv.player.TimeshiftServer
import com.streamarc.tv.transfer.TransferService
import com.streamarc.tv.update.UpdateChecker
import com.streamarc.tv.util.AppLog

@UnstableApi
class PlayerActivity : AppCompatActivity() {

    private lateinit var b: ActivityPlayerBinding
    /** The PlayerView in use: a TextureView-backed one on emulators, SurfaceView elsewhere. */
    private lateinit var pv: androidx.media3.ui.PlayerView
    private lateinit var prefs: Prefs
    private var player: ExoPlayer? = null
    private var timeshift: TimeshiftServer? = null
    /** Byte offset into the stored stream where the current media item starts (storage buffer only). */
    @Volatile private var itemFromBytes = 0L
    private lateinit var url: String
    private var title: String = ""
    private var isLive: Boolean = false
    /** Progress key for movies, episodes and downloads; null for live TV. */
    private var watchKey: String? = null
    private var resumeAsked = false
    private var lastProgressSave = 0L

    private val handler = Handler(Looper.getMainLooper())
    private var retries = 0
    private var pendingRetry: Runnable? = null

    /** Total time spent paused since the stream was (re)opened; approximates how far behind live a .ts stream is. */
    private var pausedTotalMs = 0L
    private var pausedSince = 0L
    /** Live offset (HLS) measured when playback first became ready; growth beyond it means we're behind. */
    private var liveBaselineMs = C.TIME_UNSET
    private var behindNow = false

    // Diagnostics shown under the spinner while buffering.
    @Volatile private var bytesLoaded = 0L
    @Volatile private var loadsStarted = 0
    private var lastLoadError: String? = null
    private var bufferingSince = 0L
    private var videoInfo: String? = null
    private var decoderName: String? = null
    private var firstFrame = false
    private var nudges = 0
    /** Set when the hardware decoder produced nothing: the player is rebuilt preferring software decoders. */
    private var preferSoftware = false
    /** Set when software decoding of a small video fell behind: the player is rebuilt on the hardware decoder. */
    private var hardwareSmallVideo = false
    private var droppedWindowStart = 0L
    private var droppedInWindow = 0
    /** The user chose "Try anyway" after an unsupported-format warning. */
    private var forceTry = false
    /** Episodes started automatically in a row; after a few we ask "Still watching?". */
    private var autoPlays = 0
    private var nextCountdown: Runnable? = null
    private var nextOffered = false
    private var formatChecked = false
    /** Channel up / down is available (opened from the guide with its channel list). */
    private var zap = false
    /** Opened from the guide: its channel is known, so what's on now can be shown. */
    private var fromGuide = false
    private var guideStream: com.streamarc.tv.data.Stream? = null
    private var guideService: com.streamarc.tv.data.Service? = null
    private var nowCheckedAt = 0L
    private var nowFetching = false
    private var loadErrors = 0
    /** Channel whose own programme lookup has already been tried; it is never repeated for the same channel. */
    private var nowFetchedFor: String? = null
    /** The other stream format (HLS / TS) was already tried for this channel. */
    private var triedAlternate = false
    /** Play the plain stream instead of the storage buffer (used when the buffered TS stream failed). */
    private var noTimeshift = false
    /** Chromecast: the stream is playing on a TV, and the local player is stopped. */
    private var casting = false
    private var castReady = false
    private var castContext: com.google.android.gms.cast.framework.CastContext? = null
    private var castListener: com.google.android.gms.cast.framework.SessionManagerListener<com.google.android.gms.cast.framework.CastSession>? = null
    /** Position to start from once the stream is ready (set by the resume prompt). */
    private var startPositionMs = 0L

    private val ticker = object : Runnable {
        override fun run() {
            updateStatus()
            // Four times a second only while there is something on screen to keep current.
            val p = player
            val busy = p == null || p.playbackState == Player.STATE_BUFFERING || pv.isControllerFullyVisible || b.bufferBox.visibility == View.VISIBLE
            handler.postDelayed(this, if (busy) 250L else 1000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)

        url = intent.getStringExtra(EXTRA_URL) ?: run { finish(); return }
        title = intent.getStringExtra(EXTRA_TITLE) ?: ""
        isLive = intent.getBooleanExtra(EXTRA_LIVE, false)
        AppLog.i(TAG, "open live=$isLive title='$title' url=${AppLog.safeUrl(url)} emulator=$isEmulator")
        watchKey = intent.getStringExtra(EXTRA_KEY)?.takeIf { !isLive }
        fromGuide = isLive && intent.getBooleanExtra(EXTRA_ZAP, false)
        zap = fromGuide && com.streamarc.tv.player.ChannelQueue.available
        if (fromGuide) { guideStream = com.streamarc.tv.player.ChannelQueue.current(); guideService = com.streamarc.tv.player.ChannelQueue.service }

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        b.txtTitle.text = title
        pv = if (isEmulator) b.playerViewTexture else b.playerView
        if (isEmulator) {
            b.playerView.visibility = View.GONE
            b.playerViewTexture.visibility = View.VISIBLE
            preferSoftware = true   // emulated hardware decoders tend to never output a frame
        }
        pv.setShowNextButton(false)
        pv.setShowPreviousButton(false)
        pv.setShowRewindButton(false)
        pv.setShowFastForwardButton(false)
        pv.setShowSubtitleButton(true)
        pv.controllerShowTimeoutMs = 4000
        pv.setControllerVisibilityListener(
            androidx.media3.ui.PlayerView.ControllerVisibilityListener { visibility ->
                b.topInfo.visibility = visibility
                b.txtLiveStatus.visibility = if (isLive) visibility else View.GONE
                if (visibility == View.VISIBLE) {
                    refreshNowPlaying(force = true)
                    // The status line is only refreshed once a second while hidden: bring it up to date now.
                    handler.removeCallbacks(ticker)
                    if (onScreen) handler.post(ticker)
                }
            }
        )
        b.txtLiveStatus.visibility = View.GONE
        // The buttons live in the controller's own layout, along the bottom under the progress bar.
        pv.findViewById<View>(R.id.btnTracks).setOnClickListener { showTrackPicker() }
        pv.findViewById<View>(R.id.btnSeekBack).setOnClickListener { seekBy(-SEEK_STEP_MS) }
        pv.findViewById<View>(R.id.btnSeekFwd).setOnClickListener { seekBy(SEEK_STEP_MS) }
        pv.findViewById<View>(R.id.btnChannelUp).setOnClickListener { zapBy(1) }
        pv.findViewById<View>(R.id.btnChannelDown).setOnClickListener { zapBy(-1) }
        pv.findViewById<View>(R.id.channelBox).visibility = if (zap) View.VISIBLE else View.GONE
        setupCast()
        b.txtLiveStatus.setOnClickListener { goLive() }
        b.btnRetry.setOnClickListener { retries = 0; nudges = 0; releasePlayer(); initPlayer() }
        b.btnNextCancel.setOnClickListener { hideNext() }
    }

    /** True between onStart and onStop: a player is only ever started while this screen is showing. */
    private var onScreen = false

    override fun onStart() {
        super.onStart()
        onScreen = true
        hideSystemUi()
        TransferService.playbackActive = true
        nudges = 0
        // The guide behind this screen keeps logos and posters in memory; free them while a stream plays.
        try { com.bumptech.glide.Glide.get(this).clearMemory() } catch (_: Exception) {}
        val key = watchKey
        val saved = if (key != null && !resumeAsked) WatchProgress.resumePosition(key) else 0L
        if (casting) { /* the TV is playing; keep the local player stopped */ } else if (saved > 0) askResume(saved) else initPlayer()
        handler.post(ticker)
    }

    /** Asked before the stream is opened, so the player itself never waits on the answer. */
    private fun askResume(pos: Long) {
        resumeAsked = true
        val dialog = AlertDialog.Builder(this)
            .setTitle(title.ifBlank { getString(R.string.resume_title) })
            .setMessage(getString(R.string.resume_msg_fmt, clock(pos)))
            .setPositiveButton(getString(R.string.resume_from_fmt, clock(pos))) { _, _ -> startPositionMs = pos; initPlayer() }
            .setNegativeButton(R.string.start_over) { _, _ -> startPositionMs = 0; initPlayer() }
            .setOnCancelListener { startPositionMs = pos; initPlayer() }
            .create()
        // Land the remote on "Resume" as soon as the prompt opens, so one press of OK carries on watching.
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.let { it.isFocusableInTouchMode = true; it.requestFocus() }
        }
        dialog.show()
    }

    /** The Back press that hid the controls: its release must not close the player. */
    private var backSwallowed = false

    private fun lowRam(): Boolean = try {
        val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
        val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        am.isLowRamDevice || mi.totalMem <= 2_500L * 1024 * 1024
    } catch (_: Exception) { false }

    override fun onDestroy() {
        super.onDestroy()
        cancelRetry()
        releasePlayer()
        try {
            castListener?.let { castContext?.sessionManager?.removeSessionManagerListener(it, com.google.android.gms.cast.framework.CastSession::class.java) }
            // Nothing in the app controls a cast once this screen is gone, so end it.
            if (isFinishing && casting) castContext?.sessionManager?.endCurrentSession(true)
        } catch (_: Exception) {}
    }

    // ---- Chromecast ----------------------------------------------------------------

    private fun setupCast() {
        if (!com.streamarc.tv.player.CastSupport.available(this)) return
        val cc = com.streamarc.tv.player.CastSupport.context(this) ?: return
        try {
            com.google.android.gms.cast.framework.CastButtonFactory.setUpMediaRouteButton(applicationContext, pv.findViewById<androidx.mediarouter.app.MediaRouteButton>(R.id.btnCast))
        } catch (e: Exception) {
            AppLog.w(TAG, "cast button unavailable: ${e.message}")
            return
        }
        castContext = cc
        castReady = true
        pv.findViewById<View>(R.id.btnCast).visibility = View.VISIBLE
        val listener = object : com.google.android.gms.cast.framework.SessionManagerListener<com.google.android.gms.cast.framework.CastSession> {
            override fun onSessionStarted(s: com.google.android.gms.cast.framework.CastSession, id: String) = startCasting(s)
            override fun onSessionResumed(s: com.google.android.gms.cast.framework.CastSession, wasSuspended: Boolean) = startCasting(s)
            override fun onSessionEnding(s: com.google.android.gms.cast.framework.CastSession) {
                // Remember where the TV had got to, so the phone carries on from there.
                if (!isLive) s.remoteMediaClient?.approximateStreamPosition?.let { if (it > 0) startPositionMs = it }
            }
            override fun onSessionEnded(s: com.google.android.gms.cast.framework.CastSession, error: Int) = stopCasting()
            override fun onSessionStarting(s: com.google.android.gms.cast.framework.CastSession) {}
            override fun onSessionStartFailed(s: com.google.android.gms.cast.framework.CastSession, error: Int) {
                Toast.makeText(this@PlayerActivity, R.string.cast_failed, Toast.LENGTH_LONG).show()
            }
            override fun onSessionResuming(s: com.google.android.gms.cast.framework.CastSession, id: String) {}
            override fun onSessionResumeFailed(s: com.google.android.gms.cast.framework.CastSession, error: Int) {}
            override fun onSessionSuspended(s: com.google.android.gms.cast.framework.CastSession, reason: Int) {}
        }
        castListener = listener
        cc.sessionManager.addSessionManagerListener(listener, com.google.android.gms.cast.framework.CastSession::class.java)
    }

    /** Hands the stream to the TV and stops playing it here. */
    private fun startCasting(session: com.google.android.gms.cast.framework.CastSession) {
        val client = session.remoteMediaClient ?: return
        val pos = if (isLive) 0L else (player?.currentPosition ?: startPositionMs)
        // The TV fetches the stream itself: live goes as HLS, and never through the local relay.
        val castUrl = if (isLive) url.removeSuffix(".ts").removeSuffix(".m3u8") + ".m3u8" else url
        val type = when {
            castUrl.endsWith(".m3u8") -> "application/x-mpegURL"
            castUrl.endsWith(".mkv") -> "video/x-matroska"
            else -> "video/mp4"
        }
        val meta = com.google.android.gms.cast.MediaMetadata(com.google.android.gms.cast.MediaMetadata.MEDIA_TYPE_MOVIE)
        meta.putString(com.google.android.gms.cast.MediaMetadata.KEY_TITLE, title)
        val info = com.google.android.gms.cast.MediaInfo.Builder(castUrl)
            .setStreamType(if (isLive) com.google.android.gms.cast.MediaInfo.STREAM_TYPE_LIVE else com.google.android.gms.cast.MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(type)
            .setMetadata(meta)
            .build()
        AppLog.i(TAG, "casting to '${session.castDevice?.friendlyName}': ${AppLog.safeUrl(castUrl)}")
        client.load(com.google.android.gms.cast.MediaLoadRequestData.Builder().setMediaInfo(info).setAutoplay(true).setCurrentTime(pos).build())
        casting = true
        cancelRetry()
        releasePlayer()
        b.bufferBox.visibility = View.GONE
        b.txtCasting.text = getString(R.string.casting_to_fmt, session.castDevice?.friendlyName ?: "")
        b.txtCasting.visibility = View.VISIBLE
    }

    private fun stopCasting() {
        if (!casting) return
        casting = false
        b.txtCasting.visibility = View.GONE
        AppLog.i(TAG, "cast ended; playing here again")
        if (!isFinishing && !isDestroyed && player == null) initPlayer()
    }

    override fun onStop() {
        super.onStop()
        onScreen = false
        TransferService.playbackActive = false
        saveProgress(force = true)
        handler.removeCallbacks(ticker)
        hideNext()
        cancelRetry()
        releasePlayer()
        com.streamarc.tv.util.CrashReporter.clearPlaying(this)
        deleteIfWatchedDownload()
    }

    /** Settings → "Delete downloads after watching": a finished download goes once the player closes. */
    private fun deleteIfWatchedDownload() {
        val key = watchKey ?: return
        if (!key.startsWith("dl:") || !prefs.deleteAfterWatched || !WatchProgress.isWatched(key)) return
        val store = TransferStore.get(this)
        val job = store.get(key.removePrefix("dl:")) ?: return
        Folders.delete(this, job.fileUri)
        store.remove(job.id)
        WatchProgress.remove(key)
        Toast.makeText(this, getString(R.string.deleted_after_watching_fmt, job.title), Toast.LENGTH_SHORT).show()
    }

    // ---- Auto-play next episode ----------------------------------------------------

    private fun offerNext() {
        val key = watchKey ?: return
        if (nextOffered || !prefs.autoPlayNext || !key.startsWith("ep:")) return
        val entry = WatchProgress.get(key) ?: return
        val seriesId = entry.seriesId ?: return
        val account = prefs.account(Service.VOD) ?: return
        nextOffered = true
        lifecycleScope.launch {
            val eps = try { SeriesCache.ordered(SeriesCache.episodes(Service.VOD, account, seriesId)) } catch (_: Exception) { return@launch }
            val idx = eps.indexOfFirst { it.season == entry.season && it.number == entry.episode }
            val after = eps.drop(idx + 1)
            val next = after.firstOrNull { !WatchProgress.isWatched(WatchProgress.episodeKey(it.id)) } ?: after.firstOrNull() ?: return@launch
            if (player == null) return@launch
            showNext(next, entry.title ?: "", entry.image, seriesId, account)
        }
    }

    private fun showNext(next: Episode, seriesTitle: String, image: String?, seriesId: String, account: com.streamarc.tv.data.Account) {
        b.txtNextTitle.text = getString(R.string.up_next_fmt, next.season, next.number, next.title)
        b.nextBox.visibility = View.VISIBLE
        b.btnNextPlay.setOnClickListener { hideNext(); playNext(next, seriesTitle, image, seriesId, account) }
        b.btnNextPlay.requestFocus()
        if (autoPlays >= MAX_AUTO_PLAYS) {
            // Three in a row without a hand on the remote: wait for a press.
            b.txtNextCount.text = getString(R.string.still_watching)
            return
        }
        var left = NEXT_COUNTDOWN_S
        val tick = object : Runnable {
            override fun run() {
                b.txtNextCount.text = getString(R.string.playing_in_fmt, left)
                if (left <= 0) { hideNext(); playNext(next, seriesTitle, image, seriesId, account); return }
                left--
                handler.postDelayed(this, 1000)
            }
        }
        nextCountdown = tick
        handler.post(tick)
    }

    private fun hideNext() {
        nextCountdown?.let { handler.removeCallbacks(it) }
        nextCountdown = null
        b.nextBox.visibility = View.GONE
    }

    private fun playNext(next: Episode, seriesTitle: String, image: String?, seriesId: String, account: com.streamarc.tv.data.Account) {
        val nextUrl = try { XtreamApi.episodeUrl(Service.VOD, account, next) } catch (e: Exception) {
            Toast.makeText(this, e.message, Toast.LENGTH_LONG).show(); return
        }
        autoPlays++
        val key = WatchProgress.episodeKey(next.id)
        WatchProgress.describe(key, WatchProgress.KIND_EPISODE, seriesTitle, image, next.containerExtension, next.id,
            subtitle = next.title, seriesId = seriesId, season = next.season, episode = next.number)
        AppLog.i(TAG, "auto-play next ${com.streamarc.tv.data.Format.se(next.season, next.number)} (${autoPlays} in a row)")
        saveProgress(force = true)
        url = nextUrl
        title = "$seriesTitle · ${com.streamarc.tv.data.Format.se(next.season, next.number)} ${next.title}"
        b.txtTitle.text = title
        watchKey = key
        nextOffered = false
        resumeAsked = true
        startPositionMs = WatchProgress.resumePosition(key)
        retries = 0; nudges = 0
        releasePlayer()
        initPlayer()
    }


    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            autoPlays = 0   // someone is definitely watching
            // A second press right after a channel change must land on the same CH button, not wherever focus fell.
            if (zapFocusId != null) {
                focusZapButton()
                if (event.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) zapFocusId = null
            }
            when (event.keyCode) {
                // Back with the controls on screen puts them away; a second press leaves the player.
                KeyEvent.KEYCODE_BACK -> if (player != null && pv.isControllerFullyVisible && b.txtError.visibility != View.VISIBLE) {
                    pv.hideController(); backSwallowed = true; return true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-SEEK_STEP_MS); return true }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(SEEK_STEP_MS); return true }
                // With the controls hidden, left/right on the remote skip; with them shown they move focus.
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> if (zap) { zapBy(1); return true }
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> if (zap) { zapBy(-1); return true }
                // With the controls hidden, up / down on the remote change channel too.
                KeyEvent.KEYCODE_DPAD_UP -> if (zap && !pv.isControllerFullyVisible) { zapBy(1); return true }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (zap && !pv.isControllerFullyVisible) { zapBy(-1); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> if (!pv.isControllerFullyVisible) { seekBy(-SEEK_STEP_MS); return true }
                KeyEvent.KEYCODE_DPAD_RIGHT -> if (!pv.isControllerFullyVisible) { seekBy(SEEK_STEP_MS); return true }
            }
        }
        if (event.action == KeyEvent.ACTION_UP && event.keyCode == KeyEvent.KEYCODE_BACK && backSwallowed) { backSwallowed = false; return true }
        return super.dispatchKeyEvent(event)
    }

    // ---- Player set-up ---------------------------------------------------------

    private fun initPlayer() {
        if (player != null) return
        if (!onScreen) {
            // A delayed reconnect or a cast ending must never start playback behind the user's back.
            AppLog.w(TAG, "not starting a player: the screen is not showing")
            return
        }
        b.txtError.visibility = View.GONE
        b.btnRetry.visibility = View.GONE
        pausedTotalMs = 0L
        pausedSince = 0L
        liveBaselineMs = C.TIME_UNSET
        behindNow = false
        itemFromBytes = 0L
        openSlackMs = -1L

        // Storage levels only make sense for live channels; movies and series get the biggest
        // in-memory buffer instead, since they can already be scrubbed freely.
        val chosen = BufferLevel.from(prefs.bufferLevel)
        val level = if (chosen.onDisk && !isLive) BufferLevel.MAX else chosen
        AppLog.i(TAG, "initPlayer level=${level.key} preferSoftware=$preferSoftware start=${startPositionMs}ms heap=${Runtime.getRuntime().maxMemory() shr 20}MB")

        // Any idle keep-alive connection to the provider (a paused download, say) still counts as
        // a stream on most panels; drop them so this stream gets the slot.
        Thread { try { XtreamApi.client.connectionPool.evictAll() } catch (_: Exception) {} }.start()

        // The player shares the app's HTTP client (and its connection pool) so a connection can be
        // cut the moment the player closes, and asks the server not to keep it alive at all.
        // With storage timeshift the player only ever talks to the local relay, which keeps the
        // upstream connection alive itself (reconnecting for up to 90 s). Give the player a long
        // read timeout there so a provider stall shows as buffering instead of an error.
        val disk = level.onDisk && !noTimeshift
        val useRelay = isLive && disk
        val httpFactory = OkHttpDataSource.Factory(if (useRelay) relayClient else playerClient)
            .setUserAgent(XtreamApi.USER_AGENT)
            .setDefaultRequestProperties(mapOf("Connection" to "close"))
            .setTransferListener(object : TransferListener {
                override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
                override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                    loadsStarted++
                    // The relay decides where a (re)connection starts; keep the behind-live maths in step.
                    timeshift?.let { ts -> if (dataSpec.uri.host == "127.0.0.1") itemFromBytes = ts.lastStart }
                }
                override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) { bytesLoaded += bytesTransferred }
                override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {}
            })

        val mediaSources = DefaultMediaSourceFactory(this)
            .setDataSourceFactory(DefaultDataSource.Factory(this, httpFactory))
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(2))

        val renderers = com.streamarc.tv.player.AppRenderersFactory(this)
        renderers.softwareSmallVideo = !hardwareSmallVideo
        if (preferSoftware) {
            // Emulators and some boxes advertise a hardware decoder that never outputs a frame.
            renderers.setMediaCodecSelector { mime, secure, tunneling ->
                MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling).sortedBy { if (it.softwareOnly) 0 else 1 }
            }
        }

        // Buffer sizes come from the user's choice; the byte cap keeps huge buffers inside
        // roughly half of the heap this device gives the app so we never run out of memory.
        // A quarter of the app's memory at most: half left no room for the catalogue and guide on 224 MB boxes.
        var heapCap = (Runtime.getRuntime().maxMemory() / 4).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        // Boxes with 2 GB of RAM or less run close to the limit during a 4K film: keep the film's buffer a little smaller there.
        if (!isLive && lowRam()) heapCap = heapCap.coerceAtMost(LOW_RAM_VOD_BYTES)
        val loadControl = DefaultLoadControl.Builder()
            // After a stall on a live channel, wait for a few seconds of video before carrying on: resuming with one
            // second in hand ran dry again at once, one stall turning into a string of them.
            .setBufferDurationsMs(level.minBufferMs, level.maxBufferMs, level.playbackMs, if (isLive) LIVE_REBUFFER_MS else level.rebufferMs)
            .setTargetBufferBytes(level.bytes.coerceAtMost(heapCap))
            // Films and episodes keep the last few seconds already played, so a skip back replays at once
            // instead of reopening the stream (which took up to 8 s). Kept short: it shares the byte ceiling above.
            .setBackBuffer(if (isLive) 0 else VOD_BACK_BUFFER_MS, true)
            // The byte figure is a hard memory ceiling. (With time "prioritised", ExoPlayer ignored it until the minimum
            // buffer time was reached: 3 minutes for movies, which on a 224 MB box ran the app out of memory, and when
            // reading back from the rewind buffer it can fill that much in seconds.) Playback still starts after 1 s.
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        val p = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(mediaSources)
            .setLoadControl(loadControl)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()
        player = p
        pv.player = p
        bytesLoaded = 0L; loadsStarted = 0; lastLoadError = null; loadErrors = 0; bufferingSince = SystemClock.elapsedRealtime()
        videoInfo = null; decoderName = null; firstFrame = false; formatChecked = false
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onLoadStarted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
                AppLog.i(TAG, "load start ${AppLog.safeUrl(loadEventInfo.uri.toString())} range=${loadEventInfo.dataSpec.position}")
            }
            override fun onLoadError(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData, error: IOException, wasCanceled: Boolean) {
                lastLoadError = describeIo(error)
                // Full details for the first few; after that a count, so a run of identical errors can't fill the log.
                loadErrors++
                when {
                    loadErrors <= 3 -> AppLog.e(TAG, "load error bytes=${loadEventInfo.bytesLoaded} cancelled=$wasCanceled", error)
                    loadErrors % 50 == 0 -> AppLog.w(TAG, "$loadErrors load errors on this player so far; latest: ${error.javaClass.simpleName}: ${error.message}")
                }
            }
            override fun onVideoInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
                videoInfo = "${format.sampleMimeType ?: "?"} ${format.width}x${format.height}"
                AppLog.i(TAG, "video format $videoInfo codecs=${format.codecs} fps=${format.frameRate} bitrate=${format.bitrate}")
            }
            override fun onAudioInputFormatChanged(eventTime: AnalyticsListener.EventTime, format: Format, decoderReuseEvaluation: DecoderReuseEvaluation?) {
                AppLog.i(TAG, "audio format ${format.sampleMimeType} ch=${format.channelCount} rate=${format.sampleRate}")
            }
            override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                this@PlayerActivity.decoderName = decoderName
                AppLog.i(TAG, "video decoder $decoderName (${initializationDurationMs}ms)")
            }
            override fun onAudioDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
                AppLog.i(TAG, "audio decoder $decoderName")
            }
            override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
                firstFrame = true
                AppLog.i(TAG, "first frame rendered")
            }
            override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
                AppLog.w(TAG, "dropped $droppedFrames frames in ${elapsedMs}ms")
                softwareFellBehind(droppedFrames)
            }
            override fun onVideoCodecError(eventTime: AnalyticsListener.EventTime, videoCodecError: Exception) {
                AppLog.e(TAG, "video codec error", videoCodecError)
            }
            override fun onAudioCodecError(eventTime: AnalyticsListener.EventTime, audioCodecError: Exception) {
                AppLog.e(TAG, "audio codec error", audioCodecError)
            }
            override fun onTracksChanged(eventTime: AnalyticsListener.EventTime, tracks: androidx.media3.common.Tracks) {
                val desc = tracks.groups.joinToString(" | ") { g ->
                    val f = g.getTrackFormat(0)
                    "${f.sampleMimeType} sel=${g.isSelected} sup=${g.isSupported}"
                }
                AppLog.i(TAG, "tracks: $desc")
                checkFormatSupport(p, tracks)
            }
        })
        // Subtitles follow the saved preference; the CC button in the controls changes and remembers it.
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !prefs.subtitles)
            .apply {
                prefs.audioLanguage?.let { setPreferredAudioLanguage(it) }
                prefs.subtitleLanguage?.let { setPreferredTextLanguage(it) }
            }
            .build()

        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (player !== p) {
                    AppLog.w(TAG, "ignored ${error.errorCodeName} from a player already released")
                    return
                }
                AppLog.e(TAG, "player error ${error.errorCodeName}", error)
                handleError(error)
            }

            override fun onTrackSelectionParametersChanged(parameters: TrackSelectionParameters) {
                prefs.subtitles = !parameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                AppLog.i(TAG, "state=${stateName(playbackState)} playWhenReady=${p.playWhenReady} pos=${p.currentPosition} buffered=${p.totalBufferedDuration}ms")
                showBuffering(p)
                if (playbackState == Player.STATE_BUFFERING) bufferingSince = SystemClock.elapsedRealtime()
                if (playbackState == Player.STATE_ENDED && continueAfterProviderRestart()) return
                if (playbackState == Player.STATE_ENDED) {
                    watchKey?.let { WatchProgress.ended(it) }
                    if (!isLive) offerNext()
                }
                if (playbackState == Player.STATE_READY) {
                    retries = 0
                    if (liveBaselineMs == C.TIME_UNSET && p.isCurrentMediaItemLive && p.currentLiveOffset != C.TIME_UNSET)
                        liveBaselineMs = p.currentLiveOffset
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val now = SystemClock.elapsedRealtime()
                if (isPlaying) {
                    if (pausedSince != 0L) { pausedTotalMs += now - pausedSince; pausedSince = 0L }
                } else if (!p.playWhenReady && pausedSince == 0L) {
                    pausedSince = now
                }
                updateStatus()
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                AppLog.i(TAG, "playWhenReady=$playWhenReady reason=$reason (1 user, 2 focus loss, 3 becoming noisy, 4 remote, 5 end of item, 6 suppressed)")
                SystemClock.elapsedRealtime().let { t -> if (t - lastHealthAt > 30_000L) { lastHealthAt = t; logHealth() } }
                if (!playWhenReady && pausedSince == 0L) pausedSince = SystemClock.elapsedRealtime()
                showBuffering(p)
                updateStatus()
            }

            override fun onPlaybackSuppressionReasonChanged(playbackSuppressionReason: Int) {
                AppLog.i(TAG, "suppression=$playbackSuppressionReason")
            }
        })

        var playUrl = url
        if (isLive && disk) {
            // Storage timeshift works on the raw MPEG-TS stream; swap an HLS address for it.
            val tsUrl = url.replace(Regex("\\.m3u8$"), ".ts")
            timeshift = TimeshiftServer(this, tsUrl, level.diskMinutes * 60_000L)
            playUrl = timeshift!!.localUrl
        }
        val item = MediaItem.Builder().setUri(playUrl)
        if (isLive && !disk) {
            // Never speed playback up to "catch up" with the live edge: pausing must not creep back to live.
            item.setLiveConfiguration(
                MediaItem.LiveConfiguration.Builder()
                    .setMinPlaybackSpeed(1f)
                    .setMaxPlaybackSpeed(1f)
                    .build()
            )
        }
        com.streamarc.tv.util.CrashReporter.markPlaying(this, title, isLive)
        if (startPositionMs > 0) p.setMediaItem(item.build(), startPositionMs) else p.setMediaItem(item.build())
        startPositionMs = 0
        p.playWhenReady = true
        p.prepare()
    }

    // ---- Resume & watched ------------------------------------------------------

    /**
     * Small H.264 video is decoded in software (see AppRenderersFactory). If that cannot keep up on this device
     * (frames dropped by the hundred within seconds), go back to the hardware decoder for this stream.
     */
    private fun softwareFellBehind(dropped: Int) {
        val name = decoderName ?: return
        if (preferSoftware || hardwareSmallVideo) return
        if (!name.startsWith("c2.android.") && !name.startsWith("OMX.google.")) return
        val now = SystemClock.elapsedRealtime()
        if (now - droppedWindowStart > SOFTWARE_DROP_WINDOW_MS) { droppedWindowStart = now; droppedInWindow = 0 }
        droppedInWindow += dropped
        if (droppedInWindow < SOFTWARE_DROP_LIMIT) return
        AppLog.w(TAG, "software decoder dropped $droppedInWindow frames in ${(now - droppedWindowStart) / 1000}s: back to the hardware decoder")
        hardwareSmallVideo = true
        b.root.post {
            val p = player ?: return@post
            val pos = p.currentPosition
            releasePlayer()
            startPositionMs = pos
            initPlayer()
        }
    }

    /**
     * A player that has plenty buffered but never becomes ready is stuck in the decoder, not the
     * network. Nudge it with a seek, then a fresh prepare, then give up with a clear message.
     */
    private fun watchdog(p: ExoPlayer) {
        if (p.playbackState != Player.STATE_BUFFERING) return
        val waited = SystemClock.elapsedRealtime() - bufferingSince
        val buffered = p.totalBufferedDuration
        if (buffered < 4_000 || waited < 8_000 || nudges >= 4) return
        AppLog.w(TAG, "watchdog stage=$nudges buffered=${buffered}ms waited=${waited}ms firstFrame=$firstFrame playWhenReady=${p.playWhenReady} decoder=$decoderName")
        if (!p.playWhenReady) p.playWhenReady = true
        when (nudges) {
            0 -> { nudges = 1; bufferingSince = SystemClock.elapsedRealtime(); p.seekTo(p.currentPosition) }
            1 -> { nudges = 2; bufferingSince = SystemClock.elapsedRealtime(); val pos = p.currentPosition; p.stop(); p.seekTo(pos); p.prepare(); p.play() }
            2 -> if (!firstFrame && !preferSoftware) {
                // Data is there but no frame has ever been drawn: try the software decoder.
                nudges = 3
                preferSoftware = true
                val pos = p.currentPosition
                releasePlayer()
                startPositionMs = pos
                initPlayer()
                bufferingSince = SystemClock.elapsedRealtime()
            } else {
                nudges = 4
                p.pause()
                b.bufferBox.visibility = View.GONE
                b.txtError.text = getString(R.string.err_decoder_stuck_fmt, videoInfo ?: "?", decoderName ?: "?")
                b.txtError.visibility = View.VISIBLE
                b.btnRetry.visibility = View.VISIBLE
                b.btnRetry.requestFocus()
            }
            3 -> {
                nudges = 4
                p.pause()
                b.bufferBox.visibility = View.GONE
                b.txtError.text = getString(R.string.err_decoder_stuck_fmt, videoInfo ?: "?", decoderName ?: "?")
                b.txtError.visibility = View.VISIBLE
                b.btnRetry.visibility = View.VISIBLE
                b.btnRetry.requestFocus()
            }
        }
    }

    private fun saveProgress(force: Boolean = false) {
        val key = watchKey ?: return
        val p = player ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastProgressSave < 15_000) return
        lastProgressSave = now
        val duration = p.duration
        val pos = p.currentPosition
        if (duration == C.TIME_UNSET || duration <= 0 || pos <= 0) return
        if (p.playbackState == Player.STATE_IDLE) return
        WatchProgress.save(key, pos, duration)
    }

    private var lastHealthAt = 0L

    /** One line every five minutes while playing: memory, storage, threads, open files. A log of a long session shows what grows. */
    // Video decoding since the previous health line: frames shown and dropped, how early frames were ready, and how
    // busy the box's processors were. Tells whether a decoder (software especially) has room to spare.
    private var hvAt = 0L
    private var hvRendered = 0
    private var hvDropped = 0
    private var hvOffsetUs = 0L
    private var hvOffsetCount = 0
    private var cpuTotal = 0L
    private var cpuIdle = 0L

    private fun videoLoad(): String {
        val p = player ?: return "no player"
        val c = p.videoDecoderCounters ?: return "no video decoder"
        c.ensureUpdated()
        val now = SystemClock.elapsedRealtime()
        val secs = (now - hvAt) / 1000.0
        val fresh = hvAt == 0L || c.renderedOutputBufferCount < hvRendered   // first line, or a new decoder since
        val rendered = c.renderedOutputBufferCount - (if (fresh) 0 else hvRendered)
        val dropped = c.droppedBufferCount - (if (fresh) 0 else hvDropped)
        val offN = c.videoFrameProcessingOffsetCount - (if (fresh) 0 else hvOffsetCount)
        val offUs = c.totalVideoFrameProcessingOffsetUs - (if (fresh) 0 else hvOffsetUs)
        hvAt = now; hvRendered = c.renderedOutputBufferCount; hvDropped = c.droppedBufferCount
        hvOffsetUs = c.totalVideoFrameProcessingOffsetUs; hvOffsetCount = c.videoFrameProcessingOffsetCount
        val fps = if (!fresh && secs > 1) "%.1f fps".format(rendered / secs) else "fps ?"
        val early = if (offN > 0) "frames ready ${offUs / offN / 1000} ms early" else "frames ready ?"
        return "video ${videoInfo ?: "?"} on ${decoderName ?: "?"}: $fps, $dropped dropped, $early"
    }

    /** Whole-box processor use since the last call, from /proc/stat ("?" where Android does not let apps read it). */
    private fun cpuLoad(): String = try {
        val f = java.io.File("/proc/stat").bufferedReader().use { it.readLine() }.trim().split(Regex("\\s+")).drop(1).map { it.toLong() }
        val idle = f[3] + f.getOrElse(4) { 0L }
        val total = f.sum()
        val out = if (cpuTotal > 0 && total > cpuTotal) "cpu ${100 - (idle - cpuIdle) * 100 / (total - cpuTotal)}% of ${Runtime.getRuntime().availableProcessors()} cores" else "cpu ?"
        cpuTotal = total; cpuIdle = idle
        out
    } catch (_: Exception) {
        try { "load ${java.io.File("/proc/loadavg").readText().split(' ').take(3).joinToString(" ")} (${Runtime.getRuntime().availableProcessors()} cores)" }
        catch (_: Exception) { "cpu ?" }
    }

    private fun logHealth() {
        com.streamarc.tv.util.CrashReporter.markAlive(this)
        try { AppLog.i("Health", "${videoLoad()}; ${cpuLoad()}") } catch (_: Throwable) {}
        try {
            val rt = Runtime.getRuntime()
            val am = getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager
            val mi = android.app.ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
            val dm = android.os.Debug.MemoryInfo().also { android.os.Debug.getMemoryInfo(it) }
            val status = try { java.io.File("/proc/self/status").readLines() } catch (_: Exception) { emptyList() }
            val threads = status.firstOrNull { it.startsWith("Threads:") }?.substringAfter(':')?.trim() ?: "?"
            val fds = try { java.io.File("/proc/self/fd").list()?.size?.toString() ?: "?" } catch (_: Exception) { "?" }
            val ts = timeshift?.let { "${(it.writtenBytes() - it.baseBytes()) shr 20} MB stored" } ?: "none"
            val temp = com.streamarc.tv.util.Diagnostics.temperature()
            val thermal = com.streamarc.tv.util.Diagnostics.thermalStatus(this)
            AppLog.i("Health", "heap ${(rt.totalMemory() - rt.freeMemory()) shr 20}/${rt.maxMemory() shr 20} MB, " +
                "native ${android.os.Debug.getNativeHeapAllocatedSize() shr 20} MB, pss ${dm.totalPss shr 10} MB, " +
                "system free ${mi.availMem shr 20} MB${if (mi.lowMemory) " (LOW)" else ""}, storage free ${TimeshiftServer.freeSpaceBytes(this) shr 20} MB, " +
                "timeshift $ts, threads $threads, open files $fds, temp $temp (thermal $thermal), up ${SystemClock.elapsedRealtime() / 60_000} min")
        } catch (_: Throwable) {}
    }

    private fun releasePlayer() {
        val old = player
        old?.let { AppLog.i(TAG, "release pos=${it.currentPosition} state=${stateName(it.playbackState)}") }
        // Let go of it first: a release that takes too long reports a "timeout" error from inside release(), and that
        // error used to schedule a reconnect, which started a new player (and a new rewind buffer that kept
        // downloading) after the screen had been left. Events from a player we no longer own are ignored.
        cancelPendingSeek()
        player = null
        pv.player = null
        old?.release()
        timeshift?.close()
        timeshift = null
        // Sever every connection to the provider now, not when the pool feels like it.
        Thread { try { XtreamApi.client.connectionPool.evictAll() } catch (_: Exception) {} }.start()
    }

    // ---- Seeking ---------------------------------------------------------------

    private fun seekBy(deltaMs: Long) {
        val p = player ?: return
        pv.showController()
        val ts = timeshift
        when {
            ts != null -> {
                if (ts.rateBytesPerMs() <= 0.0) return
                // Every jump in the rewind buffer reopens the stream and resets the decoder. Pressing skip once a second
                // through the adverts did that hundreds of times an evening, which some boxes' video drivers don't
                // survive, so presses made in quick succession are added up and applied as one jump once they stop.
                seekPendingMs += deltaMs
                handler.removeCallbacks(applySeek)
                handler.postDelayed(applySeek, SEEK_SETTLE_MS)
            }
            p.isCurrentMediaItemSeekable -> {
                val duration = p.duration
                var target = p.currentPosition + deltaMs
                if (target < 0) target = 0
                if (duration != C.TIME_UNSET && target > duration) target = duration
                p.seekTo(target)
            }
            isLive -> Toast.makeText(this, R.string.seek_needs_buffer, Toast.LENGTH_LONG).show()
        }
        updateStatus()
    }

    private var seekPendingMs = 0L
    private val applySeek = Runnable { applyPendingSeek() }

    private fun cancelPendingSeek() {
        handler.removeCallbacks(applySeek)
        seekPendingMs = 0L
    }

    private fun applyPendingSeek() {
        val deltaMs = seekPendingMs
        seekPendingMs = 0L
        val p = player ?: return
        val ts = timeshift ?: return
        val rate = ts.rateBytesPerMs()
        if (rate <= 0.0 || deltaMs == 0L) return
        val posBytes = itemFromBytes + (p.currentPosition * rate).toLong()
        // "Live" is a few seconds behind the newest byte (see TimeshiftServer.liveStartOffset). Skipping forward used to
        // land 1.5 s behind it, where the player had almost nothing buffered and stalled again and again; and skipping
        // forward while already live reopened the stream there too, throwing away the cushion it had.
        val liveStart = ts.liveStartOffset()
        // The position is an estimate, so "at live" has the same few seconds of tolerance as the LIVE badge.
        if (deltaMs > 0 && posBytes >= liveStart - (rate * (BEHIND_THRESHOLD_MS + 1_000L)).toLong()) {
            AppLog.i(TAG, "skip +${deltaMs / 1000}s ignored: already at live")
            return
        }
        val target = (posBytes + (deltaMs * rate).toLong()).coerceIn(ts.baseBytes(), liveStart.coerceAtLeast(ts.baseBytes()))
        if (target == posBytes) return
        val wasPlaying = p.playWhenReady
        AppLog.i(TAG, "skip ${if (deltaMs > 0) "+" else ""}${deltaMs / 1000}s in the rewind buffer")
        itemFromBytes = target
        p.setMediaItem(MediaItem.fromUri(ts.urlFrom(target)))
        p.prepare()
        p.playWhenReady = wasPlaying
        updateStatus()
    }

    /**
     * The provider dropped and restarted the channel some time ago, and the player has now played everything that was
     * stored before that point (the relay ends an item there, because the restarted stream has a new clock). Carry on
     * from the same place with a new item. This used to throw every viewer to live the moment the provider
     * reconnected, which lost the rewind buffer of anyone who was paused or behind live.
     */
    private fun continueAfterProviderRestart(): Boolean {
        val ts = timeshift ?: return false
        val p = player ?: return false
        val from = ts.takeJoin()
        if (from < 0) return false
        AppLog.i(TAG, "provider restarted the stream; carrying on from the rewind buffer at byte $from")
        cancelPendingSeek()
        val wasPlaying = p.playWhenReady
        itemFromBytes = from
        p.setMediaItem(MediaItem.fromUri(ts.urlFrom(from)))
        p.prepare()
        p.playWhenReady = wasPlaying
        return true
    }

    private fun goLive() {
        cancelPendingSeek()
        val p = player ?: return
        pausedTotalMs = 0L; pausedSince = 0L; liveBaselineMs = C.TIME_UNSET
        val ts = timeshift
        when {
            ts != null -> {
                itemFromBytes = ts.liveStartOffset()
                p.setMediaItem(MediaItem.fromUri(ts.urlLive()))
                p.prepare()
                p.play()
            }
            p.isCurrentMediaItemLive && p.isCurrentMediaItemSeekable -> {
                p.seekToDefaultPosition()
                p.play()
            }
            else -> {
                // Raw .ts streams can't seek: reopen the stream at the live point.
                retries = 0
                releasePlayer()
                initPlayer()
            }
        }
    }

    // ---- Errors & reconnects ---------------------------------------------------

    private fun handleError(error: PlaybackException) {
        val p = player
        timeshift?.takeIf { it.neverAnswered }?.let { ts ->
            // The channel never started. When the stream server answered with an error the other format may still work;
            // when it did not answer at all, more attempts only keep the viewer waiting.
            if (!ts.unreachable && isLive && tryAlternateFormat(error)) return
            b.bufferBox.visibility = View.GONE
            b.txtError.text = getString(R.string.err_channel_no_answer)
            AppLog.e(TAG, "giving up: the provider is not sending this channel | network=${com.streamarc.tv.data.Diagnose.describeNetwork(this)}")
            b.txtError.visibility = View.VISIBLE
            b.btnRetry.visibility = View.VISIBLE
            b.btnRetry.requestFocus()
            return
        }
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW && p != null) {
            // Paused for longer than the provider keeps segments: rejoin at the live edge.
            Toast.makeText(this, R.string.live_window_lost, Toast.LENGTH_LONG).show()
            pausedTotalMs = 0L; pausedSince = 0L; liveBaselineMs = C.TIME_UNSET
            p.seekToDefaultPosition()
            p.prepare()
            return
        }
        val transient = error.errorCode in 2000..2999 || // network / IO
            error.errorCode == PlaybackException.ERROR_CODE_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED
        if (isLive && transient && retries < MAX_RETRIES) {
            retries++
            val delay = 1000L * retries
            b.bufferBox.visibility = View.VISIBLE
            b.txtBuffer.text = getString(R.string.reconnecting_fmt, retries, MAX_RETRIES)
            // Tear down and reopen off the listener callback.
            pendingRetry = Runnable { pendingRetry = null; releasePlayer(); initPlayer() }
                .also { handler.postDelayed(it, delay) }
            return
        }
        if (isLive && tryAlternateFormat(error)) return
        b.bufferBox.visibility = View.GONE
        b.txtError.text = describeError(error)
        AppLog.e(TAG, "giving up: ${b.txtError.text} | bytes=$bytesLoaded loads=$loadsStarted video=$videoInfo decoder=$decoderName firstFrame=$firstFrame " +
            "network=${com.streamarc.tv.data.Diagnose.describeNetwork(this)} | ${com.streamarc.tv.data.Diagnose.chain(error)}")
        b.txtError.visibility = View.VISIBLE
        b.btnRetry.visibility = View.VISIBLE
        b.btnRetry.requestFocus()
    }

    /**
     * Some channels only work as HLS and some only as raw TS. When one fails, quietly try the other
     * once before showing an error. With a storage buffer (always TS through the relay) the other
     * format is the plain HLS stream.
     */
    private fun tryAlternateFormat(error: PlaybackException): Boolean {
        if (triedAlternate) return false
        val base = url.removeSuffix(".m3u8").removeSuffix(".ts")
        if (base == url) return false
        val onDisk = BufferLevel.from(prefs.bufferLevel).onDisk && !noTimeshift
        val newUrl = when {
            onDisk -> { noTimeshift = true; "$base.m3u8" }
            url.endsWith(".m3u8") -> "$base.ts"
            else -> "$base.m3u8"
        }
        triedAlternate = true
        AppLog.w(TAG, "format fallback after ${error.errorCodeName}: ${AppLog.safeUrl(url)} -> ${AppLog.safeUrl(newUrl)}")
        Toast.makeText(this, R.string.trying_other_format, Toast.LENGTH_SHORT).show()
        url = newUrl
        retries = 0; nudges = 0
        cancelRetry()
        releasePlayer()
        initPlayer()
        return true
    }

    // ---- Channel up / down -------------------------------------------------------

    private var zapFocusId: Int? = null
    private var zapFocusUntil = 0L

    private fun focusZapButton() {
        val v = zapFocusId?.let { pv.findViewById<View>(it) } ?: return
        if (!v.isFocused && v.isShown) v.requestFocus()
    }

    /**
     * Swapping the player hides and re-shows the controls, and focus then falls on the first button. The controls
     * come back over a few frames, so keep putting focus back on the CH button until they have settled.
     */
    private fun restoreZapFocus() {
        if (zapFocusId == null || isFinishing || isDestroyed) return
        focusZapButton()
        if (SystemClock.elapsedRealtime() < zapFocusUntil) pv.postDelayed({ restoreZapFocus() }, 60L) else zapFocusId = null
    }

    private fun zapBy(delta: Int) {
        val s = com.streamarc.tv.player.ChannelQueue.step(delta) ?: return
        val svc = com.streamarc.tv.player.ChannelQueue.service ?: return
        val acct = prefs.account(svc) ?: return
        val newUrl = try { XtreamApi.streamUrl(svc, acct, s, prefs.liveFormat, true) } catch (e: Exception) { return }
        AppLog.i(TAG, "channel ${if (delta > 0) "up" else "down"} -> '${s.name}'")
        url = newUrl
        title = s.name ?: ""
        b.txtTitle.text = title
        retries = 0; nudges = 0
        triedAlternate = false; noTimeshift = false
        guideStream = s
        b.txtNow.visibility = View.GONE
        cancelRetry()
        // Swapping the player makes the controls lose focus, which then landed on the first button ("Audio &
        // subtitles"): pressing OK again to keep changing channel opened the track picker instead.
        val zapButton = currentFocus?.id?.takeIf { it == R.id.btnChannelUp || it == R.id.btnChannelDown }
        releasePlayer()
        initPlayer()
        pv.showController()   // brings up the title so the new channel is named
        zapFocusId = zapButton
        zapFocusUntil = SystemClock.elapsedRealtime() + 2_500L
        restoreZapFocus()
        refreshNowPlaying(force = true)
    }

    // ---- Audio and subtitle tracks ---------------------------------------------------

    private class TrackChoice(val label: String, val action: () -> Unit)

    private fun shortCodec(mime: String?): String = when {
        mime == null -> ""
        mime == "audio/mp4a-latm" -> "AAC"
        mime == "audio/ac3" -> "Dolby Digital"
        mime == "audio/eac3" || mime == "audio/eac3-joc" -> "Dolby Digital Plus"
        mime == "audio/mpeg-L2" -> "MP2"
        mime == "audio/mpeg" -> "MP3"
        mime == "audio/true-hd" -> "TrueHD"
        mime.startsWith("audio/vnd.dts") -> "DTS"
        else -> mime.substringAfter('/')
    }

    private fun channelLayout(n: Int) = when (n) { 1 -> "mono"; 2 -> "stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "$n ch" }

    private fun trackName(f: Format, number: Int, audio: Boolean): String {
        val lang = f.language?.takeIf { it != "und" && it.isNotBlank() }
            ?.let { java.util.Locale(it).displayLanguage.replaceFirstChar { c -> c.titlecase() } }
        val main = f.label?.takeIf { it.isNotBlank() } ?: lang ?: getString(R.string.track_number_fmt, number)
        val extra = ArrayList<String>()
        if (f.label != null && lang != null && !f.label!!.contains(lang, ignoreCase = true)) extra.add(lang)
        if (audio) {
            if (f.channelCount > 0) extra.add(channelLayout(f.channelCount))
            shortCodec(f.sampleMimeType).takeIf { it.isNotEmpty() }?.let { extra.add(it) }
        }
        return if (extra.isEmpty()) main else "$main · ${extra.joinToString(" · ")}"
    }

    /** Lists the audio and subtitle tracks of the stream; choosing one switches to it and remembers the language. */
    private fun showTrackPicker() {
        val p = player ?: return
        val choices = ArrayList<TrackChoice>()
        val textDisabled = p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)
        var audioNo = 0
        var textNo = 0
        for (g in p.currentTracks.groups) {
            if (g.type != C.TRACK_TYPE_AUDIO && g.type != C.TRACK_TYPE_TEXT) continue
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                val audio = g.type == C.TRACK_TYPE_AUDIO
                val n = if (audio) ++audioNo else ++textNo
                val name = trackName(f, n, audio)
                val on = g.isTrackSelected(i) && (audio || !textDisabled)
                val label = (if (on) "✓ " else "") + getString(if (audio) R.string.tracks_audio_fmt else R.string.tracks_subtitle_fmt, name)
                val group = g
                val index = i
                choices.add(TrackChoice(label) {
                    val params = p.trackSelectionParameters.buildUpon()
                        .setOverrideForType(androidx.media3.common.TrackSelectionOverride(group.mediaTrackGroup, index))
                    if (audio) {
                        f.language?.takeIf { it != "und" }?.let { prefs.audioLanguage = it }
                    } else {
                        params.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
                        f.language?.takeIf { it != "und" }?.let { prefs.subtitleLanguage = it }
                    }
                    p.trackSelectionParameters = params.build()
                })
            }
        }
        if (textNo > 0) {
            choices.add(TrackChoice((if (textDisabled) "✓ " else "") + getString(R.string.tracks_subtitles_off)) {
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build()
            })
        }
        if (choices.size <= 1 && audioNo <= 1 && textNo == 0) {
            Toast.makeText(this, R.string.tracks_none, Toast.LENGTH_LONG).show()
            return
        }
        FocusDialog(this)
            .setTitle(R.string.tracks_title)
            .setItems(choices.map { it.label }.toTypedArray()) { _, which -> choices[which].action() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun describeError(error: PlaybackException): String =
        describeIo(error) ?: getString(R.string.playback_failed_fmt, error.errorCodeName)

    /** Human words for the network failure inside an ExoPlayer error chain, or null if it isn't one. */
    private fun describeIo(error: Throwable): String? {
        var cause: Throwable? = error
        while (cause != null) {
            when (cause) {
                is HttpDataSource.InvalidResponseCodeException -> {
                    val code = cause.responseCode
                    return when (code) {
                        403, 429, 458, 509 -> getString(R.string.err_stream_limit_fmt, code)
                        404 -> getString(R.string.err_not_found_fmt, code)
                        else -> getString(R.string.err_http_fmt, code)
                    }
                }
                is java.net.SocketTimeoutException -> return getString(R.string.err_timeout)
                is java.net.UnknownHostException -> return getString(R.string.err_dns)
                is java.net.ConnectException -> return getString(R.string.err_connect)
            }
            cause = cause.cause
        }
        return null
    }

    /**
     * If no decoder on this device can handle the video (or the audio), say so straight away
     * with the format names rather than buffering forever. Video: stop and offer "Try anyway";
     * audio only: keep playing silently and say why.
     */
    private fun checkFormatSupport(p: ExoPlayer, tracks: androidx.media3.common.Tracks) {
        if (formatChecked) return
        val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (video.isEmpty() && audio.isEmpty()) return
        formatChecked = true
        fun handled(g: androidx.media3.common.Tracks.Group) = (0 until g.length).any { g.getTrackSupport(it) == C.FORMAT_HANDLED }
        val badVideo = video.isNotEmpty() && video.none { handled(it) }
        val badAudio = audio.isNotEmpty() && audio.none { handled(it) }
        if (!badVideo && !badAudio) return
        val names = listOfNotNull(
            video.firstOrNull()?.getTrackFormat(0)?.let { codecName(it) }?.let { if (badVideo) "$it (video)" else null },
            audio.firstOrNull()?.getTrackFormat(0)?.let { codecName(it) }?.let { if (badAudio) "$it (audio)" else null },
        ).joinToString(", ")
        AppLog.w(TAG, "unsupported on this device: $names (forceTry=$forceTry)")
        if (badVideo && !forceTry) {
            p.pause()
            b.bufferBox.visibility = View.GONE
            b.txtError.text = getString(R.string.err_unsupported_fmt, names)
            b.txtError.visibility = View.VISIBLE
            b.btnRetry.text = getString(R.string.try_anyway)
            b.btnRetry.visibility = View.VISIBLE
            b.btnRetry.setOnClickListener {
                forceTry = true; retries = 0; nudges = 0
                b.btnRetry.text = getString(R.string.retry)
                releasePlayer(); initPlayer()
            }
            b.btnRetry.requestFocus()
        } else if (badAudio) {
            Toast.makeText(this, getString(R.string.no_audio_fmt, names), Toast.LENGTH_LONG).show()
        }
    }

    private fun codecName(f: Format): String {
        val mime = f.sampleMimeType ?: return "?"
        val codecs = f.codecs.orEmpty()
        return when {
            mime == "video/hevc" && (codecs.startsWith("hvc1.2") || codecs.startsWith("hev1.2")) -> "HEVC 10-bit (H.265 Main 10)"
            mime == "video/hevc" -> "HEVC (H.265)"
            mime == "video/avc" -> "H.264"
            mime == "video/av01" -> "AV1"
            mime == "video/x-vnd.on2.vp9" -> "VP9"
            mime == "audio/eac3" || mime == "audio/eac3-joc" -> "Dolby Digital Plus (E-AC3)"
            mime == "audio/ac3" -> "Dolby Digital (AC3)"
            mime == "audio/true-hd" -> "Dolby TrueHD"
            mime.startsWith("audio/vnd.dts") -> "DTS"
            mime == "audio/mp4a-latm" -> "AAC"
            else -> mime
        } + if (codecs.isNotBlank()) " · $codecs" else ""
    }

    private fun stateName(s: Int) = when (s) {
        Player.STATE_IDLE -> "IDLE"; Player.STATE_BUFFERING -> "BUFFERING"; Player.STATE_READY -> "READY"; Player.STATE_ENDED -> "ENDED"; else -> "$s"
    }

    private fun cancelRetry() {
        pendingRetry?.let { handler.removeCallbacks(it) }
        pendingRetry = null
    }

    // ---- Status line -----------------------------------------------------------

    /** What's on now and next for a channel opened from the guide; shown under the title while the controls are up. */
    private fun refreshNowPlaying(force: Boolean = false) {
        val s = guideStream ?: return
        val svc = guideService ?: return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - nowCheckedAt < 20_000) return
        nowCheckedAt = now
        val id = s.streamId
        val list = com.streamarc.tv.data.EpgCache.guideFor(svc, s.epgChannelId, s.name)
            ?: id?.let { com.streamarc.tv.data.EpgCache.peek(svc, it) }
        if (list == null) {
            // Look the channel up on its own, once. When the panel's per-channel listings are switched off (after
            // too many empty answers) that lookup returns at once without remembering anything, and the follow-up
            // call used to start the lookup again, and again: an endless loop on the screen's thread that froze
            // the app the moment a channel with no guide entry started playing.
            val account = prefs.account(svc)
            if (id != null && account != null && !nowFetching && nowFetchedFor != id) {
                nowFetching = true
                nowFetchedFor = id
                lifecycleScope.launch {
                    try { com.streamarc.tv.data.EpgCache.get(svc, account, id) } catch (_: Exception) {} finally { nowFetching = false }
                    if (!isDestroyed) refreshNowPlaying(force = true)
                }
            }
            b.txtNow.visibility = View.GONE
            return
        }
        val sec = System.currentTimeMillis() / 1000
        val cur = list.firstOrNull { it.isOnNow(sec) }
        val next = list.filter { it.start >= (cur?.end ?: sec) }.minByOrNull { it.start }
        val text = listOfNotNull(
            cur?.let { getString(R.string.on_now_fmt, it.title, com.streamarc.tv.data.Format.timeRange(it.start, it.end)) },
            next?.let { getString(R.string.on_next_fmt, it.title, com.streamarc.tv.data.Format.time(it.start)) }
        ).joinToString("\n")
        b.txtNow.text = text
        b.txtNow.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
    }

    /** How far behind the newest video this channel was when it opened (the provider's opening burst); -1 until known. */
    private var openSlackMs = -1L

    /** "Buffering…" is for a viewer who is waiting for the picture, not for one who has paused it. */
    private fun showBuffering(p: ExoPlayer) {
        if (pendingRetry != null || player !== p) return
        b.bufferBox.visibility = if (p.playbackState == Player.STATE_BUFFERING && p.playWhenReady) View.VISIBLE else View.GONE
    }

    /**
     * A channel that has just been opened plays only two or three seconds behind the newest video, so any hiccup in
     * the provider's delivery showed as "Buffering". While the player holds less than a few seconds, play 3% slow
     * (the sound keeps its pitch) until a cushion has built up, then carry on at normal speed. A viewer who is paused
     * or rewound has plenty buffered and is never slowed.
     */
    private fun tuneLiveSpeed(p: ExoPlayer) {
        if (timeshift == null || p.playbackState != Player.STATE_READY || !p.playWhenReady) return
        // Providers send the first seconds of a channel in a burst: let that arrive before judging the cushion.
        if (p.currentPosition < 2_000L && p.playbackParameters.speed == 1f) return
        val buffered = p.totalBufferedDuration
        val speed = p.playbackParameters.speed
        val want = when {
            buffered < CUSHION_LOW_MS -> CUSHION_SPEED
            buffered >= CUSHION_FULL_MS -> 1f
            else -> speed
        }
        if (want != speed) {
            AppLog.i(TAG, "live cushion ${buffered}ms: playing at ${want}x")
            p.setPlaybackSpeed(want)
        }
    }

    private fun updateStatus() {
        val p = player ?: return
        if (isLive) tuneLiveSpeed(p)
        refreshNowPlaying()
        SystemClock.elapsedRealtime().let { t -> if (t - lastHealthAt > HEALTH_EVERY_MS) { lastHealthAt = t; logHealth() } }
        if (!isLive) saveProgress()
        watchdog(p)
        if (p.playbackState == Player.STATE_BUFFERING && pendingRetry == null) {
            val ready = (p.totalBufferedDuration / 1000).toInt()
            val waited = (SystemClock.elapsedRealtime() - bufferingSince) / 1000
            val head = if (ready > 0) getString(R.string.buffering_fmt, ready) else getString(R.string.buffering)
            val detail = if (waited >= 3) "\n" + getString(
                R.string.buffer_detail_fmt, UpdateChecker.formatSize(bytesLoaded), waited,
                if (loadsStarted == 0) getString(R.string.connecting) else ""
            ).trimEnd() +
                (if (waited >= 6) "\n" + getString(R.string.video_detail_fmt, videoInfo ?: "?", decoderName ?: "?",
                    getString(if (firstFrame) R.string.frame_yes else R.string.frame_no)) else "") +
                (lastLoadError?.let { "\n$it" } ?: "") else ""
            b.txtBuffer.text = head + detail
        }
        if (!isLive) return
        val behindMs = behindLiveMs(p)
        val paused = !p.playWhenReady
        // With the rewind buffer, live playback sits up to the relay's headroom behind the newest byte.
        // A provider sends the first seconds of a channel in one burst, so a channel that has only just been opened is
        // already that far behind the newest video (19 seconds on one provider). The viewer has not rewound anything:
        // that is where live is for them, not "0:19 behind live".
        if (openSlackMs < 0L && timeshift != null && itemFromBytes == 0L && p.isPlaying && p.currentPosition in 3_000L..20_000L &&
            pausedTotalMs == 0L && pausedSince == 0L && seekPendingMs == 0L) {
            openSlackMs = behindMs.coerceAtMost(MAX_OPEN_SLACK_MS)
            AppLog.i(TAG, "opened ${behindMs}ms behind the newest video; counting that as live")
        }
        val liveSlackMs = if (timeshift != null) maxOf(TimeshiftServer.LIVE_HEADROOM_MS, openSlackMs) else 0L
        behindNow = paused || behindMs >= BEHIND_THRESHOLD_MS + liveSlackMs
        // "Live" sits a few seconds behind the newest video; the bar shows that as the live end, not as rewound.
        updateLiveBar(if (behindNow) behindMs else 0L)
        b.txtLiveStatus.text = when {
            paused -> getString(R.string.paused_behind_fmt, clock(behindMs))
            behindNow -> getString(R.string.behind_live_fmt, clock(behindMs))
            else -> getString(R.string.live_now)
        }
        b.txtLiveStatus.isSelected = behindNow
    }

    /**
     * On a live channel the player's own clock and progress bar are hidden: its position restarts at 0:00 with every
     * skip and a live stream has no length, so they showed a meaningless time and "00:00". With the rewind buffer a
     * bar of our own shows instead how much is stored (on the left, as time before live) and where playback is in it.
     */
    private val timeRowView: View? by lazy { pv.findViewById(R.id.timeRow) }
    private val liveRowView: View? by lazy { pv.findViewById(R.id.liveRow) }
    private val liveBackView: android.widget.TextView? by lazy { pv.findViewById(R.id.txtLiveBack) }
    private val liveProgressView: android.widget.ProgressBar? by lazy { pv.findViewById(R.id.liveProgress) }

    private fun updateLiveBar(behindMs: Long) {
        val timeRow = timeRowView ?: return
        val liveRow = liveRowView ?: return
        if (timeRow.visibility != View.GONE) timeRow.visibility = View.GONE
        // Nothing to draw while the controls are hidden.
        if (!pv.isControllerFullyVisible) return
        val ts = timeshift
        val rate = ts?.rateBytesPerMs() ?: 0.0
        if (ts == null || rate <= 0.0) { liveRow.visibility = View.GONE; return }
        liveRow.visibility = View.VISIBLE
        val storedMs = ((ts.writtenBytes() - ts.baseBytes()) / rate).toLong().coerceAtLeast(1L)
        val back = getString(R.string.live_bar_back_fmt, clock(storedMs))
        if (liveBackView?.text?.toString() != back) liveBackView?.text = back
        liveProgressView?.progress =
            (1000 - behindMs.coerceIn(0L, storedMs) * 1000 / storedMs).toInt()
    }

    private fun behindLiveMs(p: ExoPlayer): Long {
        val paused = if (pausedSince != 0L) SystemClock.elapsedRealtime() - pausedSince else 0L
        val pausedEstimate = pausedTotalMs + paused
        timeshift?.let { ts ->
            if (ts.jumped) {
                ts.jumped = false
                Toast.makeText(this, R.string.timeshift_window_lost, Toast.LENGTH_LONG).show()
            }
            val rate = ts.rateBytesPerMs()
            if (rate <= 0.0) return pausedEstimate
            val posBytes = itemFromBytes + ((p.currentPosition + seekPendingMs) * rate).toLong()
            return ((ts.writtenBytes() - posBytes) / rate).toLong().coerceIn(0L, ((ts.writtenBytes() - ts.baseBytes()) / rate).toLong())
        }
        if (p.isCurrentMediaItemLive && p.currentLiveOffset != C.TIME_UNSET) {
            val base = if (liveBaselineMs == C.TIME_UNSET) p.currentLiveOffset else liveBaselineMs
            return maxOf(pausedEstimate, p.currentLiveOffset - base)
        }
        return pausedEstimate
    }

    private fun clock(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s % 3600) / 60, s % 60)
        else "%d:%02d".format(s / 60, s % 60)
    }

    private fun hideSystemUi() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, b.root).let {
            it.hide(WindowInsetsCompat.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    companion object {
        private const val TAG = "Player"
        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_LIVE = "live"
        private const val EXTRA_KEY = "key"
        private const val EXTRA_ZAP = "zap"
        private const val MAX_RETRIES = 4
        private const val LIVE_REBUFFER_MS = 3_000
        /** Software decoding counts as falling behind at this many dropped frames within the window. */
        private const val SOFTWARE_DROP_LIMIT = 150
        private const val SOFTWARE_DROP_WINDOW_MS = 20_000L
        private const val MAX_OPEN_SLACK_MS = 45_000L
        /** Live cushion: below the first, play at [CUSHION_SPEED]; back to normal speed at the second. */
        private const val CUSHION_LOW_MS = 5_000L
        private const val CUSHION_FULL_MS = 8_000L
        private const val CUSHION_SPEED = 0.97f
        private const val BEHIND_THRESHOLD_MS = 2_000L
        private const val SEEK_STEP_MS = 10_000L
        /** One skip back, plus a little, stays in memory behind the playhead for films and episodes. */
        private const val VOD_BACK_BUFFER_MS = 12_000
        private const val LOW_RAM_VOD_BYTES = 80 shl 20
        /** How long after the last skip press the rewind buffer jumps (presses before that are added together). */
        private const val SEEK_SETTLE_MS = 1_200L
        /** How often the player writes its Health line (memory, storage, temperature) while a screen is open. */
        private const val HEALTH_EVERY_MS = 120_000L
        private const val NEXT_COUNTDOWN_S = 10
        private const val MAX_AUTO_PLAYS = 3
        /** BlueStacks, Genymotion, the Android emulator: x86 builds or telltale fingerprints. */
        val isEmulator: Boolean by lazy {
            val abis = android.os.Build.SUPPORTED_ABIS.joinToString().lowercase()
            val fp = (android.os.Build.FINGERPRINT + android.os.Build.MANUFACTURER + android.os.Build.MODEL + android.os.Build.PRODUCT + android.os.Build.HARDWARE).lowercase()
            // Not "generic": some real TV boxes carry it in their build fingerprint, and being taken for an emulator
            // put them on software decoding and the slower video view for everything. Emulator images built on the
            // generic Android target are caught by their x86 processor or the other names here.
            abis.contains("x86") || listOf("vbox", "bluestacks", "genymotion", "goldfish", "ranchu", "emulator", "sdk_gphone", "nox", "ldplayer", "memu")
                .any { fp.contains(it) }
        }
        /** For the loopback timeshift relay: it reconnects upstream for up to 90 s, so wait it out. */
        private val relayClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(120, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
                .build()
        }

        /** Same pool as the API client, with streaming timeouts. */
        private val playerClient by lazy {
            XtreamApi.client.newBuilder()
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
                .callTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS)
                .followRedirects(true).followSslRedirects(true)
                .build()
        }
        /** [zap]: opened from the guide, so channel up / down can use the guide's channel list. */
        fun intent(ctx: Context, url: String, title: String, live: Boolean, watchKey: String? = null, zap: Boolean = false): Intent =
            Intent(ctx, PlayerActivity::class.java)
                .putExtra(EXTRA_URL, url)
                .putExtra(EXTRA_TITLE, title)
                .putExtra(EXTRA_LIVE, live)
                .putExtra(EXTRA_KEY, watchKey)
                .putExtra(EXTRA_ZAP, zap)
    }
}
