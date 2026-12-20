package com.lagradost.cloudstream3.ui.settings.extensions

import android.app.Activity
import android.content.Context
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.PROVIDER_STATUS_DOWN
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.amap
import com.lagradost.cloudstream3.mvvm.launchSafe
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginManager.getPluginPath
import com.lagradost.cloudstream3.plugins.PluginWrapper
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.utils.txt
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread
import com.lagradost.cloudstream3.utils.Levenshtein
import kotlinx.coroutines.Job
import java.io.File

/**
 * The boolean signifies if the plugin list should be scrolled to the top, used for searching.
 * */
typealias PluginViewDataUpdate = Pair<Boolean, List<PluginViewData>>

class PluginsViewModel : ViewModel() {

    /** plugins is an unaltered list of plugins */
    private var plugins: List<PluginViewData> = emptyList()
        set(value) {
            // Also set all the plugin languages for easier filtering
            value.map { pluginViewData ->
                val language = pluginViewData.pluginWrapper.plugin.language?.lowercase()
                pluginLanguages.add(
                    when {
                        language.isNullOrBlank() -> "none"
                        else -> language.lowercase()
                    }
                )
                // not sorting as most likely this is a language tag instead of name
            }
            field = value
        }
    var pluginLanguages = mutableSetOf<String>() // set to avoid duplicates

    /** filteredPlugins is a subset of plugins following the current search query and tv type selection */
    private var _filteredPlugins = MutableLiveData<PluginViewDataUpdate>()
    var filteredPlugins: LiveData<PluginViewDataUpdate> = _filteredPlugins

    private val _loadError = MutableLiveData<String?>(null)
    val loadError: LiveData<String?> = _loadError

    private val _isLoading = MutableLiveData<Boolean>(false)
    val isLoading: LiveData<Boolean> = _isLoading

    val tvTypes = mutableListOf<String>()
    var selectedLanguages = listOf<String>()
    private var currentQuery: String? = null

    companion object {
        /** Repository listings by URL with the time they were fetched; entries expire so new versions show up. */
        private val repositoryCache: MutableMap<String, Pair<Long, List<PluginWrapper>>> =
            java.util.concurrent.ConcurrentHashMap()
        private const val REPOSITORY_CACHE_MS = 10 * 60 * 1000L
        const val TAG = "PLG"

        private fun isDownloaded(
            context: Context,
            pluginName: String,
            repositoryUrl: String
        ): Boolean {
            return getPluginPath(context, pluginName, repositoryUrl).exists()
        }

        private suspend fun getPluginsDetailed(
            repository: RepositoryData,
            canUseCache: Boolean = true
        ): RepositoryManager.FetchResult<List<PluginWrapper>> {
            Log.i(TAG, "getPlugins = $repository")
            if (canUseCache) {
                repositoryCache[repository.url]?.let { (fetchedAt, cached) ->
                    val fresh = System.currentTimeMillis() - fetchedAt < REPOSITORY_CACHE_MS
                    if (fresh && cached.isNotEmpty()) {
                        return RepositoryManager.FetchResult(cached, null)
                    }
                }
            }

            val result = RepositoryManager.getRepoPluginsDetailed(repository, forceRefresh = !canUseCache)
            result.data?.takeIf { it.isNotEmpty() }?.let {
                repositoryCache[repository.url] = System.currentTimeMillis() to it
            }
            return result
        }

        private suspend fun getPlugins(
            repository: RepositoryData,
            canUseCache: Boolean = true
        ): List<PluginWrapper> {
            return getPluginsDetailed(repository, canUseCache).data ?: emptyList()
        }

        /**
         * @param viewModel optional, updates the plugins livedata for that viewModel if included
         * */
        fun downloadAll(activity: Activity?, repository: RepositoryData, viewModel: PluginsViewModel?): Job =
            ioSafe {
                if (activity == null) return@ioSafe
                val plugins = getPlugins(repository)

                plugins.filter { pluginWrapper ->
                    !isDownloaded(
                        activity,
                        pluginWrapper.plugin.internalName,
                        repository.url
                    )
                }.also { list ->
                    main {
                        showToast(
                            when {
                                // No plugins at all
                                plugins.isEmpty() -> txt(
                                    R.string.no_plugins_found_error,
                                )
                                // All plugins downloaded
                                list.isEmpty() -> txt(
                                    R.string.batch_download_nothing_to_download_format,
                                    txt(R.string.plugin)
                                )

                                else -> txt(
                                    R.string.batch_download_start_format,
                                    list.size,
                                    txt(if (list.size == 1) R.string.plugin_singular else R.string.plugin)
                                )
                            },
                            Toast.LENGTH_SHORT
                        )
                    }
                }.amap { (_, repo, metadata) ->
                    metadata.name to PluginManager.downloadPluginDetailed(
                        activity,
                        metadata.url,
                        metadata.fileHash,
                        metadata.internalName,
                        repo.url,
                        metadata.status != PROVIDER_STATUS_DOWN
                    )
                }.main { results ->
                    val list = results.map { it.second.success }
                    val failures = results.filter { !it.second.success }
                    if (failures.isNotEmpty()) {
                        PluginUpdateFeedback.showFailure(
                            activity,
                            if (failures.size == 1) "Could not install ${failures.first().first}"
                            else "Could not install ${failures.size} extensions",
                            failures.joinToString("\n\n") { (name, result) ->
                                "✗ $name:\n   ${result.error ?: "unknown error"}"
                            }
                        ) { downloadAll(activity, repository, viewModel) }
                    }
                    if (list.any { it }) {
                        showToast(
                            txt(
                                R.string.batch_download_finish_format,
                                list.count { it },
                                txt(if (list.size == 1) R.string.plugin_singular else R.string.plugin)
                            ),
                            Toast.LENGTH_SHORT
                        )
                        viewModel?.updatePluginListPrivate(activity, listOf(repository))
                        MainActivity.afterPluginsLoadedEvent.invoke(true)
                    }
                }
            }
    }

