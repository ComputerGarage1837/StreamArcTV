package com.streamarc.tv.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.streamarc.tv.R
import com.streamarc.tv.data.Account
import com.streamarc.tv.data.CatalogCache
import com.streamarc.tv.data.ContentKind
import com.streamarc.tv.data.Episode
import com.streamarc.tv.data.Prefs
import com.streamarc.tv.data.Service
import com.streamarc.tv.data.SeriesCache
import com.streamarc.tv.data.Stream
import com.streamarc.tv.data.WatchProgress
import com.streamarc.tv.data.XtreamApi
import com.streamarc.tv.databinding.ActivityVodHomeBinding
import com.streamarc.tv.databinding.ItemVodCardBinding
import com.streamarc.tv.databinding.ItemVodHeroBinding
import com.streamarc.tv.databinding.ItemVodRowBinding
import com.streamarc.tv.transfer.TransferStore
import com.streamarc.tv.transfer.TransferType
import com.streamarc.tv.update.UpdateChecker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch

/**
 * Video on Demand home: a featured hero, Continue watching, Next episodes, My List, what's new,
 * and genre rows, in the style of a streaming service. Categories and search stay one tap away
 * (the Categories / Search entries open the full grid browser).
 */
class VodHomeActivity : AppCompatActivity() {

    private lateinit var b: ActivityVodHomeBinding
    private lateinit var prefs: Prefs
    private lateinit var service: Service
    private lateinit var account: Account

    private var movies: List<Stream> = emptyList()
    private var series: List<Stream> = emptyList()
    private var nextEpisodes: List<Card> = emptyList()
    private var featured: List<Stream> = emptyList()
    private var heroIndex = 0
    private var loaded = false

    private val rowsAdapter = RowsAdapter()
    private val handler = Handler(Looper.getMainLooper())
    private val heroTicker = object : Runnable {
        override fun run() {
            if (featured.size > 1) {
                heroIndex = (heroIndex + 1) % featured.size
                rowsAdapter.notifyItemChanged(0, "hero")
            }
            handler.postDelayed(this, HERO_INTERVAL_MS)
        }
    }

    // ---- Model ------------------------------------------------------------------

    class Card(
        val title: String,
        val subtitle: String?,
        val image: String?,
        val progress: Float?,
        val badge: String? = null,
        val onClick: () -> Unit,
        val onLongClick: (() -> Unit)? = null,
    )

    sealed class Row {
        object Hero : Row()
        class Cards(val title: String, val cards: List<Card>, val seeAll: (() -> Unit)?) : Row()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityVodHomeBinding.inflate(layoutInflater)
        setContentView(b.root)
        Edge.pad(b.root)
        prefs = Prefs(this)
        service = Service.valueOf(intent.getStringExtra(EXTRA_SERVICE) ?: Service.VOD.name)
        com.streamarc.tv.data.MemoryScope.enter(this, service)
        val acct = prefs.account(service)
        if (acct == null) { startActivity(LoginActivity.intent(this, service)); finish(); return }
        account = acct

        b.header.txtBrand.text = getString(R.string.app_name)
        b.header.btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        b.header.btnUpdate.setOnClickListener { UpdateChecker.check(this, manual = true) }
        b.header.boxGuide.visibility = View.GONE   // the guide belongs to Live TV
        b.header.boxUser.visibility = View.VISIBLE
        b.header.btnUser.setOnClickListener { UserDialogs.choose(this) { onUserChanged() } }
        showUser()

        b.navHome.isSelected = true
        b.navHome.setOnClickListener { b.listRows.smoothScrollToPosition(0) }
        b.navSearch.setOnClickListener { startActivity(BrowseActivity.intent(this, service, ContentKind.MOVIE, search = true)) }
        b.navCategories.setOnClickListener { startActivity(BrowseActivity.intent(this, service, ContentKind.MOVIE)) }
        b.navChannels.setOnClickListener { startActivity(BrowseActivity.intent(this, service, ContentKind.LIVE)) }
        b.navChannels.visibility = if (prefs.vodChannelsAvailable) View.VISIBLE else View.GONE
        probeChannels()
        b.navDownloads.setOnClickListener { startActivity(TransfersActivity.intent(this, TransferType.DOWNLOAD)) }
        b.navProfile.setOnClickListener { startActivity(ProfileActivity.intent(this, service)) }

        b.listRows.layoutManager = LinearLayoutManager(this)
        b.listRows.adapter = rowsAdapter
        b.listRows.setHasFixedSize(true)
        applyNavLayout()
        render()
        load()
        // First time in VOD there is no user yet: ask for one straight away. With several, ask who is watching.
        UserDialogs.ensure(this, { onUserChanged() }, { finish() })
    }

