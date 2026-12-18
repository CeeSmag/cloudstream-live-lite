package com.lagradost.cloudstream3.ui.player

import android.content.pm.ActivityInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.appcompat.app.AlertDialog
import androidx.core.net.toUri
import androidx.core.view.isVisible
import androidx.fragment.app.activityViewModels
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.BehindLiveWindowException
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.databinding.FragmentPlayerBinding
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.home.LiveChannelAdapter
import com.lagradost.cloudstream3.ui.player.live.LiveHelper
import com.lagradost.cloudstream3.ui.player.live.PREFERRED_LIVE_OFFSET
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.UIHelper.hideSystemUI
import com.lagradost.cloudstream3.utils.UIHelper.showSystemUI
import kotlinx.coroutines.Job

@OptIn(UnstableApi::class)
class GeneratorPlayer : BaseFragment<FragmentPlayerBinding>(
    BaseFragment.BindingCreator.Inflate(FragmentPlayerBinding::inflate)
) {
    companion object {
        private const val TAG = "LivePlayer"
        private const val CONTROLS_AUTO_HIDE_MS = 2_500L
        private const val ZAP_DEBOUNCE_MS = 250L
        private const val ZAP_TOAST_MS = 1_500L

        @Volatile
        private var lastGenerator: RepoLinkGenerator? = null

        fun newInstance(generator: RepoLinkGenerator): Bundle {
            lastGenerator = generator
            return Bundle()
        }

        private val RESIZE_MODES = listOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT to "Fit",
            AspectRatioFrameLayout.RESIZE_MODE_FILL to "Fill",
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "Zoom",
        )
    }

    private val homeViewModel: HomeViewModel by activityViewModels()

    private var generator: RepoLinkGenerator? = null
    private var exoPlayer: ExoPlayer? = null
    private var loadLinksJob: Job? = null
    private var overlayAdapter: LiveChannelAdapter? = null

    private val links = mutableListOf<ExtractorLink>()
    private var currentLinkIndex = 0
    private var hasStartedPlayingCurrentLink = false
    private var liveRecoveryAttempts = 0
    private var currentResizeIdx = 0
    private var userPaused = false
    private var loadGeneration = 0
    private var overlayHighlightIndex = 0
    private val playerKeyListener: (Pair<KeyEvent?, Boolean>) -> Boolean = { (event, handled) ->
        handleKeyEvent(event, handled)
    }

    private val uiHandler = Handler(Looper.getMainLooper())
    private val hideControlsRunnable = Runnable {
        binding?.playerControlsOverlay?.isVisible = false
    }
    private val hideZapToastRunnable = Runnable {
        binding?.playerZapToast?.isVisible = false
    }
    private val pendingZapRunnable = Runnable {
        reloadChannelLinks(clearCache = false)
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val b = binding ?: return
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    b.playerLoading.isVisible = true
                }

                Player.STATE_READY -> {
                    b.playerLoading.isVisible = false
                    hasStartedPlayingCurrentLink = true
                    liveRecoveryAttempts = 0
                    if (!userPaused) {
                        exoPlayer?.let { p ->
                            if (!p.playWhenReady) p.playWhenReady = true
                            if (!p.isPlaying) p.play()
                        }
                    }
                    updatePlayPauseIcon()
                    scheduleAutoHide()
                }

                Player.STATE_ENDED -> {
                    b.playerLoading.isVisible = false
                    updatePlayPauseIcon()
                }

                Player.STATE_IDLE -> {
                    updatePlayPauseIcon()
                }
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayPauseIcon()
            if (isPlaying) {
                scheduleAutoHide()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.w(TAG, "Playback error on link #$currentLinkIndex: ${error.errorCodeName}", error)

            val cause = error.cause
            val isLiveRecoverable =
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW ||
                    cause is BehindLiveWindowException ||
                    cause is HlsPlaylistTracker.PlaylistStuckException

            if (isLiveRecoverable && liveRecoveryAttempts < 2) {
                liveRecoveryAttempts++
                exoPlayer?.let { p ->
                    p.seekToDefaultPosition()
                    p.playWhenReady = !userPaused
                    p.prepare()
                    if (!userPaused) p.play()
                }
                return
            }

            if (!hasStartedPlayingCurrentLink && currentLinkIndex + 1 < links.size) {
                currentLinkIndex++
                playLinkAt(currentLinkIndex)
                return
            }

            binding?.playerLoading?.isVisible = false
            showControls(autoHide = false)
            showToast(
                error.localizedMessage ?: getString(R.string.error_loading_links_toast),
                Toast.LENGTH_SHORT
            )
        }
    }

    override fun fixLayout(view: View) {}

    override fun onBindingCreated(binding: FragmentPlayerBinding) {
        generator = lastGenerator
        val entry = generator?.currentEntry
        if (entry == null) {
            dispatchBackPressed()
            return
        }

        if (isLayout(PHONE)) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        activity?.hideSystemUI()

        currentResizeIdx = DataStoreHelper.resizeMode.coerceIn(0, RESIZE_MODES.lastIndex)
        applyResizeMode()
        updateHeaderForCurrentChannel()
        setupChannelOverlay(binding)

        binding.playerRoot.setOnClickListener {
            if (binding.playerChannelOverlay.isVisible) {
                setChannelOverlayVisible(false)
            } else {
                toggleControls()
            }
        }

        binding.playerBackBtn.setOnClickListener {
            restorePhoneOrientation()
            dispatchBackPressed()
        }

        binding.playerPlayPauseBtn.setOnClickListener {
            val p = exoPlayer ?: return@setOnClickListener
            if (p.isPlaying) {
                userPaused = true
                p.pause()
            } else {
                userPaused = false
                if (p.playbackState == Player.STATE_ENDED || p.playbackState == Player.STATE_IDLE) {
                    p.seekToDefaultPosition()
                    p.prepare()
                }
                p.playWhenReady = true
                p.play()
            }
            updatePlayPauseIcon()
            scheduleAutoHide()
        }

        binding.playerChannelsBtn.setOnClickListener {
            setChannelOverlayVisible(!binding.playerChannelOverlay.isVisible)
        }

        binding.playerOverlayCloseBtn.setOnClickListener {
            setChannelOverlayVisible(false)
        }

        binding.playerPrevChBtn.setOnClickListener {
            zapChannel(-1)
        }

        binding.playerNextChBtn.setOnClickListener {
            zapChannel(+1)
        }

        binding.playerSourcesBtn.setOnClickListener {
            showSourcePickerDialog()
        }

        binding.playerResizeBtn.setOnClickListener {
            currentResizeIdx = (currentResizeIdx + 1) % RESIZE_MODES.size
            DataStoreHelper.resizeMode = currentResizeIdx
            applyResizeMode()
            scheduleAutoHide()
        }

        binding.playerReloadBtn.setOnClickListener {
            userPaused = false
            reloadChannelLinks(clearCache = true)
        }

        CommonActivity.keyEventListener = playerKeyListener

        userPaused = false
        reloadChannelLinks(clearCache = false)
    }

    private fun setupChannelOverlay(binding: FragmentPlayerBinding) {
        val gen = generator ?: return
        val hasMultiple = gen.playlist.size > 1
        binding.playerChannelsBtn.isVisible = gen.playlist.isNotEmpty()
        binding.playerPrevChBtn.isVisible = hasMultiple
        binding.playerNextChBtn.isVisible = hasMultiple

        binding.playerOverlayTitle.text = if (gen.listTitle.isNotBlank()) {
            "CHANNELS · ${gen.listTitle}"
        } else {
            "CHANNELS"
        }

        overlayAdapter = LiveChannelAdapter(
            showFavouriteToggle = false,
            showGroupSubtitle = false,
            onChannelClick = { _, index ->
                switchToChannelIndex(index, immediate = true)
                setChannelOverlayVisible(false)
            }
        )
        binding.playerOverlayRecycler.itemAnimator = null
        binding.playerOverlayRecycler.adapter = overlayAdapter
        refreshOverlayList()
    }

    private fun refreshOverlayList() {
        val gen = generator ?: return
        val playingUrl = gen.currentEntry?.url
        overlayAdapter?.submit(
            channels = gen.playlist,
            selected = gen.currentIndex,
            playing = playingUrl,
            favourites = emptySet(),
        )
    }

    private fun focusOverlayPosition(pos: Int) {
        val b = binding ?: return
        val count = overlayAdapter?.itemCount ?: 0
        if (count == 0) return
        val clamped = pos.coerceIn(0, count - 1)
        overlayHighlightIndex = clamped
        val existing = b.playerOverlayRecycler.findViewHolderForAdapterPosition(clamped)
        if (existing != null) {
            if (existing.itemView.top < 0 || existing.itemView.bottom > b.playerOverlayRecycler.height) {
                b.playerOverlayRecycler.scrollToPosition(clamped)
            }
            existing.itemView.requestFocus()
            return
        }
        b.playerOverlayRecycler.scrollToPosition(clamped)
        b.playerOverlayRecycler.post {
            b.playerOverlayRecycler.findViewHolderForAdapterPosition(clamped)?.itemView?.requestFocus()
                ?: b.playerOverlayRecycler.postDelayed({
                    b.playerOverlayRecycler.findViewHolderForAdapterPosition(clamped)?.itemView?.requestFocus()
                }, 60)
        }
    }

    private fun setChannelOverlayVisible(visible: Boolean) {
        val b = binding ?: return
        b.playerChannelOverlay.isVisible = visible
        b.playerChannelsBtn.isSelected = visible
        uiHandler.removeCallbacks(hideControlsRunnable)
        b.playerControlsOverlay.isVisible = false
        if (visible) {
            refreshOverlayList()
            val targetIdx = generator?.currentIndex ?: 0
            overlayHighlightIndex = targetIdx
            b.playerOverlayRecycler.scrollToPosition(targetIdx)
            b.playerOverlayRecycler.post { focusOverlayPosition(targetIdx) }
        } else {
            b.playerOverlayRecycler.clearFocus()
        }
    }

    private fun zapChannel(delta: Int) {
        val gen = generator ?: return
        if (gen.playlist.size <= 1) return
        val next = (gen.currentIndex + delta + gen.playlist.size) % gen.playlist.size
        switchToChannelIndex(next, immediate = false)
    }

    private fun switchToChannelIndex(index: Int, immediate: Boolean) {
        val gen = generator ?: return
        if (gen.playlist.isEmpty()) return
        val clamped = index.coerceIn(0, gen.playlist.lastIndex)
        gen.currentIndex = clamped
        userPaused = false

        val entry = gen.currentEntry ?: return
        homeViewModel.setPlayingChannelUrl(entry.url)
        updateHeaderForCurrentChannel()
        refreshOverlayList()
        showZapToast("CH ${entry.number} · ${entry.name}")

        uiHandler.removeCallbacks(pendingZapRunnable)
        if (immediate) {
            reloadChannelLinks(clearCache = false)
        } else {
            uiHandler.postDelayed(pendingZapRunnable, ZAP_DEBOUNCE_MS)
        }
    }

    private fun updateHeaderForCurrentChannel() {
        val entry = generator?.currentEntry ?: return
        binding?.playerChannelTitle?.text = "CH ${entry.number} · ${entry.name}"
        binding?.playerStreamSubtitle?.text = "${entry.groupName} · ${getString(R.string.loading)}"
    }

    private fun showZapToast(text: String) {
        val b = binding ?: return
        b.playerZapToast.text = text
        b.playerZapToast.isVisible = true
        uiHandler.removeCallbacks(hideZapToastRunnable)
        uiHandler.postDelayed(hideZapToastRunnable, ZAP_TOAST_MS)
    }

    private fun handleKeyEvent(event: KeyEvent?, alreadyHandled: Boolean): Boolean {
        if (event == null || event.action != KeyEvent.ACTION_DOWN) return false
        val b = binding ?: return false
        val channelOverlayOpen = b.playerChannelOverlay.isVisible
        val controlsVisible = b.playerControlsOverlay.isVisible

        return when (event.keyCode) {
            KeyEvent.KEYCODE_CHANNEL_UP,
            KeyEvent.KEYCODE_PAGE_UP -> {
                zapChannel(+1)
                true
            }

            KeyEvent.KEYCODE_CHANNEL_DOWN,
            KeyEvent.KEYCODE_PAGE_DOWN -> {
                zapChannel(-1)
                true
            }

            KeyEvent.KEYCODE_C,
            KeyEvent.KEYCODE_GUIDE -> {
                setChannelOverlayVisible(!channelOverlayOpen)
                true
            }

            KeyEvent.KEYCODE_MENU,
            KeyEvent.KEYCODE_INFO -> {
                if (channelOverlayOpen) {
                    setChannelOverlayVisible(false)
                }
                if (controlsVisible) {
                    uiHandler.removeCallbacks(hideControlsRunnable)
                    b.playerControlsOverlay.isVisible = false
                } else {
                    showControls(autoHide = true)
                    b.playerPlayPauseBtn.requestFocus()
                }
                true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                b.playerPlayPauseBtn.performClick()
                true
            }

            KeyEvent.KEYCODE_BACK -> {
                when {
                    channelOverlayOpen -> {
                        setChannelOverlayVisible(false)
                        true
                    }

                    controlsVisible -> {
                        b.playerControlsOverlay.isVisible = false
                        true
                    }

                    else -> {
                        restorePhoneOrientation()
                        false
                    }
                }
            }

            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (channelOverlayOpen) {
                    val focused = activity?.currentFocus
                    val itemView = focused?.let { b.playerOverlayRecycler.findContainingItemView(it) }
                    val pos = if (itemView != null) {
                        b.playerOverlayRecycler.getChildAdapterPosition(itemView)
                    } else {
                        overlayHighlightIndex
                    }
                    if (pos >= 0) {
                        switchToChannelIndex(pos, immediate = true)
                        setChannelOverlayVisible(false)
                        return true
                    }
                    return false
                }
                if (!controlsVisible) {
                    // Classic Live TV / IPTV: OK opens the Channel List drawer
                    setChannelOverlayVisible(true)
                    true
                } else {
                    scheduleAutoHide()
                    false
                }
            }

            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (channelOverlayOpen) {
                    val focused = activity?.currentFocus
                    val itemView = focused?.let { b.playerOverlayRecycler.findContainingItemView(it) }
                    val pos = if (itemView != null) {
                        b.playerOverlayRecycler.getChildAdapterPosition(itemView)
                    } else {
                        overlayHighlightIndex
                    }
                    val count = overlayAdapter?.itemCount ?: 0
                    return when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (count > 0) focusOverlayPosition((pos + 1).coerceAtMost(count - 1))
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (count > 0) focusOverlayPosition((pos - 1).coerceAtLeast(0))
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            setChannelOverlayVisible(false)
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_RIGHT -> true
                        else -> true
                    }
                }
                if (!controlsVisible) {
                    // Classic Live TV / IPTV Standard:
                    // UP/DOWN = Next/Prev channel, OK = Channel List, LEFT/RIGHT = Player Controls
                    return when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            zapChannel(+1)
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            zapChannel(-1)
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_LEFT,
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            showControls(autoHide = true)
                            b.playerPlayPauseBtn.requestFocus()
                            true
                        }

                        else -> false
                    }
                } else {
                    scheduleAutoHide()
                    false
                }
            }

            else -> false
        }
    }

    private fun toggleControls() {
        val b = binding ?: return
        if (b.playerControlsOverlay.isVisible) {
            uiHandler.removeCallbacks(hideControlsRunnable)
            b.playerControlsOverlay.isVisible = false
        } else {
            showControls(autoHide = true)
        }
    }

    private fun showControls(autoHide: Boolean) {
        val b = binding ?: return
        b.playerControlsOverlay.isVisible = true
        if (autoHide) {
            scheduleAutoHide()
        } else {
            uiHandler.removeCallbacks(hideControlsRunnable)
        }
    }

    private fun scheduleAutoHide() {
        uiHandler.removeCallbacks(hideControlsRunnable)
        if (exoPlayer?.isPlaying == true || !userPaused) {
            uiHandler.postDelayed(hideControlsRunnable, CONTROLS_AUTO_HIDE_MS)
        }
    }

    private fun applyResizeMode() {
        val (mode, label) = RESIZE_MODES[currentResizeIdx]
        binding?.exoPlayerView?.resizeMode = mode
        binding?.playerResizeBtn?.text = label
    }

    private fun updatePlayPauseIcon() {
        val isPlaying = exoPlayer?.isPlaying == true || (exoPlayer?.playWhenReady == true && !userPaused)
        binding?.playerPlayPauseBtn?.setImageResource(
            if (isPlaying) R.drawable.ic_baseline_pause_24 else R.drawable.ic_baseline_play_arrow_24
        )
    }

    private fun reloadChannelLinks(clearCache: Boolean) {
        loadLinksJob?.cancel()
        releasePlayer()

        val ticket = ++loadGeneration
        links.clear()
        currentLinkIndex = 0
        hasStartedPlayingCurrentLink = false
        liveRecoveryAttempts = 0

        val activeGen = generator ?: return
        val entry = activeGen.currentEntry ?: return
        homeViewModel.setPlayingChannelUrl(entry.url)

        binding?.playerLoading?.isVisible = true
        binding?.playerChannelTitle?.text = "CH ${entry.number} · ${entry.name}"
        binding?.playerStreamSubtitle?.text = "${entry.groupName} · ${getString(R.string.loading)}"

        loadLinksJob = ioSafe {
            val found = mutableListOf<ExtractorLink>()
            activeGen.loadLinksForCurrent(clearCache = clearCache) { link ->
                synchronized(found) { found.add(link) }
            }
            val sorted = found.sortedByDescending { it.quality }
            main {
                if (!isAdded || binding == null || ticket != loadGeneration) return@main
                links.clear()
                links.addAll(sorted)
                if (links.isEmpty()) {
                    binding?.playerLoading?.isVisible = false
                    binding?.playerStreamSubtitle?.text = getString(R.string.no_links_found_toast)
                    showControls(autoHide = false)
                    showToast(R.string.no_links_found_toast, Toast.LENGTH_SHORT)
                } else {
                    currentLinkIndex = 0
                    playLinkAt(0)
                }
            }
        }
    }

    private fun playLinkAt(index: Int) {
        val ctx = context ?: return
        val link = links.getOrNull(index) ?: return

        hasStartedPlayingCurrentLink = false
        liveRecoveryAttempts = 0
        releasePlayer()

        binding?.playerLoading?.isVisible = true
        val qualStr = Qualities.getStringByInt(link.quality).ifBlank { link.type.name }
        val groupPrefix = generator?.currentEntry?.groupName?.takeIf { it.isNotBlank() }?.let { "$it · " }.orEmpty()
        val streamLabel = buildString {
            append(groupPrefix)
            append(link.name.ifBlank { qualStr })
            if (links.size > 1) {
                append(" · ")
                append("${index + 1}/${links.size}")
            }
        }
        binding?.playerStreamSubtitle?.text = streamLabel

        try {
            val headers = link.getAllHeaders().toMutableMap()
            val userAgent = headers.entries.firstOrNull { it.key.equals("user-agent", ignoreCase = true) }?.value
                ?: USER_AGENT
            headers.keys.removeAll { it.equals("user-agent", ignoreCase = true) }

            val okHttpFactory = OkHttpDataSource.Factory(app.baseClient)
                .setUserAgent(userAgent)
                .apply {
                    if (headers.isNotEmpty()) {
                        setDefaultRequestProperties(headers)
                    }
                }

            val mediaSourceFactory = DefaultMediaSourceFactory(okHttpFactory)
                .setLiveTargetOffsetMs(PREFERRED_LIVE_OFFSET)

            // Lean live-TV buffer config: low RAM, fast channel zapping, zero back-buffer
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    5_000,   // minBufferMs
                    15_000,  // maxBufferMs
                    1_500,   // bufferForPlaybackMs
                    3_000,   // bufferForPlaybackAfterRebufferMs
                )
                .setBackBuffer(0, false)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()

            val renderersFactory = DefaultRenderersFactory(ctx)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF)
                .setEnableDecoderFallback(true)

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build()

            // Let ExoPlayer own audio focus directly (avoids double-request focus loss pausing playback!)
            val player = ExoPlayer.Builder(ctx, renderersFactory)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(loadControl)
                .setLivePlaybackSpeedControl(
                    DefaultLivePlaybackSpeedControl.Builder()
                        .setFallbackMaxPlaybackSpeed(1.03f)
                        .setFallbackMinPlaybackSpeed(0.97f)
                        .build()
                )
                .setAudioAttributes(audioAttributes, true)
                .setHandleAudioBecomingNoisy(true)
                .build()

            val mimeType = when (link.type) {
                ExtractorLinkType.M3U8 -> MimeTypes.APPLICATION_M3U8
                ExtractorLinkType.DASH -> MimeTypes.APPLICATION_MPD
                else -> MimeTypes.VIDEO_MP4
            }

            val mediaItem = MediaItem.Builder()
                .setUri(link.url.toUri())
                .setMimeType(mimeType)
                .build()

            player.addListener(playerListener)
            LiveHelper.registerPlayer(player)
            binding?.exoPlayerView?.player = player
            exoPlayer = player

            player.playWhenReady = !userPaused
            player.setMediaItem(mediaItem)
            player.prepare()
            if (!userPaused) {
                player.play()
            }
            updatePlayPauseIcon()
        } catch (t: Throwable) {
            logError(t)
            if (currentLinkIndex + 1 < links.size) {
                currentLinkIndex++
                playLinkAt(currentLinkIndex)
            } else {
                binding?.playerLoading?.isVisible = false
                showToast(t.localizedMessage ?: getString(R.string.error_loading_links_toast))
            }
        }
    }

    private fun showSourcePickerDialog() {
        val ctx = context ?: return
        if (links.isEmpty()) {
            showToast(R.string.no_links_found_toast, Toast.LENGTH_SHORT)
            return
        }
        val labels = links.mapIndexed { idx, link ->
            val q = Qualities.getStringByInt(link.quality)
            val suffix = if (q.isNotBlank() && !link.name.contains(q, ignoreCase = true)) " ($q)" else ""
            "${idx + 1}. ${link.name.ifBlank { link.source }}$suffix"
        }.toTypedArray()

        AlertDialog.Builder(ctx)
            .setTitle(R.string.pick_source)
            .setSingleChoiceItems(labels, currentLinkIndex) { dialog, which ->
                dialog.dismiss()
                if (which != currentLinkIndex) {
                    currentLinkIndex = which
                    userPaused = false
                    playLinkAt(which)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .setDefaultFocus()
    }

    private fun releasePlayer() {
        exoPlayer?.let { player ->
            LiveHelper.unregisterPlayer(player)
            player.removeListener(playerListener)
            binding?.exoPlayerView?.player = null
            player.release()
        }
        exoPlayer = null
    }

    override fun onResume() {
        super.onResume()
        CommonActivity.keyEventListener = playerKeyListener
        if (!userPaused) {
            if (exoPlayer != null) {
                exoPlayer?.playWhenReady = true
                exoPlayer?.play()
            } else if (links.isNotEmpty()) {
                playLinkAt(currentLinkIndex)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (CommonActivity.keyEventListener === playerKeyListener) {
            CommonActivity.keyEventListener = null
        }
        exoPlayer?.pause()
    }

    override fun onStop() {
        super.onStop()
        releasePlayer()
    }

    private fun restorePhoneOrientation() {
        activity?.showSystemUI()
        if (isLayout(PHONE)) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    override fun onDestroyView() {
        uiHandler.removeCallbacks(hideControlsRunnable)
        uiHandler.removeCallbacks(hideZapToastRunnable)
        uiHandler.removeCallbacks(pendingZapRunnable)
        loadLinksJob?.cancel()
        if (CommonActivity.keyEventListener === playerKeyListener) {
            CommonActivity.keyEventListener = null
        }
        overlayAdapter = null
        releasePlayer()
        restorePhoneOrientation()
        super.onDestroyView()
    }
}
