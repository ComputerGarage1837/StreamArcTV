package com.streamarc.tv.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Whole-catalogue cache for movies and series. One network request per content
 * kind; the result is kept in memory and on disk, so the next launch shows the
 * catalogue instantly while a fresh copy is fetched in the background when the
 * saved one is older than 30 minutes.
 */
object CatalogCache {
    private const val TTL_MS = 30 * 60 * 1000L
    private val lists = HashMap<String, Pair<Long, List<Stream>>>()
    private val mutex = Mutex()
    private val gson = Gson()
    private val listType = TypeToken.getParameterized(List::class.java, Stream::class.java).type
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = HashSet<String>()

    private fun key(service: Service, kind: ContentKind) = "${service.name}_${kind.name}"
    private fun file(context: Context, k: String) = File(context.cacheDir, "catalog_$k.json")

    fun peek(service: Service, kind: ContentKind): List<Stream>? =
        synchronized(lists) { lists[key(service, kind)] }?.second

    suspend fun get(context: Context, service: Service, account: Account, kind: ContentKind): List<Stream> {
        val k = key(service, kind)
        val mem = synchronized(lists) { lists[k] }
        if (mem != null) {
            if (System.currentTimeMillis() - mem.first > TTL_MS) refreshInBackground(context, service, account, kind)
            return mem.second
        }
        return mutex.withLock {
            synchronized(lists) { lists[k] }?.let { return@withLock it.second }
            // Disk copy first: instant, then refreshed behind the scenes if stale.
            val disk = withContext(Dispatchers.IO) { readDisk(context, k) }
            if (disk != null) {
                synchronized(lists) { lists[k] = disk }
                if (System.currentTimeMillis() - disk.first > TTL_MS) refreshInBackground(context, service, account, kind)
                return@withLock disk.second
            }
            val all = try { XtreamApi.streams(service, account, null, kind) } catch (_: OutOfMemoryError) {
                throw XtreamApi.ApiException("This device ran out of memory loading the list. Close other apps and try again.")
            }
            val now = System.currentTimeMillis()
            synchronized(lists) { lists[k] = now to all }
            withContext(Dispatchers.IO) { writeDisk(context, k, now, all) }
            all
        }
    }

    /**
     * The list as it is right now (memory, else the disk copy) and never a download: used by pages that only
     * want to look things up (the "More like this" row), so opening one can't start a refresh of a huge list on
     * a small-memory box. Empty when there is nothing stored yet.
     */
    suspend fun getStored(context: Context, service: Service, kind: ContentKind): List<Stream> {
        val k = key(service, kind)
        synchronized(lists) { lists[k] }?.let { return it.second }
        return mutex.withLock {
            synchronized(lists) { lists[k] }?.let { return@withLock it.second }
            val disk = try { withContext(Dispatchers.IO) { readDisk(context, k) } } catch (_: OutOfMemoryError) { null }
            if (disk != null) { synchronized(lists) { lists[k] = disk }; disk.second } else emptyList()
        }
    }

    private fun refreshInBackground(context: Context, service: Service, account: Account, kind: ContentKind) {
        val k = key(service, kind)
        synchronized(refreshing) { if (!refreshing.add(k)) return }
        refreshScope.launch {
            try {
                val all = XtreamApi.streams(service, account, null, kind)
                val now = System.currentTimeMillis()
                synchronized(lists) { lists[k] = now to all }
                writeDisk(context.applicationContext, k, now, all)
            } catch (_: Exception) {
            } catch (_: OutOfMemoryError) {
                // Not enough memory to hold a second copy of a huge list: keep the one we have.
                com.streamarc.tv.util.AppLog.w("Catalog", "out of memory refreshing $k; keeping the existing list")
            } finally {
                synchronized(refreshing) { refreshing.remove(k) }
            }
        }
    }

    private class DiskEntry(val savedAt: Long, val items: List<Stream>)

    private fun readDisk(context: Context, k: String): Pair<Long, List<Stream>>? {
        val f = file(context, k)
        if (!f.exists()) return null
        return try {
            f.bufferedReader().use { r ->
                val e = gson.fromJson(r, DiskEntry::class.java) ?: return null
                e.savedAt to e.items
            }
        } catch (_: Exception) {
            f.delete(); null
        }
    }