    private fun showUser() {
        val u = com.streamarc.tv.data.VodUsers.current()
        if (u == null) {
            // No user (continued without one): the avatar is a "+" that opens the creator.
            b.header.btnUser.setImageDrawable(UserDialogs.avatar("+", 0xFF475569.toInt()))
            b.header.txtUserName.text = getString(R.string.add_user)
            return
        }
        b.header.btnUser.setImageDrawable(UserDialogs.avatar(u.name, u.color))
        b.header.txtUserName.text = u.name
    }

    /** A different user is watching: show their lists. */
    private fun onUserChanged() {
        showUser()
        heroIndex = 0
        rowsAdapter.forgetScroll()
        render()
        if (loaded) loadNextEpisodes()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyNavLayout()
        rowsAdapter.notifyDataSetChanged()
    }

    override fun onResume() {
        super.onResume()
        if (!prefs.isSignedIn(service)) { finish(); return }
        if (loaded) { render(); loadNextEpisodes() }
        handler.removeCallbacks(heroTicker)
        handler.postDelayed(heroTicker, HERO_INTERVAL_MS)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(heroTicker)
    }

    /** Side rail in landscape, a row of tabs under the header when the phone is upright. */
    private fun applyNavLayout() {
        val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val d = resources.displayMetrics.density
        b.body.orientation = if (land) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        b.nav.orientation = if (land) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        b.nav.layoutParams = LinearLayout.LayoutParams(
            if (land) (96 * d).toInt() else ViewGroup.LayoutParams.MATCH_PARENT,
            if (land) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (6 * d).toInt() }
        // The content box takes the leftover space along the body's axis: width beside the
        // rail, height under the tab row.
        b.content.layoutParams = LinearLayout.LayoutParams(
            if (land) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
            if (land) ViewGroup.LayoutParams.MATCH_PARENT else 0,
            1f
        )
        for (i in 0 until b.nav.childCount) {
            val item = b.nav.getChildAt(i)
            item.layoutParams = LinearLayout.LayoutParams(
                if (land) ViewGroup.LayoutParams.MATCH_PARENT else 0,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                if (land) 0f else 1f
            ).apply { bottomMargin = (4 * d).toInt() }
        }
    }

    // ---- 24/7 channels ----------------------------------------------------------

    /**
     * The provider may supply 24/7 live channels on this account. Ask its panel for live
     * categories; the "24/7" entry shows only when it has some and hides again when it doesn't.
     */
    private fun probeChannels() {
        lifecycleScope.launch {
            val has = try {
                XtreamApi.categories(service, account, ContentKind.LIVE).isNotEmpty()
            } catch (e: Exception) {
                com.streamarc.tv.util.AppLog.w("Vod", "24/7 channel probe failed: ${e.message}")
                return@launch   // keep whatever was shown last time
            }
            com.streamarc.tv.util.AppLog.i("Vod", "24/7 channels offered by the panel: $has")
            prefs.vodChannelsAvailable = has
            b.navChannels.visibility = if (has) View.VISIBLE else View.GONE
        }
    }

    // ---- Loading ----------------------------------------------------------------

    private fun load() {
        b.progress.visibility = if (movies.isEmpty()) View.VISIBLE else View.GONE
        lifecycleScope.launch {
            try {
                val t0 = android.os.SystemClock.elapsedRealtime()
                movies = CatalogCache.get(this@VodHomeActivity, service, account, ContentKind.MOVIE)
                series = CatalogCache.get(this@VodHomeActivity, service, account, ContentKind.SERIES)
                com.streamarc.tv.util.AppLog.mem("Vod", "home: lists ready in ${android.os.SystemClock.elapsedRealtime() - t0} ms (${movies.size} movies, ${series.size} shows)")
                loaded = true
                b.progress.visibility = View.GONE
                featured = (CatalogCache.recentlyAdded(movies, 40).filter { !it.image.isNullOrBlank() }.take(4) +
                    CatalogCache.recentlyAdded(series, 40).filter { !it.image.isNullOrBlank() }.take(2))
                render()
                loadNextEpisodes()
            } catch (e: OutOfMemoryError) {
                b.progress.visibility = View.GONE
                if (movies.isEmpty()) {
                    b.txtError.text = getString(R.string.out_of_memory_list)
                    b.txtError.visibility = View.VISIBLE
                }
            } catch (e: Exception) {
                b.progress.visibility = View.GONE
                if (movies.isEmpty()) {
                    b.txtError.text = com.streamarc.tv.data.Diagnose.explain(this@VodHomeActivity, e)
                    b.txtError.visibility = View.VISIBLE
                    if (com.streamarc.tv.data.Diagnose.isNetworkish(e)) {
                        b.txtError.append("\n\n" + getString(R.string.retrying_when_back))
                        com.streamarc.tv.util.NetworkWatch.retryWhenBack(this@VodHomeActivity, "VOD home") { recreate() }
                    }
                }
            }
        }
    }

