package com.lagradost.cloudstream3

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import android.view.MenuItem
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.navigation.NavController
import androidx.navigation.NavDestination
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavOptions
import androidx.navigation.fragment.NavHostFragment
import androidx.navigation.ui.setupWithNavController
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.navigationrail.NavigationRailView
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.CloudStreamApp.Companion.getKey
import com.lagradost.cloudstream3.CloudStreamApp.Companion.setKey
import com.lagradost.cloudstream3.CommonActivity.loadThemes
import com.lagradost.cloudstream3.CommonActivity.setActivityInstance
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.CommonActivity.updateLocale
import com.lagradost.cloudstream3.databinding.ActivityMainBinding
import com.lagradost.cloudstream3.databinding.ActivityMainTvBinding
import com.lagradost.cloudstream3.mvvm.Resource
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.network.initClient
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.home.LiveChannelEntry
import com.lagradost.cloudstream3.ui.player.GeneratorPlayer
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.Globals.updateTv
import com.lagradost.cloudstream3.utils.AppContextUtils.loadRepository
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.Event
import com.lagradost.cloudstream3.utils.InAppUpdater.runAutoUpdate
import com.lagradost.cloudstream3.utils.UIHelper.changeStatusBarState
import com.lagradost.cloudstream3.utils.UIHelper.enableEdgeToEdgeCompat
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import com.lagradost.cloudstream3.utils.UIHelper.setNavigationBarColorCompat
import kotlinx.coroutines.Job
import java.io.File
import java.nio.charset.Charset

class MainActivity : AppCompatActivity() {
    companion object {
        const val TAG = "MAINACT"
        var lastError: String? = null

        fun setLastError(context: Context) {
            if (lastError != null) return
            val errorFile = context.filesDir.resolve("last_error")
            if (errorFile.exists() && errorFile.isFile) {
                lastError = errorFile.readText(Charset.defaultCharset())
                errorFile.delete()
            } else {
                lastError = null
            }
        }

        private const val FILE_DELETE_KEY = "FILES_TO_DELETE_KEY"
        private var filesToDelete: Set<String>
            get() = getKey<Set<String>>(FILE_DELETE_KEY) ?: setOf()
            private set(value) = setKey(FILE_DELETE_KEY, value)

        fun deleteFileOnExit(file: File) {
            filesToDelete = filesToDelete + file.path
        }

        val afterPluginsLoadedEvent = Event<Boolean>()
        val mainPluginsLoadedEvent = Event<Boolean>()
        val afterRepositoryLoadedEvent = Event<Boolean>()
        val reloadHomeEvent = Event<Boolean>()
    }

    private var navView: BottomNavigationView? = null
    private var navRailView: NavigationRailView? = null
    private var checkUpdateOnNextStart = false

    fun playLiveGuideChannel(
        channel: LiveChannelEntry,
        playlist: List<LiveChannelEntry>,
        startIndex: Int,
        listTitle: String,
        cachedLoadResponse: LoadResponse? = null,
    ) {
        if (getApiFromNameNull(channel.apiName) == null) {
            showToast(R.string.no_data, Toast.LENGTH_SHORT)
            return
        }
        val generator = RepoLinkGenerator(
            playlist = playlist.ifEmpty { listOf(channel) },
            startIndex = startIndex,
            listTitle = listTitle,
            initialLoadResponse = cachedLoadResponse,
        )
        navigate(
            R.id.global_to_navigation_player,
            GeneratorPlayer.newInstance(generator)
        )
    }

