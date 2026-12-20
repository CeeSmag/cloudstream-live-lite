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
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLivePlaybackSpeedControl
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistTracker
import androidx.media3.exoplayer.source.BehindLiveWindowException
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.AdaptiveTrackSelection
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.ui.AspectRatioFrameLayout
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.NextRenderersFactory
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.databinding.FragmentPlayerBinding
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.network.buildStreamingClient
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.home.HomeViewModel
import com.lagradost.cloudstream3.ui.home.LiveChannelAdapter
import com.lagradost.cloudstream3.ui.home.LiveChannelEntry
import com.lagradost.cloudstream3.ui.home.LiveGroupAdapter
import com.lagradost.cloudstream3.ui.home.LiveGroupEntry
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
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
class GeneratorPlayer : BaseFragment<FragmentPlayerBinding>(
    BaseFragment.BindingCreator.Inflate(FragmentPlayerBinding::inflate)
) {
    companion object {
        private const val TAG = "LivePlayer"
        private const val CONTROLS_AUTO_HIDE_MS = 2_500L
        private const val ZAP_DEBOUNCE_MS = 250L
        private const val ZAP_TOAST_MS = 1_500L
        private const val BUFFERING_STALL_TIMEOUT_MS = 14_000L
        /** Before the first frame: a server that has not delivered anything by now is treated as offline. */
        private const val INITIAL_CONNECT_TIMEOUT_MS = 9_000L
        private const val MAX_LIVE_RECOVERIES = 4

        /** Stream URLs whose video this TV cannot decode (e.g. MPEG-2), tried last on later visits. */
        private val unsupportedVideoUrls = java.util.concurrent.ConcurrentHashMap<String, String>()

        private fun friendlyVideoCodec(mime: String?): String = when (mime) {
            MimeTypes.VIDEO_MPEG2 -> "MPEG-2"
            MimeTypes.VIDEO_H265 -> "HEVC (H.265)"
            MimeTypes.VIDEO_H264 -> "H.264"
            MimeTypes.VIDEO_VP9 -> "VP9"
            MimeTypes.VIDEO_AV1 -> "AV1"
            MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision"
            null -> "unknown"
            else -> mime.substringAfter('/').uppercase()
        }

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
    private var overlayGroupAdapter: LiveGroupAdapter? = null
    private var overlayGroups: List<LiveGroupEntry> = emptyList()
    private var overlayGroupIndex: Int = -1
    private var overlayChannels: List<LiveChannelEntry> = emptyList()

    private val links = mutableListOf<ExtractorLink>()
    private var currentLinkIndex = 0
    // Read by ExoPlayer's loader thread in the retry policy.
    @Volatile
    private var hasStartedPlayingCurrentLink = false
    /** Link indices already tried for the current channel. */
    private val triedLinks = mutableSetOf<Int>()
    /** Parallel reachability results by link index (main thread only). */
    private val probeResults = mutableMapOf<Int, StreamProbe.Result>()
    private var probeJob: Job? = null
    /** Links that play only audio because their video codec is unsupported here: index → codec name. */
    private val unsupportedVideoLinks = mutableMapOf<Int, String>()
    /** An audio-only link kept as a last resort when no other source works. */
    private var audioOnlyFallbackLink: Int? = null
    private var audioOnlyFallbackUsed = false
    private var liveRecoveryAttempts = 0
    private var stallRecoveryAttempts = 0
    private var currentResizeIdx = 0
    private var userPaused = false
    private var loadGeneration = 0
    private var overlayHighlightIndex = 0
    private var overlayGroupHighlightIndex = 0
    private var consumeNextConfirmUp = false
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
    private val bufferingWatchdogRunnable = Runnable {
        handleBufferingStall()
    }

    private fun handleBufferingStall() {
        val player = exoPlayer ?: return
        if (userPaused || player.playbackState != Player.STATE_BUFFERING) return

        Log.w(TAG, "Stream stalled in BUFFERING (started=$hasStartedPlayingCurrentLink, attempt #$stallRecoveryAttempts)")
        if (hasStartedPlayingCurrentLink && stallRecoveryAttempts < 2) {
            stallRecoveryAttempts++
            player.seekToDefaultPosition()
            player.playWhenReady = true
            player.prepare()
            player.play()
            scheduleBufferingWatchdog()
            return
        }

        if (nextLinkToTry() != null) {
            switchToNextLink()
        } else if (!hasStartedPlayingCurrentLink) {
            // Initial connect timed out / hung indefinitely — show clear offline feedback instead of spinning forever
            releasePlayer()
            showStreamError(
                title = "Channel Offline",
                message = "This channel's server is not responding (offline or unreachable)."
            )
        } else {
            stallRecoveryAttempts = 0
            player.seekToDefaultPosition()
            player.prepare()
            player.play()
        }
    }

    private fun describePlaybackError(error: PlaybackException): Pair<String, String> {
        val cause = error.cause
        val httpStatus = (cause as? HttpDataSource.InvalidResponseCodeException)?.responseCode
        return when {
            httpStatus == 401 || httpStatus == 403 ->
                "Stream Restricted" to "This stream is geo-blocked or restricted by the broadcaster (HTTP $httpStatus)."

            httpStatus == 404 || httpStatus == 410 ->
                "Stream Unavailable" to "This stream link is no longer available on the server (HTTP $httpStatus)."

            httpStatus != null && httpStatus >= 500 ->
                "Channel Server Error" to "The channel's streaming server returned an error (HTTP $httpStatus)."

            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                cause is java.net.SocketTimeoutException ->
                "Channel Offline" to "This channel's server timed out — it appears offline or unreachable."

            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                cause is java.net.ConnectException ||
                cause is java.net.UnknownHostException ->
                "Channel Offline" to "Could not connect to this channel's stream server (offline or blocked)."

            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
                error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
                error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ->
                "Stream Format Error" to "This channel's stream format could not be played on this device."

            else ->
                "Stream Unavailable" to "Unable to play this channel right now (${error.errorCodeName.lowercase().replace('_', ' ')})."
        }
    }

    private fun showStreamError(title: String, message: String) {
        if (tryAudioOnlyFallback()) return
        val b = binding ?: return
        cancelBufferingWatchdog()
        uiHandler.removeCallbacks(hideControlsRunnable)
        b.playerLoading.isVisible = false
        b.playerControlsOverlay.isVisible = false
        b.playerErrorTitle.text = title
        val entry = generator?.currentEntry
        b.playerErrorChannel.text = if (entry != null) "CH ${entry.number} · ${entry.name}" else ""
        b.playerErrorChannel.isVisible = entry != null
        b.playerErrorMessage.text = message
        val hasMultiple = (generator?.playlist?.size ?: 0) > 1
        b.playerErrorNextBtn.isVisible = hasMultiple
        b.playerErrorChannelsBtn.isVisible = generator?.playlist?.isNotEmpty() == true
        b.playerErrorOverlay.isVisible = true
        b.playerErrorRetryBtn.post { b.playerErrorRetryBtn.requestFocus() }
    }

    private fun hideStreamError() {
        binding?.playerErrorOverlay?.isVisible = false
    }

    private fun scheduleBufferingWatchdog() {
        uiHandler.removeCallbacks(bufferingWatchdogRunnable)
        if (!userPaused) {
            val delay = if (hasStartedPlayingCurrentLink) BUFFERING_STALL_TIMEOUT_MS else INITIAL_CONNECT_TIMEOUT_MS
            uiHandler.postDelayed(bufferingWatchdogRunnable, delay)
        }
    }

    private fun cancelBufferingWatchdog() {
        uiHandler.removeCallbacks(bufferingWatchdogRunnable)
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            val b = binding ?: return
            when (playbackState) {
                Player.STATE_BUFFERING -> {
                    b.playerLoading.isVisible = true
                    scheduleBufferingWatchdog()
                }

                Player.STATE_READY -> {
                    b.playerLoading.isVisible = false
                    hideStreamError()
                    cancelBufferingWatchdog()
                    hasStartedPlayingCurrentLink = true
                    liveRecoveryAttempts = 0
                    stallRecoveryAttempts = 0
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
                    cancelBufferingWatchdog()
                    updatePlayPauseIcon()
                }

                Player.STATE_IDLE -> {
                    cancelBufferingWatchdog()
                    updatePlayPauseIcon()
                }
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            // Video present but not selected = the TV has no decoder for it; ExoPlayer then plays
            // audio over a black screen without reporting any error.
            if (tracks.isEmpty || !tracks.containsType(C.TRACK_TYPE_VIDEO)) return
            if (tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) return
            val videoMime = tracks.groups
                .firstOrNull { it.type == C.TRACK_TYPE_VIDEO }
                ?.takeIf { it.length > 0 }
                ?.getTrackFormat(0)
                ?.sampleMimeType
            handleUnsupportedVideo(friendlyVideoCodec(videoMime))
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayPauseIcon()
            if (isPlaying) {
                cancelBufferingWatchdog()
                scheduleAutoHide()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            cancelBufferingWatchdog()
            Log.w(TAG, "Playback error on link #$currentLinkIndex: ${error.errorCodeName}", error)

            val cause = error.cause
            val isLiveRecoverable =
                error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
                    error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ||
                    cause is BehindLiveWindowException ||
                    cause is HlsPlaylistTracker.PlaylistStuckException

            // Only a stream that was already playing is re-prepared; a link that never started has
            // already had its quick retry in the load policy, so move straight to the next mirror.
            if (isLiveRecoverable && hasStartedPlayingCurrentLink && liveRecoveryAttempts < MAX_LIVE_RECOVERIES) {
                liveRecoveryAttempts++
                exoPlayer?.let { p ->
                    p.seekToDefaultPosition()
                    p.playWhenReady = !userPaused
                    p.prepare()
                    if (!userPaused) p.play()
                }
                return
            }

            if (nextLinkToTry() != null) {
                switchToNextLink()
                return
            }

            releasePlayer()
            val (errTitle, errMsg) = describeAllLinksFailed() ?: describePlaybackError(error)
            showStreamError(errTitle, errMsg)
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
        binding.playerRoot.isFocusable = false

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

        binding.playerErrorRetryBtn.setOnClickListener {
            hideStreamError()
            userPaused = false
            reloadChannelLinks(clearCache = true)
        }

        binding.playerErrorNextBtn.setOnClickListener {
            hideStreamError()
            zapChannel(+1)
        }

        binding.playerErrorChannelsBtn.setOnClickListener {
            hideStreamError()
            setChannelOverlayVisible(true)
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

        overlayGroupAdapter = LiveGroupAdapter(isChipMode = false) { idx ->
            selectOverlayGroup(idx)
            if (overlayChannels.isNotEmpty()) {
                setOverlayCategoriesVisible(false)
            }
        }
        binding.playerOverlayGroupsRecycler.itemAnimator = null
        binding.playerOverlayGroupsRecycler.adapter = overlayGroupAdapter

        binding.playerOverlayCategoriesBtn.setOnClickListener {
            setOverlayCategoriesVisible(!binding.playerOverlayCategoriesPane.isVisible)
        }

        overlayAdapter = LiveChannelAdapter(
            showFavouriteToggle = false,
            showGroupSubtitle = false,
            onChannelClick = { _, index ->
                selectChannelFromOverlay(index)
            }
        )
        binding.playerOverlayRecycler.itemAnimator = null
        binding.playerOverlayRecycler.adapter = overlayAdapter
        syncOverlayToCurrentChannel()
    }

    private fun syncOverlayToCurrentChannel() {
        val gen = generator ?: return
        val b = binding ?: return
        val guide = (homeViewModel.homeState.value as? HomeViewModel.HomeState.Ready)?.guide
        overlayGroups = guide?.groups.orEmpty()

        val matchedByTitle = overlayGroups.indexOfFirst { it.name == gen.listTitle }
        val title: String
        if (matchedByTitle >= 0) {
            overlayGroupIndex = matchedByTitle
            overlayChannels = overlayGroups[matchedByTitle].channels
            title = overlayGroups[matchedByTitle].name
        } else {
            val playingUrl = gen.currentEntry?.url
            overlayGroupIndex = overlayGroups.indexOfFirst { !it.isFavourites && it.channels.any { ch -> ch.url == playingUrl } }
                .takeIf { it >= 0 }
                ?: guide?.selectedGroupIndex?.takeIf { it in overlayGroups.indices }
                ?: if (overlayGroups.isNotEmpty()) 0 else -1
            overlayChannels = gen.playlist
            title = gen.listTitle
        }
        overlayGroupHighlightIndex = overlayGroupIndex.coerceAtLeast(0)

        val hasCategories = overlayGroups.isNotEmpty()
        b.playerOverlayCategoriesBtn.isVisible = hasCategories
        b.playerOverlayCategoriesBtn.rotation = 0f
        b.playerOverlayHint.text = if (hasCategories) {
            "← · Categories   ·   OK · Watch   ·   Back · Close"
        } else {
            "OK · Watch   ·   ← / Back · Close"
        }
        b.playerOverlayTitle.text = if (title.isNotBlank()) "CHANNELS · $title" else "CHANNELS"
        refreshOverlayLists()
    }

    private fun refreshOverlayLists() {
        val playingUrl = generator?.currentEntry?.url
        val guideFavs = (homeViewModel.homeState.value as? HomeViewModel.HomeState.Ready)?.guide?.favouriteUrls.orEmpty()
        val playingIdx = if (playingUrl != null) {
            overlayChannels.indexOfFirst { it.url == playingUrl }
        } else {
            -1
        }
        overlayGroupAdapter?.submit(
            groups = overlayGroups,
            selected = overlayGroupIndex,
        )
        overlayAdapter?.submit(
            channels = overlayChannels,
            selected = playingIdx,
            playing = playingUrl,
            favourites = guideFavs,
        )
        binding?.playerOverlayEmpty?.isVisible = overlayChannels.isEmpty()
        binding?.playerOverlayRecycler?.isVisible = overlayChannels.isNotEmpty()
    }

    private fun findPlayingIndexInOverlay(): Int {
        val playingUrl = generator?.currentEntry?.url
        val idx = if (playingUrl != null) overlayChannels.indexOfFirst { it.url == playingUrl } else -1
        return if (idx >= 0) idx else 0
    }

    private fun selectOverlayGroup(index: Int) {
        val group = overlayGroups.getOrNull(index) ?: return
        overlayGroupIndex = index
        overlayGroupHighlightIndex = index
        overlayChannels = group.channels
        binding?.playerOverlayTitle?.text = "CHANNELS · ${group.name}"
        refreshOverlayLists()
        val targetChannelIdx = findPlayingIndexInOverlay()
        overlayHighlightIndex = targetChannelIdx
        if (overlayChannels.isNotEmpty()) {
            binding?.playerOverlayRecycler?.scrollToPosition(targetChannelIdx)
        }
    }

    private fun setOverlayCategoriesVisible(visible: Boolean) {
        val b = binding ?: return
        if (visible && overlayGroups.isEmpty()) return
        b.playerOverlayCategoriesPane.isVisible = visible
        b.playerOverlayCategoriesBtn.rotation = if (visible) 180f else 0f
        if (visible) {
            val targetGroup = overlayGroupIndex.coerceIn(0, overlayGroups.lastIndex)
            overlayGroupHighlightIndex = targetGroup
            overlayGroupAdapter?.submit(overlayGroups, overlayGroupIndex)
            b.playerOverlayGroupsRecycler.scrollToPosition(targetGroup)
            b.playerOverlayGroupsRecycler.post { focusOverlayGroupPosition(targetGroup) }
        } else {
            b.playerOverlayGroupsRecycler.clearFocus()
            val targetChannel = findPlayingIndexInOverlay()
            overlayHighlightIndex = targetChannel
            if (overlayChannels.isNotEmpty()) {
                b.playerOverlayRecycler.scrollToPosition(targetChannel)
                b.playerOverlayRecycler.post { focusOverlayPosition(targetChannel) }
            }
        }
    }

    private fun selectChannelFromOverlay(index: Int) {
        val gen = generator ?: return
        val channel = overlayChannels.getOrNull(index) ?: return
        if (overlayChannels != gen.playlist) {
            val newTitle = overlayGroups.getOrNull(overlayGroupIndex)?.name ?: channel.groupName
            gen.replacePlaylist(overlayChannels, newTitle, index)
            val hasMultiple = gen.playlist.size > 1
            binding?.playerPrevChBtn?.isVisible = hasMultiple
            binding?.playerNextChBtn?.isVisible = hasMultiple
            if (overlayGroupIndex in overlayGroups.indices) {
                homeViewModel.selectGroup(overlayGroupIndex, initialChannelIndex = index)
            }
        }
        switchToChannelIndex(index, immediate = true)
        setChannelOverlayVisible(false)
    }

    private fun focusOverlayGroupPosition(pos: Int) {
        val b = binding ?: return
        val count = overlayGroupAdapter?.itemCount ?: 0
        if (count == 0) return
        val clamped = pos.coerceIn(0, count - 1)
        overlayGroupHighlightIndex = clamped
        val existing = b.playerOverlayGroupsRecycler.findViewHolderForAdapterPosition(clamped)
        if (existing != null) {
            if (existing.itemView.top < 0 || existing.itemView.bottom > b.playerOverlayGroupsRecycler.height) {
                b.playerOverlayGroupsRecycler.scrollToPosition(clamped)
            }
            existing.itemView.requestFocus()
            return
        }
        b.playerOverlayGroupsRecycler.scrollToPosition(clamped)
        b.playerOverlayGroupsRecycler.post {
            b.playerOverlayGroupsRecycler.findViewHolderForAdapterPosition(clamped)?.itemView?.requestFocus()
                ?: b.playerOverlayGroupsRecycler.postDelayed({
                    b.playerOverlayGroupsRecycler.findViewHolderForAdapterPosition(clamped)?.itemView?.requestFocus()
                }, 60)
        }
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
        b.playerOverlayCategoriesPane.isVisible = false
        b.playerOverlayCategoriesBtn.rotation = 0f
        b.playerChannelOverlay.isVisible = visible
        b.playerChannelsBtn.isSelected = visible
        uiHandler.removeCallbacks(hideControlsRunnable)
        b.playerControlsOverlay.isVisible = false
        if (visible) {
            syncOverlayToCurrentChannel()
            val targetIdx = findPlayingIndexInOverlay()
            overlayHighlightIndex = targetIdx
            if (overlayChannels.isNotEmpty()) {
                b.playerOverlayRecycler.scrollToPosition(targetIdx)
                b.playerOverlayRecycler.post { focusOverlayPosition(targetIdx) }
            }
        } else {
            b.playerOverlayGroupsRecycler.clearFocus()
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
        hideStreamError()
        homeViewModel.setPlayingChannelUrl(entry.url)
        updateHeaderForCurrentChannel()
        refreshOverlayLists()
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
        if (event == null) return false
        if (event.action == KeyEvent.ACTION_UP) {
            if (consumeNextConfirmUp && (
                    event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
                    event.keyCode == KeyEvent.KEYCODE_ENTER ||
                    event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                )
            ) {
                consumeNextConfirmUp = false
                return true
            }
            return false
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val b = binding ?: return false
        val channelOverlayOpen = b.playerChannelOverlay.isVisible
        val controlsVisible = b.playerControlsOverlay.isVisible
        val errorVisible = b.playerErrorOverlay.isVisible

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
                if (errorVisible) {
                    return false // Let focused Retry / Next Channel / Channels button handle OK
                }
                if (channelOverlayOpen) {
                    if (b.playerOverlayCategoriesPane.isVisible) {
                        val focused = activity?.currentFocus
                        val groupItem = focused?.let { b.playerOverlayGroupsRecycler.findContainingItemView(it) }
                        val pos = if (groupItem != null) {
                            b.playerOverlayGroupsRecycler.getChildAdapterPosition(groupItem)
                        } else {
                            overlayGroupHighlightIndex
                        }
                        if (pos in overlayGroups.indices) {
                            selectOverlayGroup(pos)
                            if (overlayChannels.isNotEmpty()) {
                                setOverlayCategoriesVisible(false)
                            }
                        }
                        consumeNextConfirmUp = true
                        return true
                    }
                    val focused = activity?.currentFocus
                    val itemView = focused?.let { b.playerOverlayRecycler.findContainingItemView(it) }
                    val pos = if (itemView != null) {
                        b.playerOverlayRecycler.getChildAdapterPosition(itemView)
                    } else {
                        overlayHighlightIndex
                    }
                    if (pos in overlayChannels.indices) {
                        selectChannelFromOverlay(pos)
                    }
                    consumeNextConfirmUp = true
                    return true
                }
                if (!controlsVisible) {
                    // Classic Live TV / IPTV: OK opens the Channel List drawer
                    setChannelOverlayVisible(true)
                    consumeNextConfirmUp = true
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
                if (errorVisible) {
                    return when (event.keyCode) {
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            hideStreamError()
                            zapChannel(+1)
                            true
                        }

                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            hideStreamError()
                            zapChannel(-1)
                            true
                        }

                        else -> false // LEFT / RIGHT move between Retry, Next Channel, Channels
                    }
                }
                if (channelOverlayOpen) {
                    if (b.playerOverlayCategoriesPane.isVisible) {
                        val focused = activity?.currentFocus
                        val groupItem = focused?.let { b.playerOverlayGroupsRecycler.findContainingItemView(it) }
                        val pos = if (groupItem != null) {
                            b.playerOverlayGroupsRecycler.getChildAdapterPosition(groupItem)
                        } else {
                            overlayGroupHighlightIndex
                        }
                        val count = overlayGroupAdapter?.itemCount ?: 0
                        return when (event.keyCode) {
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                if (count > 0) {
                                    val next = (pos + 1).coerceAtMost(count - 1)
                                    selectOverlayGroup(next)
                                    focusOverlayGroupPosition(next)
                                }
                                true
                            }

                            KeyEvent.KEYCODE_DPAD_UP -> {
                                if (count > 0) {
                                    val next = (pos - 1).coerceAtLeast(0)
                                    selectOverlayGroup(next)
                                    focusOverlayGroupPosition(next)
                                }
                                true
                            }

                            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                if (pos in overlayGroups.indices && pos != overlayGroupIndex) {
                                    selectOverlayGroup(pos)
                                }
                                if (overlayChannels.isNotEmpty()) {
                                    setOverlayCategoriesVisible(false)
                                }
                                true
                            }

                            KeyEvent.KEYCODE_DPAD_LEFT -> {
                                setChannelOverlayVisible(false)
                                true
                            }

                            else -> true
                        }
                    }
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
                            if (overlayGroups.isNotEmpty()) {
                                setOverlayCategoriesVisible(true)
                            } else {
                                setChannelOverlayVisible(false)
                            }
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
        stallRecoveryAttempts = 0
        triedLinks.clear()
        probeResults.clear()
        probeJob?.cancel()
        unsupportedVideoLinks.clear()
        audioOnlyFallbackLink = null
        audioOnlyFallbackUsed = false

        val activeGen = generator ?: return
        val entry = activeGen.currentEntry ?: return
        homeViewModel.setPlayingChannelUrl(entry.url)

        hideStreamError()
        binding?.playerLoading?.isVisible = true
        binding?.playerChannelTitle?.text = "CH ${entry.number} · ${entry.name}"
        binding?.playerStreamSubtitle?.text = "${entry.groupName} · ${getString(R.string.loading)}"

        loadLinksJob = ioSafe {
            val found = mutableListOf<ExtractorLink>()
            activeGen.loadLinksForCurrent(clearCache = clearCache) { link ->
                synchronized(found) { found.add(link) }
            }
            val sorted = found.sortedByDescending { it.quality }
                .sortedBy { unsupportedVideoUrls.containsKey(it.url) }
            main {
                if (!isAdded || binding == null || ticket != loadGeneration) return@main
                links.clear()
                links.addAll(sorted)
                if (links.isEmpty()) {
                    binding?.playerStreamSubtitle?.text = getString(R.string.no_links_found_toast)
                    showStreamError(
                        title = "No Streams Found",
                        message = "No working stream links were found for this channel."
                    )
                } else {
                    currentLinkIndex = 0
                    playLinkAt(0)
                    startProbes(ticket)
                }
            }
        }
    }

    private fun playLinkAt(index: Int) {
        val ctx = context ?: return
        val link = links.getOrNull(index) ?: return

        hasStartedPlayingCurrentLink = false
        liveRecoveryAttempts = 0
        stallRecoveryAttempts = 0
        currentLinkIndex = index
        triedLinks += index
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

            // Dedicated streaming OkHttpClient: zero disk-cache thrashing + warm keep-alive sockets
            val okHttpFactory = OkHttpDataSource.Factory(buildStreamingClient(ctx))
                .setUserAgent(userAgent)
                .apply {
                    if (headers.isNotEmpty()) {
                        setDefaultRequestProperties(headers)
                    }
                }

            // Tolerant retries once a stream plays (jittery public IPTV chunks), but before the first
            // frame only one quick retry, and none at all for answers that never change (403, 404…).
            val loadErrorPolicy = object : DefaultLoadErrorHandlingPolicy(5) {
                override fun getMinimumLoadableRetryCount(dataType: Int): Int =
                    if (hasStartedPlayingCurrentLink) 5 else 1

                override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                    if (isDefinitiveLoadError(loadErrorInfo.exception)) return C.TIME_UNSET
                    if (!hasStartedPlayingCurrentLink) {
                        return if (loadErrorInfo.errorCount <= 1) 400L else C.TIME_UNSET
                    }
                    return when (loadErrorInfo.errorCount) {
                        1 -> 500L
                        2 -> 1_000L
                        3 -> 2_000L
                        4 -> 3_000L
                        5 -> 4_000L
                        else -> C.TIME_UNSET
                    }
                }
            }

            val mediaSourceFactory = DefaultMediaSourceFactory(okHttpFactory)
                .setLoadErrorHandlingPolicy(loadErrorPolicy)
                .setLiveTargetOffsetMs(PREFERRED_LIVE_OFFSET)

            // Smooth IPTV live buffer: fast 2s start, 15s-45s cushion, 6s post-rebuffer stabilization, zero back-buffer
            val loadControl = DefaultLoadControl.Builder()
                .setBufferDurationsMs(
                    15_000,  // minBufferMs
                    45_000,  // maxBufferMs
                    2_000,   // bufferForPlaybackMs (fast channel zap)
                    6_000,   // bufferForPlaybackAfterRebufferMs (stops micro-stutter loops)
                )
                .setBackBuffer(0, false)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build()

            // Adaptive bitrate selection: steps down smoothly on bandwidth dips instead of freezing
            val trackSelector = DefaultTrackSelector(
                ctx,
                AdaptiveTrackSelection.Factory(
                    /* minDurationForQualityIncreaseMs = */ 10_000,
                    /* maxDurationForQualityDecreaseMs = */ 25_000,
                    /* minDurationToRetainAfterDiscardMs = */ 25_000,
                    /* bandwidthFraction = */ 0.70f,
                )
            ).apply {
                setParameters(
                    buildUponParameters()
                        .setExceedVideoConstraintsIfNecessary(true)
                        .setExceedRendererCapabilitiesIfNecessary(false)
                )
            }

            // Hardware decoders first; NextLib's FFmpeg decoders only take formats the TV cannot
            // decode itself (e.g. MPEG-2 video, which many Android TVs lack).
            val renderersFactory = NextRenderersFactory(ctx)
                .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
                .setEnableDecoderFallback(true)

            val audioAttributes = AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                .build()

            // ExoPlayer owns audio focus directly + WAKE_MODE_NETWORK keeps Android TV Wi-Fi at full performance
            val player = ExoPlayer.Builder(ctx, renderersFactory)
                .setTrackSelector(trackSelector)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(loadControl)
                .setLivePlaybackSpeedControl(
                    DefaultLivePlaybackSpeedControl.Builder()
                        .setFallbackMaxPlaybackSpeed(1.01f)
                        .setFallbackMinPlaybackSpeed(0.98f)
                        .setMaxLiveOffsetErrorMsForUnitSpeed(2_000L)
                        .setTargetLiveOffsetIncrementOnRebufferMs(3_000L)
                        .build()
                )
                .setAudioAttributes(audioAttributes, true)
                .setHandleAudioBecomingNoisy(true)
                .setWakeMode(C.WAKE_MODE_NETWORK)
                .build()

            val mimeType = when (link.type) {
                ExtractorLinkType.M3U8 -> MimeTypes.APPLICATION_M3U8
                ExtractorLinkType.DASH -> MimeTypes.APPLICATION_MPD
                else -> MimeTypes.VIDEO_MP4
            }

            val mediaItem = MediaItem.Builder()
                .setUri(link.url.toUri())
                .setMimeType(mimeType)
                .setLiveConfiguration(
                    MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(PREFERRED_LIVE_OFFSET)
                        .setMinOffsetMs(10_000L)
                        .setMaxOffsetMs(35_000L)
                        .setMinPlaybackSpeed(0.98f)
                        .setMaxPlaybackSpeed(1.01f)
                        .build()
                )
                .build()

            player.addListener(playerListener)
            LiveHelper.registerPlayer(player)
            binding?.exoPlayerView?.player = player
            exoPlayer = player

            player.playWhenReady = !userPaused
            if (link.type == ExtractorLinkType.M3U8) {
                val hlsSource = HlsMediaSource.Factory(okHttpFactory)
                    .setAllowChunklessPreparation(true)
                    .setLoadErrorHandlingPolicy(loadErrorPolicy)
                    .createMediaSource(mediaItem)
                player.setMediaSource(hlsSource)
            } else {
                player.setMediaItem(mediaItem)
            }
            player.prepare()
            if (!userPaused) {
                player.play()
            }
            updatePlayPauseIcon()
            scheduleBufferingWatchdog()
        } catch (t: Throwable) {
            logError(t)
            if (nextLinkToTry() != null) {
                switchToNextLink()
            } else {
                showStreamError(
                    title = "Stream Unavailable",
                    message = t.localizedMessage ?: getString(R.string.error_loading_links_toast)
                )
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
            val status = unsupportedVideoLinks[idx]?.let { "  ✗ audio only ($it video not supported)" }
                ?: probeResults[idx]?.let { "  ${it.label}" } ?: ""
            "${idx + 1}. ${link.name.ifBlank { link.source }}$suffix$status"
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

    private fun isDefinitiveLoadError(e: Throwable): Boolean {
        val chain = generateSequence(e) { it.cause }.take(8).toList()
        val code = chain.firstNotNullOfOrNull { (it as? HttpDataSource.InvalidResponseCodeException)?.responseCode }
        if (code != null && code in setOf(401, 403, 404, 410, 451)) return true
        return chain.any { it is java.net.UnknownHostException }
    }

    /** Next mirror: untried, not known dead; ones the probe confirmed first, slow ones last. */
    private fun nextLinkToTry(): Int? {
        val candidates = links.indices.filter { it !in triedLinks && probeResults[it]?.isDead != true }
        return candidates.firstOrNull { probeResults[it]?.ok == true }
            ?: candidates.firstOrNull { probeResults[it] == null }
            ?: candidates.firstOrNull()
    }

    private fun switchToNextLink() {
        val next = nextLinkToTry() ?: return
        showZapToast("Switching to backup stream (${next + 1}/${links.size})…")
        playLinkAt(next)
    }

    /** Checks every mirror at once so dead ones are skipped and an all-dead channel fails in seconds. */
    private fun startProbes(ticket: Int) {
        val ctx = context ?: return
        probeJob?.cancel()
        val snapshot = links.toList()
        if (snapshot.isEmpty()) return
        val client = StreamProbe.buildClient(buildStreamingClient(ctx))
        probeJob = ioSafe {
            snapshot.forEachIndexed { index, link ->
                launch {
                    val userAgent = link.getAllHeaders().entries
                        .firstOrNull { it.key.equals("user-agent", ignoreCase = true) }?.value ?: USER_AGENT
                    val result = StreamProbe.probe(client, link, userAgent)
                    main {
                        if (ticket != loadGeneration || !isAdded) return@main
                        onProbeResult(index, result)
                    }
                }
            }
        }
    }

    private fun onProbeResult(index: Int, result: StreamProbe.Result) {
        probeResults[index] = result
        Log.i(TAG, "Probe link #$index: ${result.kind} ${result.httpCode ?: ""}")
        if (hasStartedPlayingCurrentLink || binding?.playerErrorOverlay?.isVisible == true) return

        if (links.indices.all { probeResults[it]?.isDead == true }) {
            releasePlayer()
            describeAllLinksFailed()?.let { (title, message) -> showStreamError(title, message) }
            return
        }
        if (index == currentLinkIndex && result.isDead && nextLinkToTry() != null) {
            switchToNextLink()
        }
    }

    private fun handleUnsupportedVideo(codec: String) {
        val index = currentLinkIndex
        if (unsupportedVideoLinks.containsKey(index)) return
        val link = links.getOrNull(index) ?: return
        Log.w(TAG, "Link #$index has unsupported $codec video; audio only")
        unsupportedVideoLinks[index] = codec
        unsupportedVideoUrls[link.url] = codec

        if (nextLinkToTry() != null) {
            if (!audioOnlyFallbackUsed && audioOnlyFallbackLink == null) audioOnlyFallbackLink = index
            showZapToast("This TV can't play $codec video — switching source…")
            switchToNextLink()
        } else {
            showAudioOnlyNotice(codec)
        }
    }

    /** Called before an error card: rather than nothing, play the source that at least has sound. */
    private fun tryAudioOnlyFallback(): Boolean {
        val index = audioOnlyFallbackLink ?: return false
        if (audioOnlyFallbackUsed || links.getOrNull(index) == null) return false
        audioOnlyFallbackUsed = true
        audioOnlyFallbackLink = null
        playLinkAt(index)
        unsupportedVideoLinks[index]?.let { showAudioOnlyNotice(it) }
        return true
    }

    private fun showAudioOnlyNotice(codec: String) {
        binding?.playerStreamSubtitle?.text = buildString {
            append(binding?.playerStreamSubtitle?.text ?: "")
            append(" · audio only")
        }
        showToast(
            "Audio only: this TV can't decode this channel's $codec video, and no other source works.",
            Toast.LENGTH_LONG
        )
    }

    /** One clear message when every mirror is known dead, based on the most common reason. */
    private fun describeAllLinksFailed(): Pair<String, String>? {
        if (links.isEmpty() || !links.indices.all { probeResults[it]?.isDead == true }) return null
        val results = links.indices.mapNotNull { probeResults[it] }
        val kind = results.groupingBy { it.kind }.eachCount().maxByOrNull { it.value }?.key ?: return null
        val code = results.firstOrNull { it.kind == kind }?.httpCode
        val streams = if (links.size == 1) "This channel's stream is" else "All ${links.size} streams for this channel are"
        return when (kind) {
            StreamProbe.Kind.RESTRICTED -> "Stream Restricted" to
                    "$streams geo-blocked or restricted by the broadcaster${code?.let { " (HTTP $it)" } ?: ""}."

            StreamProbe.Kind.GONE -> "Stream Unavailable" to
                    "$streams no longer available on the server${code?.let { " (HTTP $it)" } ?: ""}."

            StreamProbe.Kind.SERVER_ERROR -> "Channel Server Error" to
                    "The channel's streaming server returned an error${code?.let { " (HTTP $it)" } ?: ""}."

            StreamProbe.Kind.BAD_RESPONSE -> "Stream Unavailable" to
                    "The server sent a web page instead of video (link moved or blocked)."

            else -> "Channel Offline" to "Could not connect to this channel's stream server (offline or blocked)."
        }
    }

    private fun releasePlayer() {
        cancelBufferingWatchdog()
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
        cancelBufferingWatchdog()
        loadLinksJob?.cancel()
        probeJob?.cancel()
        if (CommonActivity.keyEventListener === playerKeyListener) {
            CommonActivity.keyEventListener = null
        }
        overlayAdapter = null
        overlayGroupAdapter = null
        releasePlayer()
        restorePhoneOrientation()
        super.onDestroyView()
    }
}