    /** Series you've started: fetch their episode lists (cached) and pick the next unwatched one. */
    private fun loadNextEpisodes() {
        val started = WatchProgress.startedSeries(6)
        if (started.isEmpty()) { nextEpisodes = emptyList(); return }
        lifecycleScope.launch {
            // At most three shows at a time: each answer is a few hundred KB to parse, and all at once spiked memory.
            val gate = kotlinx.coroutines.sync.Semaphore(3)
            val cards = started.map { entry ->
                async(Dispatchers.IO) {
                    val sid = entry.seriesId ?: return@async null
                    gate.acquire()
                    try {
                    
                    val eps = try { SeriesCache.episodes(service, account, sid) } catch (_: Exception) { return@async null }
                    val sorted = SeriesCache.ordered(eps)
                    val idx = sorted.indexOfFirst { it.season == entry.season && it.number == entry.episode }
                    // Still mid-way through this one: it belongs in Continue watching instead.
                    if (idx >= 0 && !entry.watched) return@async null
                    val next = sorted.drop(idx + 1).firstOrNull { !WatchProgress.isWatched(WatchProgress.episodeKey(it.id)) }
                        ?: return@async null
                    val seriesTitle = entry.title ?: ""
                    Card(
                        title = seriesTitle,
                        subtitle = getString(R.string.season_episode_fmt, next.season, next.number) + "  ·  " + next.title,
                        image = entry.image,
                        progress = null,
                        badge = getString(R.string.next_episode),
                        onClick = { playEpisode(sid, seriesTitle, entry.image, next) },
                        onLongClick = { showSeriesMenu(sid, seriesTitle, entry.image) },
                    )
                    } finally { gate.release() }
                }
            }.awaitAll().filterNotNull()
            nextEpisodes = cards
            com.streamarc.tv.util.AppLog.mem("Vod", "home: next episodes ready (${cards.size})")
            render()
        }
    }

    // ---- Rows -------------------------------------------------------------------

    private var renderSerial = 0
    private var renderSkipped = false