    fun playChannelDirectly(card: SearchResponse) {
        val entry = LiveChannelEntry(
            number = "01",
            name = card.name,
            url = card.url,
            posterUrl = card.posterUrl,
            posterHeaders = card.posterHeaders,
            apiName = card.apiName,
            groupName = card.apiName,
            raw = card,
        )
        playLiveGuideChannel(
            channel = entry,
            playlist = listOf(entry),
            startIndex = 0,
            listTitle = card.apiName,
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        app.initClient(this, ignoreSSL = false)
        setLastError(this)
        loadThemes(this)
        enableEdgeToEdgeCompat()
        super.onCreate(savedInstanceState)

        CommonActivity.init(this)

        if (isLayout(TV or EMULATOR)) {
            val tvBinding = ActivityMainTvBinding.inflate(layoutInflater)
            setContentView(tvBinding.root)
            navView = tvBinding.navView
            navRailView = tvBinding.navRailView
        } else {
            val phoneBinding = ActivityMainBinding.inflate(layoutInflater)
            setContentView(phoneBinding.root)
            navView = phoneBinding.navView
            navRailView = phoneBinding.navRailView
        }

        setNavigationBarColorCompat(R.attr.primaryGrayBackground)
        setupNavigation()
        handleIntent(intent)

        ioSafe {
            RepositoryManager.ensureDefaultRepository()
            PluginManager.clearOatFilesAfterAppUpdate(this@MainActivity)
            ___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(this@MainActivity)
            mainPluginsLoadedEvent.invoke(true)
            afterPluginsLoadedEvent.invoke(false)

            runAutomaticExtensionUpdate()
            runAutoUpdate()
        }
    }

    /**
     * Background extension update on app start/resume. Successes and failures both get a toast
     * that says what happened; Settings → Update extensions retries it by hand.
     */
    private suspend fun runAutomaticExtensionUpdate() {
        val report = PluginManager.checkAndUpdateOnlinePlugins(
            this@MainActivity,
            forceRefresh = true,
            automatic = true
        )
        val message = when {
            report.failed.isNotEmpty() ->
                "${report.shortSummary()}\nRetry from Settings → Update extensions"

            report.updated.isNotEmpty() -> report.shortSummary()
            else -> null
        }
        message?.let { showToast(it, Toast.LENGTH_LONG) }
    }

    private fun setupNavigation() {
        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
                ?: return
        val navController = navHostFragment.navController

        navView?.setupWithNavController(navController)
        navRailView?.setupWithNavController(navController)

        val onItemSelected = { item: MenuItem ->
            onNavDestinationSelected(item, navController)
        }
        navView?.setOnItemSelectedListener(onItemSelected)
        navRailView?.setOnItemSelectedListener(onItemSelected)

        navController.addOnDestinationChangedListener { _, destination, _ ->
            updateNavVisibility(destination)
            hideKeyboard()
        }
    }

    private fun onNavDestinationSelected(item: MenuItem, navController: NavController): Boolean {
        return when (item.itemId) {
            R.id.navigation_home -> {
                if (navController.currentDestination?.id != R.id.navigation_home) {
                    if (!navController.popBackStack(R.id.navigation_home, false)) {
                        navController.navigate(R.id.navigation_home)
                    }
                }
                true
            }

            R.id.navigation_settings -> {
                if (navController.currentDestination?.id != R.id.navigation_settings) {
                    navController.popBackStack(R.id.navigation_home, false)
                    navController.navigate(R.id.navigation_settings)
                }
                true
            }

            else -> false
        }
    }

    private fun updateNavVisibility(destination: NavDestination, orientation: Int = resources.configuration.orientation) {
        val isPlayer = destination.id == R.id.navigation_player
        val isLand = orientation == Configuration.ORIENTATION_LANDSCAPE
        val isTvMode = isLayout(TV or EMULATOR) || resources.configuration.smallestScreenWidthDp >= 600
        val showRail = !isPlayer && !isTvMode && isLand
        val showBottom = !isPlayer && !isTvMode && isLayout(PHONE) && !isLand

        navRailView?.isVisible = showRail
        navView?.isVisible = showBottom
        if (isPlayer) {
            navRailView?.isGone = true
            navView?.isGone = true
        }
        changeStatusBarState(isPlayer)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        val dataString = intent?.dataString ?: return
        if (dataString.startsWith("cloudstreamrepo://")) {
            val url = dataString.removePrefix("cloudstreamrepo://")
                .let { if (it.startsWith("http")) it else "https://$it" }
            loadRepository(url)
        }
    }

    override fun onStart() {
        super.onStart()
        if (checkUpdateOnNextStart) {
            checkUpdateOnNextStart = false
            ioSafe {
                runAutomaticExtensionUpdate()
                runAutoUpdate()
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            checkUpdateOnNextStart = true
        }
    }

    override fun onResume() {
        super.onResume()
        setActivityInstance(this)
        updateLocale()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateLocale()
        updateTv()
        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.nav_host_fragment) as? NavHostFragment
        navHostFragment?.navController?.currentDestination?.let {
            updateNavVisibility(it, newConfig.orientation)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        CommonActivity.dispatchKeyEvent(this, event)?.let { return it }
        return super.dispatchKeyEvent(event)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        CommonActivity.onKeyDown(this, keyCode, event)?.let { return it }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        val files = filesToDelete
        files.forEach { path ->
            safe { File(path).deleteRecursively() }
        }
        filesToDelete = emptySet()
        super.onDestroy()
    }
}
