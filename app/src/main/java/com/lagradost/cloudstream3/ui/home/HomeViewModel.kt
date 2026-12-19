package com.lagradost.cloudstream3.ui.home

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.lagradost.cloudstream3.APIHolder.apis
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.ui.APIRepository
import com.lagradost.cloudstream3.utils.DataStoreHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

data class LiveChannelEntry(
    val number: String,
    val name: String,
    val url: String,
    val posterUrl: String?,
    val posterHeaders: Map<String, String>?,
    val apiName: String,
    val groupName: String,
    val raw: SearchResponse,
)

data class LiveGroupEntry(
    val name: String,
    val isFavourites: Boolean,
    val channels: List<LiveChannelEntry>,
)

data class LiveGuideUiState(
    val apiName: String,
    val groups: List<LiveGroupEntry>,
    val selectedGroupIndex: Int,
    val searchQuery: String,
    val listTitle: String,
    val visibleChannels: List<LiveChannelEntry>,
    val selectedChannelIndex: Int,
    val favouriteUrls: Set<String>,
    val playingUrl: String?,
) {
    val selectedChannel: LiveChannelEntry?
        get() = visibleChannels.getOrNull(selectedChannelIndex)
}

data class ChannelDetailsState(
    val url: String,
    val loading: Boolean,
    val plot: String,
)

class HomeViewModel : ViewModel() {

    sealed class HomeState {
        data object Loading : HomeState()
        data object NoExtensions : HomeState()
        data class Ready(val guide: LiveGuideUiState) : HomeState()
        data class Error(val message: String) : HomeState()
    }

    companion object {
        const val FAVOURITES_TITLE = "★ Favourites"
    }

    private var repo: APIRepository? = null
    private var loadJob: Job? = null
    private var detailsJob: Job? = null

    private var rawRows: List<HomePageList> = emptyList()
    private var allUniqueChannels: List<LiveChannelEntry> = emptyList()
    private var groups: List<LiveGroupEntry> = emptyList()
    private var favouriteUrls: MutableSet<String> = DataStoreHelper.favouriteChannelUrls.toMutableSet()
    private var selectedGroupIndex: Int = 1
    private var selectedChannelIndex: Int = 0
    private var searchQuery: String = ""
    private var playingUrl: String? = null

    private val detailsCache = ConcurrentHashMap<String, LoadResponse>()

    private val _homeState = MutableLiveData<HomeState>(HomeState.Loading)
    val homeState: LiveData<HomeState> = _homeState

    private val _channelDetails = MutableLiveData<ChannelDetailsState?>()
    val channelDetails: LiveData<ChannelDetailsState?> = _channelDetails

    private val onPluginsLoaded: (Boolean) -> Unit = { forceReload ->
        loadHome(forceReload = forceReload)
    }

    private val onReloadHome: (Boolean) -> Unit = { forceReload ->
        loadHome(forceReload = forceReload)
    }

    init {
        MainActivity.afterPluginsLoadedEvent += onPluginsLoaded
        MainActivity.mainPluginsLoadedEvent += onPluginsLoaded
        MainActivity.reloadHomeEvent += onReloadHome
    }

    override fun onCleared() {
        MainActivity.afterPluginsLoadedEvent -= onPluginsLoaded
        MainActivity.mainPluginsLoadedEvent -= onPluginsLoaded
        MainActivity.reloadHomeEvent -= onReloadHome
        loadJob?.cancel()
        detailsJob?.cancel()
        super.onCleared()
    }

    private fun resolveActiveApi(): MainAPI? {
        val savedName = DataStoreHelper.currentHomePage
        val preferred = savedName?.let { getApiFromNameNull(it) }?.takeIf { it.hasMainPage }
        return preferred ?: apis.firstOrNull { it.hasMainPage } ?: apis.firstOrNull()
    }

    fun getCachedLoadResponse(url: String): LoadResponse? = detailsCache[url]