    /**
     * Rebuilds the rows. Working them out goes over the whole catalogue (24,000 titles on some panels), which took
     * 2.5 to 9 seconds on the main thread of a TV box: long enough for Android to report the app as not responding,
     * even from the movie page on top, since this also ran when a refresh finished in the background. The rows are
     * now built on a background thread, and not at all while this screen is hidden (it rebuilds when shown again).
     */
    private fun render() {
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) { renderSkipped = true; return }
        renderSkipped = false
        val serial = ++renderSerial
        lifecycleScope.launch {
            val t = android.os.SystemClock.elapsedRealtime()
            val rows = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { buildRows() }
            } catch (e: Exception) {
                com.streamarc.tv.util.AppLog.w("Vod", "home: rows not built: ${e.message}")
                return@launch
            }
            if (serial != renderSerial) return@launch   // a newer rebuild has started
            rowsAdapter.submit(rows)
            val took = android.os.SystemClock.elapsedRealtime() - t
            if (took > 1_000) com.streamarc.tv.util.AppLog.i("Vod", "home: rows built in $took ms (off the main thread)")
        }
    }

    override fun onStart() {
        super.onStart()
        if (renderSkipped) render()
    }

    private fun buildRows(): List<Row> {
        val rows = ArrayList<Row>()
        if (featured.isNotEmpty()) rows.add(Row.Hero)

        val movieById = movies.associateBy { it.id }
        val seriesById = series.associateBy { it.id }

        // Favourites first, then what is genuinely new, then the personal rows and the genres.
        val myList = prefs.favorites(service, ContentKind.MOVIE).mapNotNull { movieById[it] }.map { movieCard(it) } +
            prefs.favorites(service, ContentKind.SERIES).mapNotNull { seriesById[it] }.map { seriesCard(it) }
        if (myList.isNotEmpty()) rows.add(Row.Cards(getString(R.string.my_list), myList, null))

        if (movies.isNotEmpty()) {
            val fresh = CatalogCache.newReleases(movies, 30)
            if (fresh.isNotEmpty()) rows.add(Row.Cards(getString(R.string.new_movies), fresh.map { movieCard(it) }) {
                startActivity(BrowseActivity.intent(this, service, ContentKind.MOVIE, BrowseActivity.NEW_ID))
            })
        }
        if (series.isNotEmpty()) {
            val fresh = CatalogCache.newReleases(series, 30)
            if (fresh.isNotEmpty()) rows.add(Row.Cards(getString(R.string.new_series), fresh.map { seriesCard(it) }) {
                startActivity(BrowseActivity.intent(this, service, ContentKind.SERIES, BrowseActivity.NEW_ID))
            })
        }

        val cont = WatchProgress.continueWatching().map { (key, e) -> continueCard(key, e) }
        if (cont.isNotEmpty()) rows.add(Row.Cards(getString(R.string.continue_watching), cont, null))
        if (nextEpisodes.isNotEmpty()) rows.add(Row.Cards(getString(R.string.next_episodes), nextEpisodes, null))
        becauseYouWatched(movieById, seriesById)?.let { rows.add(it) }

        for (g in topGenres(movies, 8)) {
            val items = CatalogCache.recentlyAdded(movies.filter { m -> m.genres.any { it.equals(g, true) } }, 30)
            rows.add(Row.Cards(getString(R.string.genre_movies_fmt, g), items.map { movieCard(it, g) }) {
                startActivity(BrowseActivity.intent(this, service, ContentKind.MOVIE, BrowseActivity.GENRE_PREFIX + g))
            })
        }
        for (g in topGenres(series, 5)) {
            val items = CatalogCache.recentlyAdded(series.filter { s -> s.genres.any { it.equals(g, true) } }, 30)
            rows.add(Row.Cards(getString(R.string.genre_series_fmt, g), items.map { seriesCard(it, g) }) {
                startActivity(BrowseActivity.intent(this, service, ContentKind.SERIES, BrowseActivity.GENRE_PREFIX + g))
            })
        }
        return rows
    }

    /** Titles that share a genre with what was finished most recently, best rated first. */
    private fun becauseYouWatched(movieById: Map<String?, Stream>, seriesById: Map<String?, Stream>): Row.Cards? {
        val last = WatchProgress.lastFinished() ?: return null
        val isSeries = last.kind == WatchProgress.KIND_EPISODE
        val seed = (if (isSeries) seriesById[last.seriesId] else movieById[last.itemId]) ?: return null
        val genres = seed.genres.map { it.lowercase() }.toSet()
        if (genres.isEmpty()) return null
        val startedSeries = WatchProgress.startedSeries(200).mapNotNull { it.seriesId }.toSet()
        val pool = if (isSeries) series else movies
        val picks = pool.asSequence()
            .filter { it.id != seed.id && !it.name.isNullOrBlank() }
            .filter { if (isSeries) it.id !in startedSeries else !WatchProgress.isWatched(WatchProgress.movieKey(service, it.streamId ?: "")) }
            .map { s -> s to s.genres.count { it.lowercase() in genres } }
            .filter { it.second > 0 }
            .sortedWith(compareByDescending<Pair<Stream, Int>> { it.second }.thenByDescending { it.first.rating?.trim()?.toDoubleOrNull() ?: 0.0 })
            .take(20).map { it.first }.toList()
        if (picks.size < 4) return null
        val cards = picks.map { if (isSeries) seriesCard(it) else movieCard(it) }
        return Row.Cards(getString(R.string.because_you_watched_fmt, seed.name ?: ""), cards, null)
    }

    private fun topGenres(items: List<Stream>, n: Int): List<String> {
        val counts = HashMap<String, Int>()
        for (s in items) for (g in s.genres) counts[g] = (counts[g] ?: 0) + 1
        return counts.entries.filter { it.value >= 5 }.sortedByDescending { it.value }.take(n).map { it.key }
    }

    private fun movieCard(s: Stream, genre: String? = null): Card {
        val key = s.streamId?.let { WatchProgress.movieKey(service, it) }
        val frac = key?.let { WatchProgress.fraction(it) }
        return Card(
            title = s.name ?: "", subtitle = genre ?: s.genres.firstOrNull(), image = s.image,
            progress = frac?.takeIf { it < 1f }, badge = if (frac != null && frac >= 1f) "✓" else null,
            onClick = { startActivity(MovieActivity.intent(this, service, s)) },
            onLongClick = { showMovieMenu(s) },
        )
    }

    private fun seriesCard(s: Stream, genre: String? = null): Card {
        val id = s.id ?: ""
        return Card(
            title = s.name ?: "", subtitle = genre ?: s.genres.firstOrNull(), image = s.image, progress = null,
            onClick = { if (id.isNotEmpty()) openSeries(id, s.name ?: "", s.image, s.plot) },
            onLongClick = { if (id.isNotEmpty()) showSeriesMenu(id, s.name ?: "", s.image, s.plot) },
        )
    }

    private fun continueCard(key: String, e: WatchProgress.Entry): Card {
        val left = getString(R.string.left_fmt, duration(e.remainingMs))
        val sub = when (e.kind) {
            WatchProgress.KIND_EPISODE -> getString(R.string.season_episode_fmt, e.season, e.episode) + "  ·  " + left
            else -> left
        }
        return Card(
            title = e.title ?: "", subtitle = sub, image = e.image,
            progress = (e.positionMs.toFloat() / e.durationMs).coerceIn(0f, 1f),
            onClick = { resume(key, e) },
            onLongClick = { showContinueMenu(key, e) },
        )
    }

    // ---- Actions ----------------------------------------------------------------

    private fun playMovie(s: Stream) {
        val id = s.streamId ?: return
        val url = try { XtreamApi.streamUrl(service, account, s, prefs.liveFormat) } catch (e: Exception) {
            Toast.makeText(this, e.message, Toast.LENGTH_LONG).show(); return
        }
        val key = WatchProgress.movieKey(service, id)
        WatchProgress.describe(key, WatchProgress.KIND_MOVIE, s.name ?: "", s.image, s.containerExtension, id)
        startActivity(PlayerActivity.intent(this, url, s.name ?: "", false, key))
    }

    private fun playEpisode(seriesId: String, seriesTitle: String, image: String?, ep: Episode) {
        val url = try { XtreamApi.episodeUrl(service, account, ep) } catch (e: Exception) {
            Toast.makeText(this, e.message, Toast.LENGTH_LONG).show(); return
        }
        val key = WatchProgress.episodeKey(ep.id)
        WatchProgress.describe(key, WatchProgress.KIND_EPISODE, seriesTitle, image, ep.containerExtension, ep.id,
            subtitle = ep.title, seriesId = seriesId, season = ep.season, episode = ep.number)
        startActivity(PlayerActivity.intent(this, url, "$seriesTitle · ${com.streamarc.tv.data.Format.se(ep.season, ep.number)} ${ep.title}", false, key))
    }

    private fun openSeries(id: String, title: String, image: String?, plot: String?) {
        startActivity(SeriesActivity.intent(this, service, id, title, image, plot))
    }

    private fun resume(key: String, e: WatchProgress.Entry) {
        val id = e.itemId ?: return
        when (e.kind) {
            WatchProgress.KIND_MOVIE -> {
                val url = try { XtreamApi.movieUrl(service, account, id, e.ext) } catch (ex: Exception) {
                    Toast.makeText(this, ex.message, Toast.LENGTH_LONG).show(); return
                }
                startActivity(PlayerActivity.intent(this, url, e.title ?: "", false, key))
            }
            WatchProgress.KIND_EPISODE -> {
                val ep = Episode(id, e.subtitle ?: "", e.season, e.episode, e.ext ?: "mp4", null, null)
                val url = try { XtreamApi.episodeUrl(service, account, ep) } catch (ex: Exception) {
                    Toast.makeText(this, ex.message, Toast.LENGTH_LONG).show(); return
                }
                startActivity(PlayerActivity.intent(this, url, "${e.title} · ${com.streamarc.tv.data.Format.se(e.season, e.episode)} ${e.subtitle ?: ""}", false, key))
            }
            WatchProgress.KIND_DOWNLOAD -> {
                val job = TransferStore.get(this).get(id)
                val uri = job?.fileUri ?: run { Toast.makeText(this, R.string.download_missing, Toast.LENGTH_SHORT).show(); return }
                startActivity(PlayerActivity.intent(this, uri, e.title ?: "", false, key))
            }
        }
    }

    private fun showContinueMenu(key: String, e: WatchProgress.Entry) {
        val opts = arrayListOf(getString(R.string.play), getString(R.string.mark_watched), getString(R.string.remove_from_continue))
        if (e.kind == WatchProgress.KIND_EPISODE && e.seriesId != null) opts.add(getString(R.string.open_series))
        FocusDialog(this).setTitle(e.title ?: "")
            .setItems(opts.toTypedArray()) { _, which ->
                when (which) {
                    0 -> resume(key, e)
                    1 -> { WatchProgress.setWatched(key, true); render(); loadNextEpisodes() }
                    2 -> { WatchProgress.remove(key); render() }
                    3 -> openSeries(e.seriesId!!, e.title ?: "", e.image, null)
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun showMovieMenu(s: Stream) {
        val id = s.id ?: return
        val key = s.streamId?.let { WatchProgress.movieKey(service, it) }
        val fav = prefs.isFavorite(service, ContentKind.MOVIE, id)
        val opts = arrayListOf(
            getString(R.string.play),
            getString(if (fav) R.string.remove_from_favorites else R.string.add_to_favorites),
            getString(R.string.download),
        )
        if (key != null) opts.add(getString(if (WatchProgress.isWatched(key)) R.string.mark_unwatched else R.string.mark_watched))
        FocusDialog(this).setTitle(s.name ?: "")
            .setItems(opts.toTypedArray()) { _, which ->
                when (which) {
                    0 -> playMovie(s)
                    1 -> { prefs.toggleFavorite(service, ContentKind.MOVIE, id); render() }
                    2 -> {
                        val url = try { XtreamApi.streamUrl(service, account, s, prefs.liveFormat) } catch (_: Exception) { return@setItems }
                        TransferDialogs.download(this, picker, listOf(DownloadItem(s.name ?: "Movie", getString(R.string.movies), url, s.containerExtension ?: "mp4",
                            fileBase = com.streamarc.tv.transfer.Folders.movieFileName(s.name ?: "Movie"))))
                    }
                    3 -> { WatchProgress.setWatched(key!!, !WatchProgress.isWatched(key)); render() }
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private fun showSeriesMenu(id: String, title: String, image: String?, plot: String? = null) {
        val fav = prefs.isFavorite(service, ContentKind.SERIES, id)
        val opts = arrayOf(getString(R.string.open), getString(if (fav) R.string.remove_from_favorites else R.string.add_to_favorites))
        FocusDialog(this).setTitle(title)
            .setItems(opts) { _, which ->
                when (which) {
                    0 -> openSeries(id, title, image, plot)
                    1 -> { prefs.toggleFavorite(service, ContentKind.SERIES, id); render() }
                }
            }
            .setNegativeButton(android.R.string.cancel, null).show()
    }

    private val picker = FolderPicker(this)

    private fun duration(ms: Long): String {
        val m = (ms / 60_000).toInt()
        return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m.coerceAtLeast(1)}m"
    }

    // ---- Adapters ---------------------------------------------------------------

    private inner class RowsAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows: List<Row> = emptyList()
        // Poster cards are shared between rows. The stock pool keeps only 5 spare ones, so every row scrolled off
        // threw most of its cards away and the next row had to build them again, which is what made scrolling stutter.
        private val pool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 40) }
        /** How far each row was scrolled sideways, by row title, so a row comes back where it was left. */
        private val rowScroll = HashMap<String, android.os.Parcelable>()

        private fun shape(r: Row) = if (r is Row.Cards) r.title else ""

        fun forgetScroll() = rowScroll.clear()

        fun submit(list: List<Row>) {
            val old = rows
            rows = list
            if (old.size == list.size && old.indices.all { shape(old[it]) == shape(list[it]) }) {
                // The same rows as before (back from a film, say): refresh each one in its existing view, which keeps
                // the remote's highlight and each row's sideways position exactly where they were.
                if (list.isNotEmpty()) notifyItemRangeChanged(0, list.size, REFRESH)
                return
            }
            // Rows came or went (a first "Continue watching", for one). Everything is laid out again, so note the
            // card the remote is on and put it back there afterwards.
            val focus = focusedCard()
            notifyDataSetChanged()
            if (focus != null) restoreFocus(focus.first, focus.second, 2)
        }

        private fun focusedCard(): Pair<String, Int>? {
            val child = b.listRows.focusedChild ?: return null
            val h = b.listRows.getChildViewHolder(child) as? RowVH ?: return null
            val title = h.title ?: return null
            val card = h.vb.listCards.focusedChild ?: return null
            return title to h.vb.listCards.getChildAdapterPosition(card).coerceAtLeast(0)
        }

        private fun restoreFocus(title: String, index: Int, tries: Int) {
            val pos = rows.indexOfFirst { it is Row.Cards && it.title == title }
            if (pos < 0) return
            androidx.core.view.OneShotPreDrawListener.add(b.listRows) {
                val h = b.listRows.findViewHolderForAdapterPosition(pos) as? RowVH
                if (h == null) {
                    // The row was pushed off screen by the new ones: bring it back and try once more.
                    if (tries > 0) { b.listRows.scrollToPosition(pos); restoreFocus(title, index, tries - 1) }
                } else {
                    (h.lm.findViewByPosition(index) ?: h.lm.getChildAt(0))?.requestFocus()
                }
            }
        }

        override fun getItemCount() = rows.size
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Hero) 0 else 1

        inner class HeroVH(val vb: ItemVodHeroBinding) : RecyclerView.ViewHolder(vb.root)
        inner class RowVH(val vb: ItemVodRowBinding) : RecyclerView.ViewHolder(vb.root) {
            val cards = CardsAdapter()
            val lm = RowLayoutManager(vb.root.context).apply { initialPrefetchItemCount = 8 }
            /** The row this view is showing now. */
            var title: String? = null
            init {
                vb.listCards.layoutManager = lm
                vb.listCards.adapter = cards
                vb.listCards.setRecycledViewPool(pool)
                vb.listCards.setHasFixedSize(true)   // every card is the same height: a refresh needn't re-measure the page
                vb.listCards.itemAnimator = null     // refreshed cards keep their view (and the highlight)
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is RowVH) {
                val t = holder.title
                if (t != null) holder.lm.onSaveInstanceState()?.let { rowScroll[t] = it }
                holder.title = null
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inf = LayoutInflater.from(parent.context)
            return if (viewType == 0) HeroVH(ItemVodHeroBinding.inflate(inf, parent, false))
            else RowVH(ItemVodRowBinding.inflate(inf, parent, false))
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Hero -> bindHero((holder as HeroVH).vb)
                is Row.Cards -> {
                    val h = holder as RowVH
                    val vb = h.vb
                    val sameRow = h.title == row.title
                    h.title = row.title
                    vb.txtRowTitle.text = row.title
                    vb.btnSeeAll.visibility = if (row.seeAll != null) View.VISIBLE else View.GONE
                    vb.btnSeeAll.setOnClickListener { row.seeAll?.invoke() }
                    val focused = if (sameRow) vb.listCards.focusedChild?.let { vb.listCards.getChildAdapterPosition(it) } ?: -1 else -1
                    val key = h.cards.keyAt(focused)
                    val rebuilt = h.cards.submit(row.cards, sameRow)
                    if (!sameRow) {
                        // A view reused for another row must not keep that row's sideways position.
                        val saved = rowScroll.remove(row.title)
                        if (saved != null) h.lm.onRestoreInstanceState(saved) else h.lm.scrollToPosition(0)
                    } else if (focused >= 0 && row.cards.isNotEmpty()) {
                        // The remote is on this row. Follow its card if it moved (the title just watched goes to the
                        // front of "Continue watching"); if the card is gone, stay on the same place in the row.
                        val index = when {
                            key != null && h.cards.keyAt(focused) == key -> focused
                            else -> (0 until row.cards.size).firstOrNull { h.cards.keyAt(it) == key } ?: focused.coerceAtMost(row.cards.size - 1)
                        }
                        if (rebuilt || index != focused) {
                            h.lm.scrollToPosition(index)
                            androidx.core.view.OneShotPreDrawListener.add(vb.listCards) {
                                (h.lm.findViewByPosition(index) ?: h.lm.getChildAt(0))?.requestFocus()
                            }
                        }
                    }
                }
            }
        }
    }

    private fun bindHero(vb: ItemVodHeroBinding) {
        val s = featured.getOrNull(heroIndex) ?: return
        // Never let the banner take more than ~40% of the rows area: the first row of posters
        // must be visible underneath without scrolling.
        val cap = (b.listRows.height * 0.40f).toInt()
        val wanted = resources.getDimensionPixelSize(R.dimen.vod_hero_height)
        if (cap > 0) vb.root.layoutParams = vb.root.layoutParams.apply { height = minOf(wanted, cap) }
        val isSeries = s.seriesId != null && s.streamId == null || series.any { it === s }
        val kind = if (isSeries) ContentKind.SERIES else ContentKind.MOVIE
        // The backdrop is a tall poster in a wide banner: show its upper part (faces, title), not a slice through the middle.
        Glide.with(vb.imgBackdrop).load(s.image).transform(UpperCrop()).into(vb.imgBackdrop)
        if (vb.imgPoster.layoutParams.width > 0) Glide.with(vb.imgPoster).load(s.image).fitCenter().into(vb.imgPoster)
        vb.txtHeroTitle.text = s.name ?: ""
        val meta = listOfNotNull(
            getString(if (isSeries) R.string.series else R.string.movie),
            s.genres.take(2).joinToString(", ").takeIf { it.isNotBlank() },
            s.rating?.trim()?.takeIf { it.isNotBlank() && it != "0" }?.let { "★ $it" },
        )
        vb.txtHeroMeta.text = meta.joinToString("   ·   ")
        vb.txtHeroPlot.text = s.plot?.trim().orEmpty()
        vb.txtHeroPlot.visibility = if (vb.txtHeroPlot.text.isBlank()) View.GONE else View.VISIBLE
        vb.btnHeroPlay.text = getString(if (isSeries) R.string.open_hero else R.string.play_hero)
        vb.btnHeroPlay.setOnClickListener { if (isSeries) openSeries(s.id ?: return@setOnClickListener, s.name ?: "", s.image, s.plot) else playMovie(s) }
        val fav = s.id?.let { prefs.isFavorite(service, kind, it) } == true
        vb.btnHeroList.text = getString(if (fav) R.string.in_my_list else R.string.add_my_list)
        vb.btnHeroList.setOnClickListener {
            val id = s.id ?: return@setOnClickListener
            prefs.toggleFavorite(service, kind, id)
            rowsAdapter.notifyItemChanged(0, "hero")
            render()
        }
        vb.dots.removeAllViews()
        val d = resources.displayMetrics.density
        for (i in featured.indices) {
            val dot = View(this)
            val size = (if (i == heroIndex) 18 else 7) * d
            dot.layoutParams = LinearLayout.LayoutParams(size.toInt(), (7 * d).toInt()).apply { marginEnd = (6 * d).toInt() }
            dot.background = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.bg_dot)
            dot.alpha = if (i == heroIndex) 1f else 0.4f
            vb.dots.addView(dot)
        }
    }

    /**
     * A row of posters. Left from its first card goes to the side menu and Right from its last card stays put.
     * (Left alone, Android looked for the nearest card in any other row first, so Left from the start of a row
     * could hop to the row above instead of reaching the menu.)
     */
    private inner class RowLayoutManager(ctx: Context) : LinearLayoutManager(ctx, LinearLayoutManager.HORIZONTAL, false) {
        override fun onInterceptFocusSearch(focused: View, direction: Int): View? {
            if (direction != View.FOCUS_LEFT && direction != View.FOCUS_RIGHT) return null
            val item = findContainingItemView(focused) ?: return null
            val pos = getPosition(item)
            return when {
                direction == View.FOCUS_LEFT && pos == 0 ->
                    if (b.nav.orientation == LinearLayout.VERTICAL) b.navHome else null   // side rail only; a phone held upright has tabs on top
                direction == View.FOCUS_RIGHT && pos == itemCount - 1 -> focused
                else -> null
            }
        }
    }

    private inner class CardsAdapter : RecyclerView.Adapter<CardsAdapter.VH>() {
        private var items: List<Card> = emptyList()
        inner class VH(val vb: ItemVodCardBinding) : RecyclerView.ViewHolder(vb.root)
        /** What the card at [i] is, to recognise it again after the row is rebuilt. */
        fun keyAt(i: Int): String? = items.getOrNull(i)?.let { it.title + "|" + it.image }

        /** Shows [list]; with [inPlace] and the same number of cards they are refreshed where they are. True when rebuilt. */
        fun submit(list: List<Card>, inPlace: Boolean): Boolean {
            val same = inPlace && list.size == items.size
            items = list
            if (!same) { notifyDataSetChanged(); return true }
            if (list.isNotEmpty()) notifyItemRangeChanged(0, list.size, REFRESH)
            return false
        }
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(ItemVodCardBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = items[position]
            val vb = holder.vb
            vb.txtTitle.textSize = 12f
            vb.txtSub.textSize = 10.5f
            vb.txtTitle.text = c.title
            vb.txtSub.text = c.subtitle ?: ""
            vb.txtSub.visibility = if (c.subtitle.isNullOrBlank()) View.INVISIBLE else View.VISIBLE
            Glide.with(vb.imgPoster).load(c.image).placeholder(R.drawable.ic_placeholder).error(R.drawable.ic_placeholder).centerCrop().into(vb.imgPoster)
            vb.progressWatch.visibility = if (c.progress != null) View.VISIBLE else View.GONE
            if (c.progress != null) vb.progressWatch.progress = (c.progress * 1000).toInt()
            vb.txtBadge.visibility = if (c.badge != null) View.VISIBLE else View.GONE
            vb.txtBadge.text = c.badge ?: ""
            vb.txtBadge.isSelected = c.badge != "✓"
            vb.root.setOnClickListener { c.onClick() }
            vb.root.setOnLongClickListener { c.onLongClick?.invoke(); c.onLongClick != null }
        }
    }

    companion object {
        private const val EXTRA_SERVICE = "service"
        private const val HERO_INTERVAL_MS = 8_000L
        private const val REFRESH = "refresh"
        fun intent(ctx: Context, service: Service): Intent =
            Intent(ctx, VodHomeActivity::class.java).putExtra(EXTRA_SERVICE, service.name)
    }
}