    /**
     * @param isLocal defines if the plugin data is from local data instead of repo
     * Will only allow removal of plugins. Used for the local file management.
     * */
    fun handlePluginAction(
        activity: Activity?,
        repositoryUrls: List<RepositoryData>,
        pluginWrapper: PluginWrapper,
        isLocal: Boolean
    ): Job = ioSafe {
        Log.i(TAG, "handlePluginAction = ${repositoryUrls}, $pluginWrapper, $isLocal")

        if (activity == null) return@ioSafe
        val (_, repositoryData, metadata) = pluginWrapper

        val file = if (isLocal) File(pluginWrapper.plugin.url) else getPluginPath(
            activity,
            pluginWrapper.plugin.internalName,
            pluginWrapper.repositoryData.url
        )

        val success = if (file.exists()) {
            val deleted = PluginManager.deletePlugin(file)
            if (deleted) {
                showToast(R.string.plugin_deleted, Toast.LENGTH_SHORT)
            } else {
                PluginUpdateFeedback.showFailure(
                    activity,
                    "Could not delete ${metadata.name}",
                    "The extension file could not be removed. Restart the app and try again."
                )
            }
            deleted
        } else {
            val isEnabled = pluginWrapper.plugin.status != PROVIDER_STATUS_DOWN
            showToast("Installing ${metadata.name} v${metadata.version}…", Toast.LENGTH_SHORT)
            val result = PluginManager.downloadPluginDetailed(
                activity,
                metadata.url,
                metadata.fileHash,
                metadata.internalName,
                repositoryData.url,
                isEnabled
            )
            if (result.success) {
                showToast(
                    if (isEnabled) "${metadata.name} v${metadata.version} installed"
                    else activity.getString(R.string.plugin_downloaded),
                    Toast.LENGTH_SHORT
                )
            } else {
                PluginUpdateFeedback.showFailure(
                    activity,
                    "Could not install ${metadata.name} v${metadata.version}",
                    result.error ?: "Unknown error"
                ) { handlePluginAction(activity, repositoryUrls, pluginWrapper, isLocal) }
            }
            result.success
        }

        if (success) {
            MainActivity.afterPluginsLoadedEvent.invoke(true)
            refreshAfterChange(activity, repositoryUrls, isLocal)
        }
    }