    fun getCurrentVisibleChannels(): List<LiveChannelEntry> =
        (_homeState.value as? HomeState.Ready)?.guide?.visibleChannels.orEmpty()

    fun getCurrentListTitle(): String =
        (_homeState.value as? HomeState.Ready)?.guide?.listTitle.orEmpty()

    fun setPlayingChannelUrl(url: String?) {
        if (playingUrl == url) return
        playingUrl = url
        val ready = _homeState.value as? HomeState.Ready ?: return
        val idx = url?.let { u -> ready.guide.visibleChannels.indexOfFirst { it.url == u } } ?: -1
        if (idx >= 0) {
            selectedChannelIndex = idx
        }
        emitReadyState()
    }

    fun loadHome(forceReload: Boolean = false) {
        val api = resolveActiveApi()
        if (api == null) {
            repo = null
            rawRows = emptyList()
            allUniqueChannels = emptyList()
            groups = emptyList()
            _homeState.postValue(HomeState.NoExtensions)
            return
        }

        if (!forceReload && repo?.name == api.name && _homeState.value is HomeState.Ready) {
            return
        }

        DataStoreHelper.currentHomePage = api.name
        val activeRepo = APIRepository(api)
        repo = activeRepo

        loadJob?.cancel()
        _homeState.postValue(HomeState.Loading)
        loadJob = viewModelScope.launch(Dispatchers.IO) {
            when (val res = activeRepo.getMainPage(1, null)) {
                is Resource.Success -> {
                    val rows = res.value.filterNotNull().flatMap { it.items }
                    rawRows = rows
                    rebuildGuideFromRows(resetSelection = true)
                    emitReadyState()
                }

                is Resource.Failure -> {
                    _homeState.postValue(HomeState.Error(res.errorString))
                }

                else -> Unit
            }
        }
    }

    private fun rebuildGuideFromRows(resetSelection: Boolean) {
        val numberByUrl = LinkedHashMap<String, String>()
        val unique = ArrayList<LiveChannelEntry>()
        val builtGroups = ArrayList<LiveGroupEntry>()

        // Number unique channels across the whole guide (01, 02, ...) just like cloudstream-rs
        for (row in rawRows) {
            val groupEntries = ArrayList<LiveChannelEntry>(row.list.size)
            for (item in row.list) {
                val existingNum = numberByUrl[item.url]
                val num = existingNum ?: String.format("%02d", numberByUrl.size + 1).also {
                    numberByUrl[item.url] = it
                }
                val entry = LiveChannelEntry(
                    number = num,
                    name = item.name,
                    url = item.url,
                    posterUrl = item.posterUrl,
                    posterHeaders = item.posterHeaders,
                    apiName = item.apiName,
                    groupName = row.name,
                    raw = item,
                )
                groupEntries.add(entry)
                if (existingNum == null) {
                    unique.add(entry)
                }
            }
            builtGroups.add(LiveGroupEntry(name = row.name, isFavourites = false, channels = groupEntries))
        }

        allUniqueChannels = unique
        val favChannels = unique.filter { favouriteUrls.contains(it.url) }
        val finalGroups = ArrayList<LiveGroupEntry>(builtGroups.size + 1)
        finalGroups.add(LiveGroupEntry(name = FAVOURITES_TITLE, isFavourites = true, channels = favChannels))
        finalGroups.addAll(builtGroups)
        groups = finalGroups

        if (resetSelection) {
            selectedGroupIndex = if (favChannels.isNotEmpty()) 0 else if (finalGroups.size > 1) 1 else 0
            selectedChannelIndex = 0
            searchQuery = ""
        } else {
            selectedGroupIndex = selectedGroupIndex.coerceIn(0, (groups.size - 1).coerceAtLeast(0))
        }
    }

