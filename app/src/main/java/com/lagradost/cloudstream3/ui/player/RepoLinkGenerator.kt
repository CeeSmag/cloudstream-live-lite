package com.lagradost.cloudstream3.ui.player

import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.APIHolder.unixTime
import com.lagradost.cloudstream3.LiveStreamLoadResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.ui.home.LiveChannelEntry
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import java.util.concurrent.ConcurrentHashMap

data class LiveChannelItem(
    val headerName: String,
    val name: String?,
    val poster: String?,
    val data: String,
    val apiName: String,
    val id: Int,
    val tvType: TvType = TvType.Live,
)

class RepoLinkGenerator(
    var playlist: List<LiveChannelEntry>,
    startIndex: Int = 0,
    var listTitle: String = "",
    initialLoadResponse: LoadResponse? = null,
) {
    companion object {
        private val SUPPORTED_TYPES = setOf(
            ExtractorLinkType.M3U8,
            ExtractorLinkType.DASH,
            ExtractorLinkType.VIDEO,
        )

        private data class LinkCacheEntry(
            val links: MutableList<ExtractorLink>,
            var timestamp: Long,
        )

        private val linkCache = HashMap<Pair<String, String>, LinkCacheEntry>()
        private val loadCache = ConcurrentHashMap<String, LoadResponse>()
    }

    var currentIndex: Int = startIndex.coerceIn(0, (playlist.size - 1).coerceAtLeast(0))

    init {
        val current = playlist.getOrNull(currentIndex)
        if (current != null && initialLoadResponse != null) {
            loadCache[current.url] = initialLoadResponse
        }
    }

    val currentEntry: LiveChannelEntry?
        get() = playlist.getOrNull(currentIndex)

    fun replacePlaylist(
        newPlaylist: List<LiveChannelEntry>,
        newTitle: String,
        startIndex: Int,
    ) {
        playlist = newPlaylist
        listTitle = newTitle
        currentIndex = startIndex.coerceIn(0, (newPlaylist.size - 1).coerceAtLeast(0))
    }

    suspend fun loadLinksForCurrent(
        clearCache: Boolean = false,
        onLink: (ExtractorLink) -> Unit,
    ): Boolean {
        val entry = currentEntry ?: return false
        val cacheKey = entry.apiName to entry.url

        synchronized(linkCache) {
            val cached = linkCache[cacheKey]
            val isFresh = cached != null && (unixTime - cached.timestamp) < 60 * 15
            if (!clearCache && isFresh && cached.links.isNotEmpty()) {
                cached.links.forEach(onLink)
                return true
            }
            if (clearCache) {
                linkCache.remove(cacheKey)
                loadCache.remove(entry.url)
            }
        }

        val api = getApiFromNameNull(entry.apiName) ?: return false
        val repo = APIRepository(api)

        val loadResp = if (!clearCache) {
            loadCache[entry.url]
        } else {
            null
        } ?: when (val res = repo.load(entry.url)) {
            is Resource.Success -> res.value.also { loadCache[entry.url] = it }
            else -> null
        }

        val streamData = (loadResp as? LiveStreamLoadResponse)?.dataUrl ?: entry.url
        val seenUrls = ConcurrentHashMap.newKeySet<String>()
        val collected = mutableListOf<ExtractorLink>()

        val ok = repo.loadLinks(
            data = streamData,
            isCasting = false,
            subtitleCallback = {},
            callback = { link ->
                if (link.url.isNotBlank() &&
                    SUPPORTED_TYPES.contains(link.type) &&
                    seenUrls.add(link.url)
                ) {
                    synchronized(collected) { collected.add(link) }
                    onLink(link)
                }
            }
        )

        if (collected.isNotEmpty()) {
            synchronized(linkCache) {
                linkCache[cacheKey] = LinkCacheEntry(collected.toMutableList(), unixTime)
            }
        }
        return ok || collected.isNotEmpty()
    }
}