    private fun writeDisk(context: Context, k: String, savedAt: Long, items: List<Stream>) {
        try {
            val f = file(context, k)
            val tmp = File(f.path + ".tmp")
            tmp.bufferedWriter().use { w -> gson.toJson(DiskEntry(savedAt, items), w) }
            tmp.renameTo(f)
        } catch (_: Exception) {
        }
    }

    fun clear(context: Context) {
        synchronized(lists) { lists.clear() }
        context.cacheDir.listFiles()?.filter { it.name.startsWith("catalog_") }?.forEach { it.delete() }
    }

    /** Forgets [service]'s lists in memory (they stay on storage); see MemoryScope. */
    fun dropMemory(service: Service) {
        synchronized(lists) { lists.keys.removeAll { it.startsWith(service.name + "_") } }
        synchronized(this) { newSource = null; newResult = emptyList() }
    }

    private var newSource: List<Stream>? = null
    private var newLimit = 0
    private var newResult: List<Stream> = emptyList()

    /**
     * Genuinely new releases, not just things the provider added lately: released within about the last twelve months
     * (from the release date when the panel has one, else the year in its name or year field), newest release first.
     * Titles with no release information at all count only when the provider added them in the last 30 days.
     * One pass over the list and no extra requests; the answer is remembered for the same list.
     */
    @Synchronized
    @Synchronized
    fun newReleases(all: List<Stream>, limit: Int = 30): List<Stream> {
        if (all === newSource && limit == newLimit) return newResult
        val cal = java.util.Calendar.getInstance()
        val nowMs = cal.timeInMillis
        val thisYear = cal.get(java.util.Calendar.YEAR)
        val thisMonth = cal.get(java.util.Calendar.MONTH) + 1
        val nowMonths = thisYear * 12 + thisMonth
        val keyed = ArrayList<Pair<Long, Stream>>()
        for (s in all) {
            val added = s.added?.trim()?.toLongOrNull() ?: 0L
            val rel = releaseMonths(s)            // year * 12 + month, or null when unknown
            val key: Long
            if (rel != null) {
                if (nowMonths - rel > 12 || rel > nowMonths + 1) continue
                key = rel * 1_000_000_000L + added.coerceAtMost(999_999_999L)
            } else {
                if (added <= 0L || nowMs - added * 1000L > 30L * 24 * 3600 * 1000) continue
                key = (nowMonths - 12) * 1_000_000_000L + added.coerceAtMost(999_999_999L)   // after the dated ones
            }
            keyed.add(key to s)
        }
        keyed.sortByDescending { it.first }
        val result = keyed.take(limit).map { it.second }
        newSource = all; newLimit = limit; newResult = result
        return result
    }

    /** Release month as year * 12 + month (year-only dates count as mid-year), or null when the title has no date. */
    private fun releaseMonths(s: Stream): Int? {
        fun fromDate(d: String?): Int? {
            val t = d?.trim() ?: return null
            if (t.length < 4) return null
            // "2025-03-14", "2025/03", or "14/03/2025": find a 4-digit year, and a month next to it when there is one.
            val y: Int; val m: Int?
            if (t[0].isDigit() && t[1].isDigit() && t[2].isDigit() && t[3].isDigit()) {
                y = t.substring(0, 4).toInt()
                m = if (t.length >= 7 && (t[4] == '-' || t[4] == '/')) t.substring(5, 7).toIntOrNull() else null
            } else if (t.length >= 10 && t[6].isDigit() && t[9].isDigit()) {
                y = t.substring(6, 10).toIntOrNull() ?: return null
                m = t.substring(3, 5).toIntOrNull()
            } else return null
            if (y < 1900 || y > 2100) return null
            return y * 12 + (if (m != null && m in 1..12) m else 6)
        }
        fromDate(s.releaseDate)?.let { return it }
        fromDate(s.year)?.let { return it }
        // "Title (2025)" at the end of the name.
        val n = s.name ?: return null
        val open = n.lastIndexOf('(')
        if (open >= 0 && n.length >= open + 6 && n[open + 5] == ')') {
            val y = n.substring(open + 1, open + 5).toIntOrNull()
            if (y != null && y in 1900..2100) return y * 12 + 6
        }
        return null
    }

    /** Newest first by the panel's "added" timestamp; items without one go last. */
    fun recentlyAdded(all: List<Stream>, limit: Int = 300): List<Stream> =
        all.sortedByDescending { it.added?.trim()?.toLongOrNull() ?: 0L }.take(limit)
}