    private fun computeVisibleChannels(): Pair<String, List<LiveChannelEntry>> {
        val trimmed = searchQuery.trim()
        if (trimmed.isNotEmpty()) {
            val words = trimmed.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
            val matches = allUniqueChannels.filter { ch ->
                val hay = "${ch.number} ${ch.name} ${ch.groupName}".lowercase()
                words.all { hay.contains(it) }
            }
            return "SEARCH \"$trimmed\"" to matches
        }
        val g = groups.getOrNull(selectedGroupIndex) ?: return "" to emptyList()
        return g.name to g.channels
    }

    private fun emitReadyState() {
        val apiName = repo?.name ?: resolveActiveApi()?.name ?: "Live TV"
        val (title, visible) = computeVisibleChannels()
        selectedChannelIndex = if (visible.isEmpty()) 0 else selectedChannelIndex.coerceIn(0, visible.lastIndex)
        val uiState = LiveGuideUiState(
            apiName = apiName,
            groups = groups,
            selectedGroupIndex = selectedGroupIndex,
            searchQuery = searchQuery,
            listTitle = title,
            visibleChannels = visible,
            selectedChannelIndex = selectedChannelIndex,
            favouriteUrls = favouriteUrls.toSet(),
            playingUrl = playingUrl,
        )
        _homeState.postValue(HomeState.Ready(uiState))
        uiState.selectedChannel?.let { requestChannelDetails(it) } ?: _channelDetails.postValue(null)
    }

    fun selectGroup(index: Int, initialChannelIndex: Int = 0) {
        if (groups.isEmpty()) return
        val clamped = index.coerceIn(0, groups.lastIndex)
        val targetChannel = initialChannelIndex.coerceAtLeast(0)
        if (selectedGroupIndex == clamped && searchQuery.isEmpty() && selectedChannelIndex == targetChannel) return
        selectedGroupIndex = clamped
        searchQuery = ""
        selectedChannelIndex = targetChannel
        emitReadyState()
    }

    fun setSearchQuery(query: String) {
        if (searchQuery == query) return
        searchQuery = query
        selectedChannelIndex = 0
        if (_homeState.value is HomeState.Ready) {
            emitReadyState()
        }
    }

    fun selectChannel(index: Int) {
        val ready = _homeState.value as? HomeState.Ready ?: return
        val visible = ready.guide.visibleChannels
        if (visible.isEmpty()) return
        val clamped = index.coerceIn(0, visible.lastIndex)
        if (selectedChannelIndex == clamped) return
        selectedChannelIndex = clamped
        emitReadyState()
    }

    fun toggleFavourite(channel: LiveChannelEntry) {
        if (!favouriteUrls.add(channel.url)) {
            favouriteUrls.remove(channel.url)
        }
        DataStoreHelper.favouriteChannelUrls = favouriteUrls.toSet()
        rebuildGuideFromRows(resetSelection = false)
        emitReadyState()
    }

    private fun requestChannelDetails(channel: LiveChannelEntry) {
        detailsJob?.cancel()
        val cached = detailsCache[channel.url]
        if (cached != null) {
            _channelDetails.postValue(
                ChannelDetailsState(
                    url = channel.url,
                    loading = false,
                    plot = cached.plot?.trim().orEmpty().ifBlank { "${channel.groupName} · Live TV channel" },
                )
            )
            return
        }

        val activeRepo = repo ?: return
        _channelDetails.postValue(ChannelDetailsState(url = channel.url, loading = true, plot = ""))
        detailsJob = viewModelScope.launch(Dispatchers.IO) {
            delay(250)
            when (val res = activeRepo.load(channel.url)) {
                is Resource.Success -> {
                    val data = res.value
                    detailsCache[channel.url] = data
                    _channelDetails.postValue(
                        ChannelDetailsState(
                            url = channel.url,
                            loading = false,
                            plot = data.plot?.trim().orEmpty().ifBlank { "${channel.groupName} · Live TV channel" },
                        )
                    )
                }

                is Resource.Failure -> {
                    _channelDetails.postValue(
                        ChannelDetailsState(
                            url = channel.url,
                            loading = false,
                            plot = "${channel.groupName} · Live TV channel",
                        )
                    )
                }

                else -> Unit
            }
        }
    }
}
