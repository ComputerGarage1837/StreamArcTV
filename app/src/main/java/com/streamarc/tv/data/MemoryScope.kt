package com.streamarc.tv.data

import android.content.Context
import com.streamarc.tv.util.AppLog

/**
 * Only one side's lists are kept in memory at a time. Live TV (channels and the TV guide) and Video on Demand (the
 * movie and show catalogues) are each tens of megabytes on a big account, and a small box has no room for both while
 * a stream plays. Entering one side lets go of the other; both stay on storage, so going back reloads them from there
 * (a few seconds on a slow box) instead of downloading them again.
 */
object MemoryScope {
    @Volatile private var current: Service? = null

    /** Call on the main thread when a Live TV or VOD screen opens. */
    fun enter(context: Context, service: Service) {
        if (current == service) return
        val first = current == null
        current = service
        if (first) return   // nothing of the other side has been loaded yet in this run
        val other = if (service == Service.LIVE) Service.VOD else Service.LIVE
        CatalogCache.dropMemory(other)
        EpgCache.dropMemory(other)
        if (other == Service.VOD) {
            SeriesCache.clear()
            Tmdb.clearMemory()
        }
        if (com.streamarc.tv.player.ChannelQueue.service == other) com.streamarc.tv.player.ChannelQueue.clear()
        try { com.bumptech.glide.Glide.get(context).clearMemory() } catch (_: Exception) {}
        AppLog.mem("Memory", "opened ${service.name}: let go of the ${other.name} lists")
    }
}