    private suspend fun refreshAfterChange(
        context: Context,
        repositoryUrls: List<RepositoryData>,
        isLocal: Boolean,
    ) {
        if (isLocal) {
            updatePluginListLocalPrivate(context)
        } else {
            updatePluginListPrivate(context, repositoryUrls, forceRefresh = true)
        }
    }

    /**
     * Manual update (or reinstall) of one installed extension. The repository is re-read first so
     * the newest file is fetched; on failure a dialog explains why and offers Retry.
     */
    fun updatePlugin(
        activity: Activity?,
        repositoryUrls: List<RepositoryData>,
        item: PluginViewData,
        isLocal: Boolean,
        reinstall: Boolean = false,
    ): Job = ioSafe {
        if (activity == null) return@ioSafe
        val online = item.onlineWrapper ?: item.pluginWrapper.takeIf { !isLocal }
        if (online == null) {
            PluginUpdateFeedback.showFailure(
                activity,
                "Cannot update ${item.pluginWrapper.plugin.name}",
                "This extension is not listed in any added repository, so there is nothing to download. " +
                        "Add its repository in Settings → Extensions first."
            )
            return@ioSafe
        }
        val name = online.plugin.name
        val target = "v${online.plugin.version}"
        val verb = if (reinstall) "Reinstalling" else "Updating"
        showToast("$verb $name to $target…", Toast.LENGTH_SHORT)

        val result = PluginManager.updatePluginNow(
            activity,
            online.plugin.internalName,
            online.repositoryData
        )
        if (result.success) {
            val loadedVersion = PluginManager.getPluginsOnline().firstOrNull {
                it.filePath == getPluginPath(activity, online.plugin.internalName, online.repositoryData.url).absolutePath
            }?.version?.takeIf { it >= 0 }?.let { "v$it" } ?: target
            showToast(
                if (reinstall) "$name $loadedVersion reinstalled" else "$name updated to $loadedVersion",
                Toast.LENGTH_LONG
            )
        } else {
            val kept = item.installedVersion?.takeIf { it >= 0 }?.let {
                "\n\nThe installed v$it is still in use."
            } ?: ""
            PluginUpdateFeedback.showFailure(
                activity,
                "${if (reinstall) "Reinstall" else "Update"} of $name failed",
                (result.error ?: "Unknown error") + kept
            ) { updatePlugin(activity, repositoryUrls, item, isLocal, reinstall) }
        }
        refreshAfterChange(activity, repositoryUrls, isLocal)
    }

    private suspend fun updatePluginListPrivate(
        context: Context,
        repositories: List<RepositoryData>,
        forceRefresh: Boolean = false,
    ) {
        _isLoading.postValue(true)
        _loadError.postValue(null)

        val isAdult = PreferenceManager.getDefaultSharedPreferences(context)
            .getStringSet(context.getString(R.string.prefer_media_type_key), emptySet())
            ?.contains(TvType.NSFW.ordinal.toString()) == true

        val installedByPath = PluginManager.getPluginsOnline().associateBy { it.filePath }
        var firstError: String? = null
        val plugins = repositories.flatMap { repositoryUrl ->
            if (forceRefresh) {
                repositoryCache.remove(repositoryUrl.url)
            }
            val result = getPluginsDetailed(repositoryUrl, canUseCache = !forceRefresh)
            if (result.error != null && firstError == null) {
                firstError = result.error
            }
            result.data.orEmpty()
        }

        val list = plugins.filter {
            // Show all non-nsfw plugins or all if nsfw is enabled
            it.plugin.tvTypes?.contains(TvType.NSFW.name) != true || isAdult
        }.map { plugin ->
            val path = getPluginPath(context, plugin.plugin.internalName, plugin.repositoryData.url)
            val installed = installedByPath[path.absolutePath]
            PluginViewData(
                plugin,
                path.exists(),
                installedVersion = installed?.version,
                onlineWrapper = plugin,
            )
        }

        this.plugins = list
        _isLoading.postValue(false)
        _loadError.postValue(if (list.isEmpty()) firstError else null)
        _filteredPlugins.postValue(
            false to list.filterTvTypes().filterLang().sortByQuery(currentQuery)
        )
    }