/** Fills the view like a centre crop, but keeps the picture's upper part when it is taller than the view. */
private class UpperCrop : com.bumptech.glide.load.resource.bitmap.BitmapTransformation() {
    override fun transform(
        pool: com.bumptech.glide.load.engine.bitmap_recycle.BitmapPool, src: android.graphics.Bitmap, outWidth: Int, outHeight: Int,
    ): android.graphics.Bitmap {
        if (src.width == outWidth && src.height == outHeight) return src
        val scale = maxOf(outWidth / src.width.toFloat(), outHeight / src.height.toFloat())
        val dx = (outWidth - src.width * scale) / 2f
        val dy = (outHeight - src.height * scale) * BIAS
        val out = pool.get(outWidth, outHeight, src.config ?: android.graphics.Bitmap.Config.ARGB_8888)
        out.setHasAlpha(src.hasAlpha())
        val m = android.graphics.Matrix().apply { setScale(scale, scale); postTranslate(dx, dy) }
        android.graphics.Canvas(out).drawBitmap(src, m, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.DITHER_FLAG))
        return out
    }

    override fun updateDiskCacheKey(messageDigest: java.security.MessageDigest) = messageDigest.update(ID.toByteArray())
    override fun equals(other: Any?) = other is UpperCrop
    override fun hashCode() = ID.hashCode()

    private companion object {
        /** How far down the overflow the window starts: 0 is the very top, 0.5 a centre crop. */
        const val BIAS = 0.22f
        const val ID = "com.streamarc.tv.UpperCrop.22"
    }
}
