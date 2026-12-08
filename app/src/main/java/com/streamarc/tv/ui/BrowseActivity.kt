package com.streamarc.tv.ui

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.streamarc.tv.R
import com.streamarc.tv.data.Account
import com.streamarc.tv.data.CatalogCache
import com.streamarc.tv.data.Category
import com.streamarc.tv.data.ContentKind
import com.streamarc.tv.data.EpgCache
import com.streamarc.tv.data.EpgProgramme
import com.streamarc.tv.data.Format
import com.streamarc.tv.data.Prefs
import com.streamarc.tv.data.Service
import com.streamarc.tv.data.Stream
import com.streamarc.tv.data.WatchProgress
import com.streamarc.tv.data.XtreamApi
import com.streamarc.tv.util.AppLog
import com.streamarc.tv.databinding.ActivityBrowseBinding
import com.streamarc.tv.databinding.ItemCategoryBinding
import com.streamarc.tv.databinding.ItemCategoryChipBinding
import com.streamarc.tv.databinding.ItemStreamBinding
import com.streamarc.tv.update.UpdateChecker
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch

/**
 * Category + content browser. For Live TV this is the TV guide: each channel
 * row shows what's on now (with progress) and next, and the panel above the
 * list details the focused channel. Holding OK on any item opens a context
 * menu with Play and Add/Remove favorites.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class BrowseActivity : AppCompatActivity() {

    private lateinit var b: ActivityBrowseBinding
    private lateinit var service: Service
    private lateinit var prefs: Prefs
    private lateinit var account: Account

    /** What is being browsed: LIVE for the guide, MOVIE or SERIES for the VOD tabs. */
    private var kind: ContentKind = ContentKind.LIVE
    private val isLive: Boolean get() = kind == ContentKind.LIVE
    /** The channels currently listed in the guide (after filters), used for channel up / down in the player. */
    private var visibleStreams: List<Stream> = emptyList()
    /** Genre the movie / show list is narrowed to, or null for all. */
    private var genreFilter: String? = null
    /** The live guide running on the VOD account: the provider's 24/7 channels. */
    private val twentyFourSeven: Boolean get() = isLive && service.kind != ContentKind.LIVE

    private val picker = FolderPicker(this)
    private val categoryAdapter = CategoryAdapter { cat -> selectCategory(cat) }
    private val streamAdapter = StreamAdapter({ s -> play(s) }, { s -> showItemMenu(s) })

    private var allStreams: List<Stream> = emptyList()
    private val streamCache = HashMap<String?, List<Stream>>()
    private var loadJob: Job? = null
    private var selectedCategoryId: String? = null
    private var favoritesMode = false
    private var guideReady = false
    private var prefetchJob: Job? = null

    /** Small live preview in the guide panel. */
    private var preview: androidx.media3.exoplayer.ExoPlayer? = null
    private var previewStream: Stream? = null
    private var pendingDetails: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityBrowseBinding.inflate(layoutInflater)
        setContentView(b.root)
        Edge.pad(b.root)
        prefs = Prefs(this)
        service = Service.valueOf(intent.getStringExtra(EXTRA_SERVICE) ?: Service.LIVE.name)
        com.streamarc.tv.data.MemoryScope.enter(this, service)

        val acct = prefs.account(service)
        if (acct == null) {
            startActivity(LoginActivity.intent(this, service))
            finish()
            return
        }
        account = acct
        kind = intent.getStringExtra(EXTRA_KIND)?.let { runCatching { ContentKind.valueOf(it) }.getOrNull() } ?: service.kind
        pendingCategory = intent.getStringExtra(EXTRA_CATEGORY)
        if (intent.getBooleanExtra(EXTRA_SEARCH, false)) b.inputSearch.post { b.inputSearch.requestFocus() }

        b.txtTitle.text = if (twentyFourSeven) getString(R.string.channels_247_title) else if (isLive) getString(R.string.tv_guide) else service.title
        b.btnBack.setOnClickListener { finish() }
        b.btnProfile.setOnClickListener { startActivity(ProfileActivity.intent(this, service)) }
        b.btnMulti.visibility = if (isLive && !twentyFourSeven) View.VISIBLE else View.GONE
        b.btnRefreshGuide.visibility = if (isLive) View.VISIBLE else View.GONE
        b.btnSort.visibility = if (isLive) View.GONE else View.VISIBLE
        b.btnSort.setOnClickListener { showSortFilter() }
        b.btnMulti.setOnClickListener { startActivity(MultiViewActivity.intent(this, service)) }

        applyCategoryLayout()

        if (service.kind != ContentKind.LIVE && !isLive) {
            b.btnTabMovies.setOnClickListener { switchKind(ContentKind.MOVIE) }
            b.btnTabSeries.setOnClickListener { switchKind(ContentKind.SERIES) }
            b.btnTabDownloads.setOnClickListener { startActivity(TransfersActivity.intent(this, com.streamarc.tv.transfer.TransferType.DOWNLOAD)) }
            renderTabs()
        }

        if (isLive) {
            b.panelEpg.visibility = View.VISIBLE
            b.txtPanelChannel.text = getString(R.string.tv_guide)
            b.txtPanelNow.text = ""
            b.txtPanelDesc.text = getString(R.string.hold_ok_hint)
            b.txtPanelUpcoming.text = ""
            b.listStreams.visibility = View.GONE
            b.epgGrid.visibility = View.VISIBLE
            b.epgGrid.guideLookup = { ch -> EpgCache.guideFor(service, ch.epgChannelId, ch.name) }
            loadGuide(force = false)
            b.btnRefreshGuide.setOnClickListener { askGuideRefresh() }
            b.epgGrid.listener = object : EpgGridView.Listener {
                override fun onFocusChanged(channel: Stream, programme: EpgProgramme?) {
                    // Filling the panel above the grid (logo, title, description) lays that panel out again; doing it
                    // for every row passed while scrolling made each step slower than a frame. It follows the
                    // highlight a moment after it settles instead.
                    pendingDetails?.let { b.epgGrid.removeCallbacks(it) }
                    val r = Runnable {
                        pendingDetails = null
                        if (isDestroyed) return@Runnable
                        showChannelDetails(channel, channel.streamId?.let { EpgCache.peek(service, it) }, programme)
                        // "OK again for full screen" is only true while the highlighted channel is the one previewing.
                        val previewing = preview != null && previewStream?.streamId != null && previewStream?.streamId == channel.streamId
                        b.txtPreviewHint.visibility = if (previewing) View.VISIBLE else View.GONE
                    }
                    pendingDetails = r
                    b.epgGrid.postDelayed(r, 70L)
                }
                override fun onChannelClick(channel: Stream) {
                    if (previewStream?.streamId != null && previewStream?.streamId == channel.streamId) play(channel)
                    else startPreview(channel)
                }
                override fun onChannelLongClick(channel: Stream) = showItemMenu(channel)
                override fun onNeedEpg(channel: Stream) {
                    val id = channel.streamId ?: return
                    lifecycleScope.launch {
                        // Prefer the whole-guide download when it is in use; fall back to the
                        // per-channel call for channels it doesn't cover.
                        if (prefs.guideMode != "channel" && !(prefs.guideMode == "auto" && prefs.guideSize(service) > FULL_GUIDE_LIMIT)) {
                            EpgCache.loadGuide(service, account)
                        }
                        val fromGuide = EpgCache.guideFor(service, channel.epgChannelId, channel.name)
                        val list = fromGuide ?: EpgCache.get(service, account, id)
                        b.epgGrid.setEpg(id, list)
                    }
                }
            }
        } else {
            b.panelEpg.visibility = View.GONE
            streamAdapter.grid = true
            streamAdapter.columns = resources.getInteger(R.integer.poster_columns)
            streamAdapter.watchKey = { s -> if (kind == ContentKind.MOVIE) s.streamId?.let { WatchProgress.movieKey(service, it) } else null }
            b.listStreams.layoutManager = FocusGridLayoutManager(this, streamAdapter.columns)
            b.listStreams.adapter = streamAdapter
        }

        b.inputSearch.doAfterTextChanged { applyFilter() }

        loadCategories()
    }

    override fun onResume() {
        super.onResume()
        // If the user signed out from the profile screen, leave.
        if (!prefs.isSignedIn(service)) finish()
        // Watched marks may have changed in the player; the time zone may have changed in Settings.
        // Refreshed in place, so the remote's highlight stays on the poster it was on.
        if (streamAdapter.grid) streamAdapter.refresh()
        if (isLive) b.epgGrid.invalidate()
    }

    override fun onStart() {
        super.onStart()
        if (isLive) previewStream?.let { startPreview(it) }
    }

    override fun onStop() {
        super.onStop()
        if (isLive) b.epgGrid.trimMemory()
        releasePreview()
    }

    private fun startPreview(stream: Stream) {
        val url = try { XtreamApi.streamUrl(service, account, stream, prefs.liveFormat, isLive) } catch (_: Exception) { return }
        previewStream = stream
        val player = preview ?: buildPreviewPlayer().also { preview = it }
        b.previewPlayer.player = player
        b.previewPlayer.visibility = View.VISIBLE
        b.imgPanelLogo.visibility = View.GONE
        b.txtPreviewHint.visibility = View.VISIBLE
        player.setMediaItem(androidx.media3.common.MediaItem.fromUri(url))
        player.playWhenReady = true
        player.prepare()
    }

    private fun buildPreviewPlayer(): androidx.media3.exoplayer.ExoPlayer {
        val http = androidx.media3.datasource.DefaultHttpDataSource.Factory()
            .setUserAgent(XtreamApi.USER_AGENT)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(30_000)
        return androidx.media3.exoplayer.ExoPlayer.Builder(this)
            .setMediaSourceFactory(
                androidx.media3.exoplayer.source.DefaultMediaSourceFactory(this)
                    .setDataSourceFactory(androidx.media3.datasource.DefaultDataSource.Factory(this, http))
            )
            .build()
            .also { p ->
                p.addListener(object : androidx.media3.common.Player.Listener {
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        Toast.makeText(this@BrowseActivity, "Preview failed: ${error.errorCodeName}", Toast.LENGTH_SHORT).show()
                    }
                })
            }
    }

    private fun releasePreview() {
        b.previewPlayer.player = null
        if (preview != null) com.streamarc.tv.player.TimeshiftServer.noteOtherStreamClosed()
        preview?.release()
        preview = null
        b.previewPlayer.visibility = View.GONE
        b.txtPreviewHint.visibility = View.GONE
        b.imgPanelLogo.visibility = View.VISIBLE
    }

    /** Portrait phones get a horizontal chip row so the content gets the full width. */
    private fun compactCategories(): Boolean =
        resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_PORTRAIT &&
            resources.configuration.smallestScreenWidthDp < 600

    /** Refresh button: choose how much guide to fetch (Auto / whole / per channel), then fetch it now. */
    private fun askGuideRefresh() {
        GuideRefresh.askMode(this, prefs) {
            Toast.makeText(this, R.string.guide_refreshing, Toast.LENGTH_SHORT).show()
            loadGuide(force = true)
        }
    }

    /** Downloads (or refreshes) the programme guide and fills the grid; [force] ignores the cached copy's age. */
    private fun loadGuide(force: Boolean) {
        lifecycleScope.launch {
            val forced = force
                val mode = prefs.guideMode
                val remembered = prefs.guideSize(service)
                val usePerChannel = mode == "channel" || (mode == "auto" && remembered > FULL_GUIDE_LIMIT)
                AppLog.i("Epg", "guide mode=$mode remembered=${remembered / (1024 * 1024)}MB perChannel=$usePerChannel forced=$forced " +
                    "channels=${allStreams.size} shortEpgPaused=${EpgCache.shortEpgPaused(service)}")
                var lastBytes = 0L
                val ok = if (usePerChannel) {
                    false   // rows are filled channel by channel below
                } else {
                    showGuideProgress(getString(R.string.guide_downloading), null)
                    EpgCache.loadGuide(service, account, force = forced, onProgress = { bytes, total ->
                        lastBytes = bytes
                        if (mode == "auto" && bytes > FULL_GUIDE_LIMIT) {
                            // Far too big to pull on every refresh: remember that and switch to
                            // per-channel lookups, which only fetch the channels you actually list.
                            prefs.setGuideSize(service, bytes)
                            throw XtreamApi.GuideTooLarge(bytes)
                        }
                        val exact = total > 0
                        val estimate = when {
                            exact -> total
                            remembered > 0 -> remembered
                            else -> 25L * 1024 * 1024
                        }
                        val shown = maxOf(estimate, bytes + 1)
                        val pct = (bytes * 100 / shown).toInt().coerceIn(0, 99)
                        runOnUiThread {
                            val text = getString(
                                R.string.guide_downloading_pct_fmt,
                                UpdateChecker.formatSize(bytes),
                                (if (exact) "" else "~") + UpdateChecker.formatSize(shown),
                                pct
                            )
                            showGuideProgress(text, (bytes * 1000 / shown).toInt())
                        }
                    })
                }
                if (ok && lastBytes > 0) prefs.setGuideSize(service, lastBytes)
                if (ok) b.epgGrid.guideLoaded()
                guideReady = true
                prefetchEpg()
            if (forced) b.epgGrid.invalidate()
        }
    }

    private fun applyCategoryLayout() {
        val compact = compactCategories()
        categoryAdapter.chips = compact
        placeTabs(compact)
        // Portrait phones: keep the guide panel short so the grid gets the height.
        b.txtPanelDesc.visibility = if (compact) View.GONE else View.VISIBLE
        b.txtPanelUpcoming.visibility = if (compact) View.GONE else View.VISIBLE
        val pad = ((if (compact) 6 else 10) * resources.displayMetrics.density).toInt()
        b.panelEpg.setPadding(b.panelEpg.paddingLeft, pad, b.panelEpg.paddingRight, pad)
        b.listCategories.adapter = null
        b.listCategoriesTop.adapter = null
        b.epgGrid.wideNames = twentyFourSeven
        if (twentyFourSeven) {
            applyRailLayout(compact)
        } else if (compact) {
            b.listCategories.visibility = View.GONE
            b.listCategoriesTop.visibility = View.VISIBLE
            b.listCategoriesTop.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
            b.listCategoriesTop.adapter = categoryAdapter
        } else {
            b.listCategoriesTop.visibility = View.GONE
            b.listCategories.visibility = View.VISIBLE
            // Live TV keeps the column slim; long names ellipsize and the guide gets the width.
            b.listCategories.layoutParams = b.listCategories.layoutParams.apply {
                width = resources.getDimensionPixelSize(if (isLive) R.dimen.category_width_live else R.dimen.category_width)
            }
            b.listCategories.layoutManager = LinearLayoutManager(this)
            b.listCategories.adapter = categoryAdapter
        }
    }

    // ---- Sort and filter (movies and shows) ------------------------------------------

    private val yearPattern = Regex("\\b(19|20)\\d{2}\\b")

    private fun yearOf(s: Stream): Int = yearPattern.findAll(s.name.orEmpty()).lastOrNull()?.value?.toIntOrNull() ?: 0

    /**
     * Sorted copy of [list]. Each title's sort key is worked out once, up front: computing it inside the comparator
     * ran it hundreds of thousands of times on a catalogue of 19,000 titles, which ran small boxes out of memory.
     */
    private fun sorted(list: List<Stream>): List<Stream> {
        val mode = prefs.vodSort
        if (mode != "newest" && mode != "rating" && mode != "year" && mode != "name") return list
        val n = list.size
        val order = (0 until n).toList()
        val sortedIdx = when (mode) {
            "newest" -> { val k = LongArray(n) { list[it].added?.trim()?.toLongOrNull() ?: 0L }; order.sortedByDescending { k[it] } }
            "rating" -> { val k = DoubleArray(n) { list[it].rating?.trim()?.toDoubleOrNull() ?: 0.0 }; order.sortedByDescending { k[it] } }
            "year" -> { val k = IntArray(n) { yearOf(list[it]) }; order.sortedByDescending { k[it] } }
            else -> { val k = Array(n) { list[it].name.orEmpty().lowercase() }; order.sortedBy { k[it] } }
        }
        return sortedIdx.map { list[it] }
    }


    private fun showSortFilter() {
        val sorts = listOf(
            "default" to R.string.sort_default, "newest" to R.string.sort_newest, "rating" to R.string.sort_rating,
            "year" to R.string.sort_year, "name" to R.string.sort_name
        )
        val options = ArrayList<String>()
        for ((key, label) in sorts) options.add((if (prefs.vodSort == key) "✓ " else "") + getString(R.string.sort_fmt, getString(label)))
        options.add(getString(R.string.filter_genre_fmt, genreFilter ?: getString(R.string.filter_all_genres)))
        FocusDialog(this)
            .setTitle(R.string.sort_filter)
            .setItems(options.toTypedArray()) { _, which ->
                if (which < sorts.size) { prefs.vodSort = sorts[which].first; applyFilter() } else pickGenre()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun pickGenre() {
        val counts = HashMap<String, Int>()
        for (s in allStreams) for (g in s.genres) counts[g.lowercase()] = (counts[g.lowercase()] ?: 0) + 1
        val names = counts.entries.sortedByDescending { it.value }.take(40).map { it.key.replaceFirstChar { c -> c.titlecase() } }
        val options = listOf(getString(R.string.filter_all_genres)) + names
        FocusDialog(this)
            .setTitle(R.string.sort_filter)
            .setItems(options.toTypedArray()) { _, which ->
                genreFilter = if (which == 0) null else names[which - 1]
                applyFilter()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    // ---- Static VOD menu (24/7 channels) ------------------------------------------

    private class RailEntry(val label: Int, val icon: Int, val selected: Boolean, val go: () -> Unit)

    /** The same menu as the Video on Demand home, so it doesn't change when opening 24/7 channels. */
    private fun railEntries(): List<RailEntry> = listOf(
        RailEntry(R.string.nav_home, R.drawable.img_nav_home, false) { finish() },
        RailEntry(R.string.nav_search, R.drawable.img_nav_search, false) {
            startActivity(BrowseActivity.intent(this, service, ContentKind.MOVIE, search = true)); finish()
        },
        RailEntry(R.string.categories, R.drawable.ic_vod, false) { startActivity(BrowseActivity.intent(this, service, ContentKind.MOVIE)); finish() },
        RailEntry(R.string.nav_channels_247, R.drawable.ic_live, true) { },
        RailEntry(R.string.nav_downloads, R.drawable.img_nav_downloads, false) {
            startActivity(TransfersActivity.intent(this, com.streamarc.tv.transfer.TransferType.DOWNLOAD))
        },
        RailEntry(R.string.nav_profile, R.drawable.img_nav_profile, false) { startActivity(ProfileActivity.intent(this, service)) }
    )

    private fun bindRailEntry(root: View, e: RailEntry) {
        root.findViewById<android.widget.ImageView>(R.id.imgIcon).setImageResource(e.icon)
        root.findViewById<android.widget.TextView>(R.id.txtLabel).setText(e.label)
        root.isSelected = e.selected
        root.setOnClickListener { e.go() }
    }

    /**
     * 24/7 channels: the VOD menu takes the left column (a row under the header on phones held upright)
     * and the categories (Favorites, 24/7) become a chip row above the guide.
     */
    private fun applyRailLayout(compact: Boolean) {
        val d = resources.displayMetrics.density
        val rail = b.listCategories.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams
        val chips = b.listCategoriesTop.layoutParams as androidx.constraintlayout.widget.ConstraintLayout.LayoutParams
        val unset = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.UNSET
        categoryAdapter.chips = true
        b.listCategoriesTop.visibility = View.VISIBLE
        b.listCategoriesTop.layoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        b.listCategoriesTop.adapter = categoryAdapter
        if (compact) {
            rail.topToBottom = b.listCategoriesTop.id
            chips.startToEnd = unset; chips.startToStart = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
            b.listCategories.visibility = View.GONE
            b.tabsRow.removeAllViews()
            for (e in railEntries()) {
                val v = LayoutInflater.from(this).inflate(R.layout.item_nav_entry, b.tabsRow, false)
                v.layoutParams = android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                bindRailEntry(v, e)
                b.tabsRow.addView(v)
            }
            b.tabsRow.visibility = View.VISIBLE
        } else {
            // The menu runs the full height on the left; the chips sit above the guide, to its right.
            rail.topToBottom = b.tabsRow.id
            chips.startToStart = unset; chips.startToEnd = b.listCategories.id
            b.tabsRow.visibility = View.GONE
            b.listCategories.visibility = View.VISIBLE
            b.listCategories.layoutParams = rail.apply { width = (96 * d).toInt() }
            b.listCategories.layoutManager = LinearLayoutManager(this)
            val entries = railEntries()
            b.listCategories.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
                override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
                    object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(R.layout.item_nav_entry, parent, false)) {}
                override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = bindRailEntry(holder.itemView, entries[position])
                override fun getItemCount() = entries.size
            }
        }
        b.listCategories.layoutParams = rail
        b.listCategoriesTop.layoutParams = chips
    }

    /** Tabs live in the top bar on wide screens and on their own full-width row on portrait phones. */
    private fun placeTabs(compact: Boolean) {
        val showTabs = service.kind != ContentKind.LIVE && !isLive
        val buttons = listOf(b.btnTabMovies, b.btnTabSeries, b.btnTabDownloads)
        val target: ViewGroup = if (compact) b.tabsRow else b.tabs
        for (btn in buttons) {
            (btn.parent as? ViewGroup)?.removeView(btn)
            val lp = if (compact) {
                android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            } else {
                android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            if (btn !== b.btnTabMovies) lp.marginStart = (6 * resources.displayMetrics.density).toInt()
            btn.maxLines = 1
            target.addView(btn, lp)
        }
        b.tabs.visibility = if (showTabs && !compact) View.VISIBLE else View.GONE
        b.tabsRow.visibility = if (showTabs && compact) View.VISIBLE else View.GONE
        // The chip row already shows the category; the top-bar label is dropped on phones.
        b.txtCategory.visibility = if (compact || twentyFourSeven) View.GONE else View.VISIBLE
    }

    /** Rotation is handled in place (see the manifest) so the category and guide position survive. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyCategoryLayout()
        if (!isLive) {
            streamAdapter.columns = resources.getInteger(R.integer.poster_columns)
            (b.listStreams.layoutManager as? GridLayoutManager)?.spanCount = streamAdapter.columns
            b.listStreams.post { streamAdapter.notifyDataSetChanged() }
        }
    }

    private fun renderTabs() {
        b.btnTabMovies.isSelected = kind == ContentKind.MOVIE
        b.btnTabSeries.isSelected = kind == ContentKind.SERIES
    }

    private fun switchKind(newKind: ContentKind) {
        if (newKind == kind) return
        kind = newKind
        augmented = false
        renderTabs()
        loadJob?.cancel()
        streamCache.clear()
        allStreams = emptyList()
        b.inputSearch.setText("")
        streamAdapter.submit(emptyList(), emptySet())
        loadCategories()
    }

    // ---- Loading -------------------------------------------------------

    private fun loadCategories() {
        setLoading(true)
        lifecycleScope.launch {
            try {
                val fetched = XtreamApi.categories(service, account, kind)
                // Hidden categories and channels are the Live TV account's choices; they don't apply to 24/7 channels.
                // 24/7 channels: only the provider's "24/7" categories (not e.g. its Movies group); with no such name, everything.
                val only247 = if (twentyFourSeven) fetched.filter { it.name?.contains("24/7") == true } else emptyList()
                val cats = when {
                    twentyFourSeven -> only247.ifEmpty { fetched }
                    isLive -> fetched.filter { it.id !in prefs.hiddenLiveCategories }
                    else -> {
                        // The app has its own New Movies / New Series; the provider's duplicates of them are hidden
                        // (their titles are still in All and in the genre groups).
                        val dup = fetched.filter { isProviderNewCategory(it.name) }
                        hiddenProviderIds = dup.mapNotNull { it.id }.toSet()
                        fetched - dup.toSet()
                    }
                }
                providerCategories = cats
                // With the catalogue already on disk the genre / extra groups are known now;
                // otherwise they are added as soon as it arrives (see augmentCategories).
                val cached = if (isLive) null else CatalogCache.peek(service, kind)
                val all = when {
                    twentyFourSeven && only247.isNotEmpty() -> listOf(Category(FAV_ID, "★ " + getString(R.string.favorites))) + cats
                    isLive -> listOf(
                        Category(FAV_ID, "★ " + getString(R.string.favorites)),
                        Category(null, getString(R.string.all_categories))
                    ) + cats
                    cached != null -> { augmented = true; buildVodCategories(cats, cached) }
                    else -> listOf(
                        Category(FAV_ID, "★ " + getString(R.string.favorites)),
                        Category(NEW_ID, newLabel()),
                        Category(RECENT_ID, getString(R.string.recently_added)),
                        Category(null, getString(R.string.all_categories))
                    ) + cats
                }
                categoryAdapter.submit(all)
                val wanted = pendingCategory
                pendingCategory = null
                if (isLive) {
                    selectCategory(if (twentyFourSeven) all[1] else defaultLiveCategory(all))
                } else if (wanted != null) {
                    // Opened from the VOD home on a particular group (a genre row's "See all", say).
                    selectCategory(all.firstOrNull { it.id == wanted }
                        ?: if (wanted.startsWith(GENRE_PREFIX)) Category(wanted, wanted.removePrefix(GENRE_PREFIX)) else all[1])
                } else {
                    // Movies and series open on Recently added.
                    selectCategory(all[1])
                }
            } catch (e: Exception) {
                showError(com.streamarc.tv.data.Diagnose.explain(this@BrowseActivity, e), e)
            }
        }
    }

    /** The category the guide opens on: the user's setting, else "General …" if the provider has one, else All. */
    private fun defaultLiveCategory(all: List<Category>): Category {
        val wanted = prefs.defaultLiveCategory
        when (wanted) {
            Prefs.CATEGORY_FAVORITES -> return all[0]
            Prefs.CATEGORY_ALL -> return all[1]
            null -> {}
            else -> all.firstOrNull { it.id == wanted }?.let { return it }
        }
        val provider = all.filter { it.id != null && it.id != FAV_ID }
        return provider.firstOrNull { it.name?.trim().equals("General Streams", ignoreCase = true) }
            ?: provider.firstOrNull { it.name?.contains("general streams", ignoreCase = true) == true }
            ?: provider.firstOrNull { it.name?.contains("general", ignoreCase = true) == true }
            ?: all[1]
    }

    private var providerCategories: List<Category> = emptyList()
    private var augmented = false
    private var pendingCategory: String? = null

    /** Favorites / Recently added / All, then genre groups from the catalogue, then the provider's list. */
    private fun buildVodCategories(provider: List<Category>, catalogue: List<Stream>): List<Category> {
        var cats = provider
        val known = cats.mapNotNull { it.id }.toSet() + hiddenProviderIds
        val extra = catalogue.flatMap { it.allCategoryIds }.filter { it !in known }.distinct()
        if (extra.isNotEmpty()) cats = cats + extra.map { Category(it, getString(R.string.category_num_fmt, it)) }
        val providerNames = cats.mapNotNull { it.name?.trim()?.lowercase() }.toSet()
        val counts = HashMap<String, Int>()
        for (item in catalogue) for (g in item.genres) counts[g] = (counts[g] ?: 0) + 1
        val genres = counts.filter { it.value >= 3 && it.key.lowercase() !in providerNames }
            .keys.sortedBy { it.lowercase() }
            .map { Category(GENRE_PREFIX + it, it) }
        return listOf(
            Category(FAV_ID, "★ " + getString(R.string.favorites)),
            Category(NEW_ID, newLabel()),
            Category(RECENT_ID, getString(R.string.recently_added)),
            Category(null, getString(R.string.all_categories))
        ) + genres + cats
    }

    /** Called once the catalogue is available: adds genre / extra groups without losing the selection. */
    private fun augmentCategories(catalogue: List<Stream>) {
        if (isLive || augmented) return
        augmented = true
        val list = buildVodCategories(providerCategories, catalogue)
        val selected = categoryAdapter.selectedId
        categoryAdapter.submit(list)
        categoryAdapter.selectedId = selected
    }

    private var hiddenProviderIds: Set<String> = emptySet()

    /** "New Movies", "New Series", "New Releases", "★ New Shows"... : the provider's own versions of the app's New groups. */
    private fun isProviderNewCategory(name: String?): Boolean {
        val n = name?.trim()?.lowercase()?.dropWhile { !it.isLetterOrDigit() } ?: return false
        return n == "new" || listOf("new movie", "new series", "new release", "new show", "new film").any { n.startsWith(it) }
    }

    private fun newLabel() = getString(if (kind == ContentKind.SERIES) R.string.new_series else R.string.new_movies)

    private fun selectCategory(cat: Category) {
        favoritesMode = cat.id == FAV_ID
        val recentMode = cat.id == RECENT_ID
        val newMode = cat.id == NEW_ID
        selectedCategoryId = if (favoritesMode || recentMode || newMode) null else cat.id
        categoryAdapter.selectedId = cat.id
        b.txtCategory.text = cat.name
        loadJob?.cancel()
        setLoading(true)
        loadJob = lifecycleScope.launch {
            try {
                val key = selectedCategoryId
                allStreams = if (isLive) {
                    streamCache[key] ?: XtreamApi.streams(service, account, key, kind).also { streamCache[key] = it }
                } else {
                    // Movies/series: the whole catalogue is fetched once (kept on disk) and filtered here.
                    val all = CatalogCache.get(this@BrowseActivity, service, account, kind)
                    augmentCategories(all)
                    when {
                        newMode -> CatalogCache.newReleases(all, 200)
                        recentMode -> CatalogCache.recentlyAdded(all)
                        key == null -> all
                        key.startsWith(GENRE_PREFIX) -> {
                            val g = key.removePrefix(GENRE_PREFIX)
                            all.filter { item -> item.genres.any { it.equals(g, ignoreCase = true) } }
                        }
                        else -> all.filter { key in it.allCategoryIds }
                    }
                }
                applyFilter()
                setLoading(false)
            } catch (e: Exception) {
                showError(com.streamarc.tv.data.Diagnose.explain(this@BrowseActivity, e), e)
            }
        }
    }

    private var filterSerial = 0

    /** What the list shows: search, genre and sort applied. */
    private fun visibleList(favs: Set<String>, q: String): List<Stream> {
        var list = if (favoritesMode) allStreams.filter { favs.contains(it.id) } else allStreams
        if (isLive && !twentyFourSeven) {
            val hidden = prefs.hiddenLiveCategories
            if (hidden.isNotEmpty()) list = list.filter { it.categoryId !in hidden }
            val hiddenChannels = prefs.hiddenLiveChannels
            if (hiddenChannels.isNotEmpty()) list = list.filter { it.id !in hiddenChannels }
        }
        if (q.isNotEmpty()) list = list.filter { it.name?.contains(q, ignoreCase = true) == true }
        if (!isLive) {
            genreFilter?.let { g -> list = list.filter { s -> s.genres.any { it.equals(g, ignoreCase = true) } } }
            list = sorted(list)
        }
        return list
    }

    private fun applyFilter() {
        val favs = prefs.favorites(service, kind)
        val q = b.inputSearch.text?.toString()?.trim().orEmpty()
        if (isLive) { present(visibleList(favs, q), favs); return }
        // Movies and shows: the catalogue is tens of thousands of titles, so the work is done off the main thread, and a
        // box that still runs out of memory keeps the list it had instead of closing the app.
        val serial = ++filterSerial
        lifecycleScope.launch {
            val list = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { visibleList(favs, q) }
            } catch (_: OutOfMemoryError) { null }
            if (serial != filterSerial) return@launch
            if (list == null) { Toast.makeText(this@BrowseActivity, R.string.out_of_memory_list, Toast.LENGTH_LONG).show(); return@launch }
            present(list, favs)
        }
    }

    private fun present(list: List<Stream>, favs: Set<String>) {
        visibleStreams = list

        if (isLive) {
            b.epgGrid.favorites = favs
            b.epgGrid.setChannels(list)
            if (list.isNotEmpty() && currentFocus == null) b.epgGrid.requestFocus()
            if (guideReady) prefetchEpg()
        } else {
            streamAdapter.submit(list, favs)
        }

        b.txtEmpty.text = if (favoritesMode && favs.isEmpty()) getString(R.string.no_favorites_yet) else getString(R.string.nothing_here)
        b.txtEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    // ---- Actions -------------------------------------------------------

    /** [direct]: play now (the hold-OK menu) instead of opening the movie page. */
    private fun play(stream: Stream, direct: Boolean = false) {
        if (kind == ContentKind.SERIES) {
            val id = stream.seriesId ?: stream.streamId ?: return
            startActivity(SeriesActivity.intent(this, service, id, stream.name ?: "", stream.image, stream.plot))
            return
        }
        if (kind == ContentKind.MOVIE && !direct) { startActivity(MovieActivity.intent(this, service, stream)); return }
        val url = try {
            XtreamApi.streamUrl(service, account, stream, prefs.liveFormat, isLive)
        } catch (e: Exception) {
            showError(e.message ?: getString(R.string.load_failed)); return
        }
        val key = if (kind == ContentKind.MOVIE) stream.streamId?.let { WatchProgress.movieKey(service, it) } else null
        if (key != null) WatchProgress.describe(key, WatchProgress.KIND_MOVIE, stream.name ?: "", stream.image, stream.containerExtension, stream.streamId!!)
        // The preview is a second connection on the same account; many accounts allow only one, so close
        // it before the full-screen stream connects (it was only released in onStop, after the player had started).
        if (isLive) releasePreview()
        // From the guide the player knows the channel (what's on now) and, with a list, can change channel.
        if (isLive) com.streamarc.tv.player.ChannelQueue.set(service, visibleStreams.ifEmpty { listOf(stream) }, stream) else com.streamarc.tv.player.ChannelQueue.clear()
        startActivity(PlayerActivity.intent(this, url, stream.name ?: "", isLive, key, isLive))
    }

    /** Context menu opened by holding OK / long-pressing an item. */
    private fun showItemMenu(stream: Stream) {
        val id = stream.id ?: return
        val isFav = prefs.isFavorite(service, kind, id)
        val favLabel = getString(if (isFav) R.string.remove_from_favorites else R.string.add_to_favorites)
        val first = getString(if (kind == ContentKind.SERIES) R.string.open else R.string.play)
        val third = when (kind) {
            ContentKind.LIVE -> getString(R.string.record_menu)
            ContentKind.MOVIE -> getString(R.string.download)
            ContentKind.SERIES -> getString(R.string.download_series)
        }
        val watchKey = if (kind == ContentKind.MOVIE) stream.streamId?.let { WatchProgress.movieKey(service, it) } else null
        val options = arrayListOf(first, favLabel, third)
        if (watchKey != null) options.add(getString(if (WatchProgress.isWatched(watchKey)) R.string.mark_unwatched else R.string.mark_watched))
        if (kind == ContentKind.LIVE && !twentyFourSeven) options.add(getString(R.string.hide_channel))
        FocusDialog(this)
            .setTitle(stream.name ?: "")
            .setItems(options.toTypedArray()) { _, which ->
                when (which) {
                    3 -> if (kind == ContentKind.LIVE) {
                        prefs.hiddenLiveChannels = prefs.hiddenLiveChannels + id
                        Toast.makeText(this, getString(R.string.channel_hidden_fmt, stream.name ?: ""), Toast.LENGTH_LONG).show()
                        applyFilter()
                    } else { WatchProgress.setWatched(watchKey!!, !WatchProgress.isWatched(watchKey)); streamAdapter.refresh() }
                    0 -> play(stream, true)
                    1 -> {
                        val nowFav = prefs.toggleFavorite(service, kind, id)
                        val msg = if (nowFav) R.string.added_to_favorites_fmt else R.string.removed_from_favorites_fmt
                        Toast.makeText(this, getString(msg, stream.name ?: ""), Toast.LENGTH_SHORT).show()
                        applyFilter()
                    }
                    2 -> when (kind) {
                        ContentKind.LIVE -> recordChannel(stream)
                        ContentKind.MOVIE -> downloadMovie(stream)
                        ContentKind.SERIES -> downloadSeries(stream)
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun downloadMovie(stream: Stream) {
        val url = try { XtreamApi.streamUrl(service, account, stream, prefs.liveFormat) } catch (e: Exception) {
            Toast.makeText(this, e.message, Toast.LENGTH_LONG).show(); return
        }
        val ext = stream.containerExtension?.takeIf { it.isNotBlank() } ?: "mp4"
        TransferDialogs.download(this, picker, listOf(DownloadItem(stream.name ?: "Movie", getString(R.string.movies), url, ext,
            fileBase = com.streamarc.tv.transfer.Folders.movieFileName(stream.name ?: "Movie"))))
    }

    private fun downloadSeries(stream: Stream) {
        val seriesId = stream.seriesId ?: stream.streamId ?: return
        val name = stream.name ?: "Series"
        lifecycleScope.launch {
            val episodes = try { XtreamApi.seriesInfo(service, account, seriesId) } catch (e: Exception) {
                Toast.makeText(this@BrowseActivity, e.message ?: getString(R.string.load_failed), Toast.LENGTH_LONG).show(); return@launch
            }
            if (episodes.isEmpty()) { Toast.makeText(this@BrowseActivity, R.string.no_episodes, Toast.LENGTH_SHORT).show(); return@launch }
            FocusDialog(this@BrowseActivity)
                .setTitle(name)
                .setMessage(getString(R.string.download_series_confirm_fmt, episodes.size))
                .setPositiveButton(R.string.download_all) { _, _ ->
                    val items = episodes.map { ep ->
                        DownloadItem("$name ${com.streamarc.tv.data.Format.se(ep.season, ep.number)} ${ep.title}", name, XtreamApi.episodeUrl(service, account, ep), ep.containerExtension,
                            fileBase = com.streamarc.tv.transfer.Folders.episodeFileName(name, ep.season, ep.number, ep.title))
                    }
                    TransferDialogs.download(this@BrowseActivity, picker, items)
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
    }

    private fun recordChannel(stream: Stream) {
        // Recordings always use the MPEG-TS stream so the file plays back directly.
        val url = try { XtreamApi.streamUrl(service, account, stream, "ts", true) } catch (e: Exception) {
            Toast.makeText(this, e.message, Toast.LENGTH_LONG).show(); return
        }
        TransferDialogs.record(this, picker, stream.name ?: "Channel", url)
    }

    /**
     * Fill the guide for every channel in the current list ahead of scrolling: from the
     * downloaded listing when it covers the channel, otherwise one short-EPG call per channel.
     */
    private fun prefetchEpg() {
        prefetchJob?.cancel()
        // Only the first screens' worth up front; the grid asks for the rest as rows scroll into
        // view. Sweeping every channel of a big list meant thousands of requests per visit.
        val channels = allStreams.take(PREFETCH_LIMIT)
        prefetchJob = lifecycleScope.launch {
            val total = channels.size
            var done = 0
            var lastShown = 0L
            showGuideProgress(getString(R.string.guide_filling_fmt, 0, total), 0)
            // Several channels at a time (EpgCache limits real network calls to 6 at once).
            for (chunk in channels.chunked(12)) {
                val results: List<Pair<String, List<EpgProgramme>>?> = chunk.map { ch ->
                    async {
                        val id = ch.streamId ?: return@async null
                        if (EpgCache.peek(service, id) != null) return@async null
                        val fromGuide = EpgCache.guideFor(service, ch.epgChannelId, ch.name)
                        id to (fromGuide ?: EpgCache.get(service, account, id))
                    }
                }.awaitAll()
                for (pair in results) {
                    if (pair != null) b.epgGrid.setEpg(pair.first, pair.second)
                    done++
                }
                val now = System.currentTimeMillis()
                if (now - lastShown > 150 || done == total) {
                    lastShown = now
                    showGuideProgress(getString(R.string.guide_filling_fmt, done, total), if (total > 0) done * 1000 / total else 0)
                }
            }
            hideGuideProgress()
        }
    }

    /** Thin bar under the guide panel: indeterminate while the listing downloads, then per-channel progress. */
    private fun showGuideProgress(text: String, progress: Int?) {
        if (!isLive) return
        b.guideLoading.visibility = View.VISIBLE
        b.txtGuideLoading.text = text
        if (progress == null) {
            b.progressGuide.isIndeterminate = true
        } else {
            b.progressGuide.isIndeterminate = false
            b.progressGuide.progress = progress.coerceIn(0, 1000)
        }
    }

    private fun hideGuideProgress() {
        b.guideLoading.visibility = View.GONE
    }

    private fun showChannelDetails(stream: Stream, programmes: List<EpgProgramme>?, focused: EpgProgramme? = null) {
        if (!isLive) return
        b.txtPanelChannel.text = stream.name ?: ""
        Glide.with(b.imgPanelLogo)
            .load(stream.icon?.takeIf { it.isNotBlank() })
            .placeholder(R.drawable.ic_placeholder)
            .error(R.drawable.ic_placeholder)
            .fitCenter()
            .into(b.imgPanelLogo)
        val now = System.currentTimeMillis() / 1000
        val list = programmes.orEmpty()
        val current = focused ?: list.firstOrNull { it.isOnNow(now) } ?: list.firstOrNull { it.end > now }
        if (current == null) {
            b.txtPanelNow.text = if (programmes == null) getString(R.string.loading_guide) else getString(R.string.no_programme_info)
            b.txtPanelDesc.text = getString(R.string.hold_ok_hint)
            b.txtPanelUpcoming.text = ""
            return
        }
        b.txtPanelNow.text = "${Format.timeRange(current.start, current.end)}   ${current.title}"
        b.txtPanelDesc.text = current.description.ifBlank { getString(R.string.hold_ok_hint) }
        b.txtPanelUpcoming.text = list.filter { it.start >= current.end }.take(2)
            .joinToString("   ·   ") { "${Format.time(it.start)}  ${it.title}" }
            .let { if (it.isBlank()) "" else getString(R.string.next_fmt, it) }
    }

    private fun setLoading(loading: Boolean) {
        b.progress.visibility = if (loading) View.VISIBLE else View.GONE
        b.txtError.visibility = View.GONE
        if (loading) b.txtEmpty.visibility = View.GONE
    }

    private var retryArmed = false

    private fun showError(msg: String, e: Throwable? = null) {
        b.progress.visibility = View.GONE
        val retry = e != null && com.streamarc.tv.data.Diagnose.isNetworkish(e)
        b.txtError.text = if (retry) msg + "\n\n" + getString(R.string.retrying_when_back) else msg
        b.txtError.visibility = View.VISIBLE
        if (retry && !retryArmed) {
            retryArmed = true
            com.streamarc.tv.util.NetworkWatch.retryWhenBack(this, "${if (isLive) "live" else "VOD"} list") { recreate() }
        }
    }

    // ---- Adapters ------------------------------------------------------

    private class CategoryAdapter(val onClick: (Category) -> Unit) :
        RecyclerView.Adapter<CategoryAdapter.VH>() {

        private var items: List<Category> = emptyList()
        var chips: Boolean = false
        var selectedId: String? = null
            set(value) { field = value; notifyDataSetChanged() }

        class VH(val root: View, val txtName: android.widget.TextView) : RecyclerView.ViewHolder(root)

        fun submit(list: List<Category>) { items = list; notifyDataSetChanged() }

        override fun getItemViewType(position: Int) = if (chips) 1 else 0

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            if (viewType == 1) {
                val vb = ItemCategoryChipBinding.inflate(LayoutInflater.from(parent.context), parent, false)
                VH(vb.root, vb.txtName)
            } else {
                val vb = ItemCategoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)
                VH(vb.root, vb.txtName)
            }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = items[position]
            holder.txtName.text = c.name ?: "—"
            holder.root.isSelected = c.id == selectedId
            holder.root.setOnClickListener { onClick(c) }
        }
    }

    /**
     * Poster grid that keeps the remote inside it. Holding Down outran the layout: the row below did not exist yet,
     * so Android handed the highlight to whatever else was nearest. Up and Down now go to the poster directly above
     * or below, and when that one is not laid out yet the grid scrolls to it and the highlight waits where it is
     * for the next press.
     */
    private class FocusGridLayoutManager(ctx: Context, spans: Int) : GridLayoutManager(ctx, spans) {
        override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
            if (direction != View.FOCUS_DOWN && direction != View.FOCUS_UP) return null
            val item = findContainingItemView(focused) ?: return null
            val pos = getPosition(item)
            if (pos == RecyclerView.NO_POSITION) return null
            val last = itemCount - 1
            var target = if (direction == View.FOCUS_DOWN) pos + spanCount else pos - spanCount
            if (target < 0) return null                                   // top row: Up leaves the grid as before
            if (target > last) {
                if (pos / spanCount == last / spanCount) return focused   // already on the last row
                target = last
            }
            findViewByPosition(target)?.let { if (it.isFocusable) return it }
            // Not laid out yet. Let the scroll already under way carry on (or start one) and keep the highlight where
            // it is for this press. (Jumping the list here cut the running scroll short and left the highlighted
            // poster half off the top of the screen.)
            rv?.let { if (it.scrollState == RecyclerView.SCROLL_STATE_IDLE) it.smoothScrollBy(0, if (direction == View.FOCUS_DOWN) item.height else -item.height) }
            return focused
        }

        private var rv: RecyclerView? = null
        override fun onAttachedToWindow(view: RecyclerView) { super.onAttachedToWindow(view); rv = view }
        override fun onDetachedFromWindow(view: RecyclerView, recycler: RecyclerView.Recycler) { super.onDetachedFromWindow(view, recycler); rv = null }
    }

    /** Movie posters (grid) and plain lists. */
    private class StreamAdapter(val onClick: (Stream) -> Unit, val onLongClick: (Stream) -> Unit) :
        RecyclerView.Adapter<StreamAdapter.VH>() {

        private var items: List<Stream> = emptyList()
        private var favs: Set<String> = emptySet()
        var grid: Boolean = false
        /** Set for movies so posters show watched progress; null for live channels and series. */
        var watchKey: ((Stream) -> String?)? = null

        class VH(val vb: ItemStreamBinding) : RecyclerView.ViewHolder(vb.root)

        fun submit(list: List<Stream>, favorites: Set<String>) { items = list; favs = favorites; notifyDataSetChanged() }

        /** Rebinds every item in its existing view (a payload keeps the same holder, and with it the focus). */
        fun refresh() { if (itemCount > 0) notifyItemRangeChanged(0, itemCount, "refresh") }

        private var recycler: RecyclerView? = null
        var columns: Int = 3

        override fun onAttachedToRecyclerView(recyclerView: RecyclerView) { recycler = recyclerView }
        override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) { recycler = null }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val vb = ItemStreamBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            if (grid) {
                vb.root.orientation = android.widget.LinearLayout.VERTICAL
                vb.imgIcon.scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                vb.txtName.maxLines = 2
                vb.txtName.gravity = android.view.Gravity.CENTER_HORIZONTAL
            }
            return VH(vb)
        }

        /** Poster box at 2:3 from the column width so the whole poster shows without stretching. */
        private fun sizePoster(holder: VH) {
            if (!grid) return
            val rv = recycler ?: return
            val d = rv.resources.displayMetrics.density
            val usable = rv.width - rv.paddingLeft - rv.paddingRight
            if (usable <= 0) return
            val colW = usable / columns - (8 * d).toInt() * 2   // item margins + padding
            val h = (colW * 3) / 2
            val lp = holder.vb.imgIcon.layoutParams
            if (lp.width != ViewGroup.LayoutParams.MATCH_PARENT || lp.height != h) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = h
                holder.vb.imgIcon.layoutParams = lp
            }
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val s = items[position]
            sizePoster(holder)
            val key = watchKey?.invoke(s)
            val frac = key?.let { WatchProgress.fraction(it) }
            holder.vb.txtName.text = (if (favs.contains(s.id)) "★ " else "") + (if (frac != null && frac >= 1f) "✓ " else "") + (s.name ?: "—")
            holder.vb.progressWatch.visibility = if (frac != null) View.VISIBLE else View.GONE
            if (frac != null) holder.vb.progressWatch.progress = (frac * 1000).toInt()
            Glide.with(holder.vb.imgIcon)
                .load(s.image)
                .placeholder(R.drawable.ic_placeholder)
                .error(R.drawable.ic_placeholder)
                .fitCenter()
                .into(holder.vb.imgIcon)
            holder.vb.root.setOnClickListener { onClick(s) }
            holder.vb.root.setOnLongClickListener { onLongClick(s); true }
        }
    }

    companion object {
        private const val EXTRA_SERVICE = "service"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_CATEGORY = "category"
        private const val EXTRA_SEARCH = "search"
        private const val FAV_ID = Prefs.CATEGORY_FAVORITES
        const val RECENT_ID = "__recent__"
        /** Genuinely new releases (see CatalogCache.newReleases). */
        const val NEW_ID = "__new__"
        const val GENRE_PREFIX = "__genre__:"
        /** Above this, the whole-guide file is not worth downloading; channels are fetched individually. */
        private const val FULL_GUIDE_LIMIT = 60L * 1024 * 1024
        private const val PREFETCH_LIMIT = 60
        fun intent(ctx: Context, service: Service): Intent =
            Intent(ctx, BrowseActivity::class.java).putExtra(EXTRA_SERVICE, service.name)

        /** Opens movies or series on a given group (a category id, [RECENT_ID] or a [GENRE_PREFIX] genre), or on the search box. */
        fun intent(ctx: Context, service: Service, kind: ContentKind, category: String? = null, search: Boolean = false): Intent =
            intent(ctx, service).putExtra(EXTRA_KIND, kind.name).putExtra(EXTRA_CATEGORY, category).putExtra(EXTRA_SEARCH, search)
    }
}