    // Perhaps can be optimized?
    private fun List<PluginViewData>.filterTvTypes(): List<PluginViewData> {
        if (tvTypes.isEmpty()) return this
        return this.filter {
            (it.pluginWrapper.plugin.tvTypes?.any { type -> tvTypes.contains(type) } == true) ||
                    (tvTypes.contains(TvType.Others.name) && (it.pluginWrapper.plugin.tvTypes
                        ?: emptyList()).isEmpty())
        }
    }

    private fun List<PluginViewData>.filterLang(): List<PluginViewData> {
        if (selectedLanguages.isEmpty()) return this // do not filter
        return this.filter {
            if (it.pluginWrapper.plugin.language == null) {
                return@filter selectedLanguages.contains("none")
            }
            selectedLanguages.contains(it.pluginWrapper.plugin.language.lowercase())
        }
    }

    private fun List<PluginViewData>.sortByQuery(query: String?): List<PluginViewData> {
        return if (query.isNullOrBlank()) {
            // Return list to base state if no query
            this.sortedBy { it.pluginWrapper.plugin.name }
        } else {
            this.mapNotNull {
                // Try matching name
                val score = Levenshtein.partialRatio(
                    it.pluginWrapper.plugin.name.lowercase(),
                    query.lowercase()
                ).takeIf { score -> score > 80 } ?:
                // Fallback to description, but limit characters to reduce lag
                it.pluginWrapper.plugin.description?.lowercase()?.take(64)
                    ?.let { description ->
                        Levenshtein.partialRatio(
                            description,
                            query.lowercase()
                        )
                    }?.takeIf { score -> score > 80 } ?: return@mapNotNull null
                it to score
            }.sortedBy {
                -it.second
            }.map { it.first }
        }
    }

    fun updateFilteredPlugins() {
        _filteredPlugins.postValue(
            false to plugins.filterTvTypes().filterLang().sortByQuery(currentQuery)
        )
    }

    fun clear() {
        currentQuery = null
        _loadError.postValue(null)
        _isLoading.postValue(false)
        _filteredPlugins.postValue(
            false to emptyList()
        )
    }

    fun updatePluginList(
        context: Context?,
        repositories: List<RepositoryData>,
        forceRefresh: Boolean = false,
    ) = viewModelScope.launchSafe {
        if (context == null) return@launchSafe
        Log.i(TAG, "updatePluginList = $repositories (forceRefresh=$forceRefresh)")
        updatePluginListPrivate(context, repositories, forceRefresh = forceRefresh)
    }

    fun search(query: String?) {
        currentQuery = query
        _filteredPlugins.postValue(
            true to plugins.filterTvTypes().filterLang().sortByQuery(query)
        )
    }

    /**
     * Update the list but only with the local data. Used for file management.
     * */
    fun updatePluginListLocal(context: Context? = null) = viewModelScope.launchSafe {
        updatePluginListLocalPrivate(context)
    }

    private suspend fun updatePluginListLocalPrivate(context: Context?) {
        Log.i(TAG, "updatePluginList = local")

        // Match each installed online extension with its repository listing, so the
        // Installed screen can offer "Update" too.
        val onlineByPath = mutableMapOf<String, PluginWrapper>()
        if (context != null) {
            val repos = (RepositoryManager.getRepositories() + RepositoryManager.PREBUILT_REPOSITORIES)
                .distinctBy { it.url }
            repos.toList().amap { repo -> getPlugins(repo) }.flatten().forEach { wrapper ->
                val path = getPluginPath(context, wrapper.plugin.internalName, wrapper.repositoryData.url)
                onlineByPath.putIfAbsent(path.absolutePath, wrapper)
            }
        }

        val downloadedPlugins = (PluginManager.getPluginsOnline() + PluginManager.getPluginsLocal())
            .distinctBy { it.filePath }
            .map {
                PluginViewData(
                    PluginWrapper.getLocalPluginWrapper(it.toSitePlugin()),
                    true,
                    installedVersion = it.version,
                    onlineWrapper = onlineByPath[it.filePath],
                )
            }

        plugins = downloadedPlugins
        _filteredPlugins.postValue(
            false to downloadedPlugins.filterTvTypes().filterLang().sortByQuery(currentQuery)
        )
    }
}
