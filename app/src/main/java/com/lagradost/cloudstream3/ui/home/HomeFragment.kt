package com.lagradost.cloudstream3.ui.home

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import com.lagradost.cloudstream3.utils.UIHelper.showSystemUI

class HomeFragment : Fragment() {
    private val homeViewModel: HomeViewModel by activityViewModels()
    private var groupAdapter: LiveGroupAdapter? = null
    private var channelAdapter: LiveChannelAdapter? = null
    private var isUpdatingSearchField = false
    private var lastPanelChannelUrl: String? = null
    private var hasAppliedInitialTvFocus = false
    private var views: GuideViews? = null
    private var isWideGuide: Boolean = false
    private val tvKeyListener: (Pair<KeyEvent?, Boolean>) -> Boolean = { (event, _) ->
        handleTvKeyEvent(event)
    }

    private class GuideViews(root: View) {
        val providerChip: View = root.findViewById(R.id.live_provider_chip)
        val providerName: TextView = root.findViewById(R.id.live_provider_name)
        val groupsRecycler: RecyclerView = root.findViewById(R.id.live_groups_recycler)
        val listTitle: TextView = root.findViewById(R.id.live_list_title)
        val channelCount: TextView = root.findViewById(R.id.live_channel_count)
        val searchInput: EditText = root.findViewById(R.id.live_search_input)
        val searchClear: ImageButton = root.findViewById(R.id.live_search_clear)
        val channelsRecycler: RecyclerView = root.findViewById(R.id.live_channels_recycler)
        val loading: ProgressBar = root.findViewById(R.id.live_loading)
        val emptyContainer: View = root.findViewById(R.id.live_empty_container)
        val emptyText: TextView = root.findViewById(R.id.live_empty_text)
        val emptyActionBtn: Button = root.findViewById(R.id.live_empty_action_btn)

        // Present only in fragment_home_tv.xml (Android TV & Tablets)
        val settingsBtn: View? = root.findViewById(R.id.live_settings_btn)
        val panelContainer: View? = root.findViewById(R.id.live_panel_container)
        val panelPreviewFrame: View? = root.findViewById(R.id.live_panel_preview_frame)
        val panelLogo: ImageView? = root.findViewById(R.id.live_panel_logo)
        val panelLogoFallback: ImageView? = root.findViewById(R.id.live_panel_logo_fallback)
        val panelNum: TextView? = root.findViewById(R.id.live_panel_num)
        val panelTitle: TextView? = root.findViewById(R.id.live_panel_title)
        val panelSubtitle: TextView? = root.findViewById(R.id.live_panel_subtitle)
        val panelPlot: TextView? = root.findViewById(R.id.live_panel_plot)
        val panelFavBtn: View? = root.findViewById(R.id.live_panel_fav_btn)
        val panelFavIcon: ImageView? = root.findViewById(R.id.live_panel_fav_icon)
        val panelFavText: TextView? = root.findViewById(R.id.live_panel_fav_text)
    }

    /**
     * Use the 3-column TV/tablet Live Guide ONLY on Android TV or tablets (sw >= 600dp).
     * Phones always use the portrait-safe Phone Guide even if exiting a landscape player.
     */
    private fun shouldUseWideGuide(): Boolean {
        val sw = resources.configuration.smallestScreenWidthDp
        return isLayout(TV or EMULATOR) || sw >= 600
    }

    private fun fixLayout(view: View) {
        val isLand = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        fixSystemBarsPadding(
            view,
            padBottom = isLayout(TV or EMULATOR) || isLand,
            padLeft = isLayout(TV or EMULATOR)
        )
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        isWideGuide = shouldUseWideGuide()
        val layoutRes = if (isWideGuide) R.layout.fragment_home_tv else R.layout.fragment_home
        return inflater.inflate(layoutRes, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        fixLayout(view)

        val v = GuideViews(view)
        views = v
        val wide = isWideGuide && v.panelContainer != null
        hasAppliedInitialTvFocus = false

        // Disable RecyclerView change animations so in-place payload updates NEVER replace
        // focused item views on Android TV.
        v.groupsRecycler.itemAnimator = null
        v.channelsRecycler.itemAnimator = null

        groupAdapter = LiveGroupAdapter(isChipMode = !wide) { idx ->
            homeViewModel.selectGroup(idx)
        }
        v.groupsRecycler.adapter = groupAdapter

        channelAdapter = LiveChannelAdapter(
            showFavouriteToggle = !wide,
            showGroupSubtitle = !wide,
            onChannelClick = { channel, index ->
                hideKeyboard()
                if (!wide) {
                    homeViewModel.selectChannel(index)
                    launchChannel(channel)
                } else {
                    val current = (homeViewModel.homeState.value as? HomeViewModel.HomeState.Ready)
                        ?.guide?.selectedChannelIndex
                    if (current == index || v.channelsRecycler.hasFocus()) {
                        launchChannel(channel)
                    } else {
                        homeViewModel.selectChannel(index)
                    }
                }
            },
            onChannelFocused = if (wide) {
                { _, index -> homeViewModel.selectChannel(index) }
            } else {
                null
            },
            onToggleFavourite = { channel ->
                homeViewModel.toggleFavourite(channel)
            }
        )
        v.channelsRecycler.adapter = channelAdapter

        v.providerChip.setOnClickListener {
            isUpdatingSearchField = true
            v.searchInput.setText("")
            isUpdatingSearchField = false
            v.searchInput.clearFocus()
            homeViewModel.setSearchQuery("")
            homeViewModel.loadHome(forceReload = true)
        }

        v.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (isUpdatingSearchField) return
                val text = s?.toString().orEmpty()
                v.searchClear.isVisible = text.isNotEmpty()
                homeViewModel.setSearchQuery(text)
            }
        })

        v.searchInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                hideKeyboard()
                focusChannelAt(0)
                true
            } else {
                false
            }
        }

        v.searchClear.setOnClickListener {
            v.searchInput.setText("")
            v.searchClear.isVisible = false
            homeViewModel.setSearchQuery("")
            if (wide) v.searchInput.requestFocus()
        }

        v.settingsBtn?.setOnClickListener {
            findNavController().navigate(R.id.navigation_settings)
        }

        v.panelPreviewFrame?.setOnClickListener {
            val ch = (homeViewModel.homeState.value as? HomeViewModel.HomeState.Ready)
                ?.guide?.selectedChannel ?: return@setOnClickListener
            launchChannel(ch)
        }

        v.panelFavBtn?.setOnClickListener {
            val ch = (homeViewModel.homeState.value as? HomeViewModel.HomeState.Ready)
                ?.guide?.selectedChannel ?: return@setOnClickListener
            homeViewModel.toggleFavourite(ch)
        }

        homeViewModel.homeState.observe(viewLifecycleOwner) { state ->
            renderHomeState(state)
        }

        homeViewModel.channelDetails.observe(viewLifecycleOwner) { details ->
            renderChannelDetails(details)
        }

        homeViewModel.loadHome(forceReload = false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        view?.let { fixLayout(it) }
    }

    override fun onResume() {
        super.onResume()
        if (isLayout(PHONE) && !isWideGuide) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            activity?.showSystemUI()
        }
        if (isWideGuide) {
            CommonActivity.keyEventListener = tvKeyListener
        }
        if (homeViewModel.homeState.value !is HomeViewModel.HomeState.Ready) {
            homeViewModel.loadHome(forceReload = false)
        }
    }

    override fun onPause() {
        super.onPause()
        if (CommonActivity.keyEventListener === tvKeyListener) {
            CommonActivity.keyEventListener = null
        }
    }

    /**
     * 100% deterministic Android TV / D-pad remote controller for the 3-column Live Guide.
     * Mirrors cloudstream-rs's `live_guide_focus.rs`:
     *   NavRail <-> Groups <-> Channels (Up from ch 0 -> Search -> Refresh) <-> Watch <-> Favourite
     */
    private fun handleTvKeyEvent(event: KeyEvent?): Boolean {
        if (!isWideGuide || event == null || event.action != KeyEvent.ACTION_DOWN) return false
        val v = views ?: return false
        val keyCode = event.keyCode

        // Only intercept navigation / action keys
        val isNavKey = keyCode == KeyEvent.KEYCODE_DPAD_UP ||
            keyCode == KeyEvent.KEYCODE_DPAD_DOWN ||
            keyCode == KeyEvent.KEYCODE_DPAD_LEFT ||
            keyCode == KeyEvent.KEYCODE_DPAD_RIGHT ||
            keyCode == KeyEvent.KEYCODE_DPAD_CENTER ||
            keyCode == KeyEvent.KEYCODE_ENTER ||
            keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER ||
            keyCode == KeyEvent.KEYCODE_F ||
            keyCode == KeyEvent.KEYCODE_SEARCH
        if (!isNavKey) return false

        val guide = (homeViewModel.homeState.value as? HomeViewModel.HomeState.Ready)?.guide
        val focused = activity?.currentFocus

        // Quick shortcuts
        if (keyCode == KeyEvent.KEYCODE_SEARCH) {
            v.searchInput.requestFocus()
            return true
        }
        if (keyCode == KeyEvent.KEYCODE_F && focused !== v.searchInput) {
            guide?.selectedChannel?.let { homeViewModel.toggleFavourite(it) }
            return true
        }

        // 1. Inside Navigation Rail (left sidebar: Home / Settings)
        val navRail = activity?.findViewById<View>(R.id.nav_rail_view)
        if (focused != null && navRail != null && isDescendantOf(focused, navRail)) {
            val homeTab = navRail.findViewById<View>(R.id.navigation_home)
            val settingsTab = navRail.findViewById<View>(R.id.navigation_settings)
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (guide != null && guide.groups.isNotEmpty()) {
                        focusGroupAt(guide.selectedGroupIndex)
                    } else if (v.emptyActionBtn.isVisible) {
                        v.emptyActionBtn.requestFocus()
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (focused === homeTab) settingsTab?.requestFocus()
                    true
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (focused === settingsTab) homeTab?.requestFocus()
                    true
                }

                KeyEvent.KEYCODE_DPAD_LEFT -> true // Stay in rail
                else -> false // Let ENTER/DPAD_CENTER activate the focused tab
            }
        }

        // 2. Empty / No-extensions CTA button
        if (focused === v.emptyActionBtn) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val groupCount = groupAdapter?.itemCount ?: 0
                    if (groupCount > 0) {
                        focusGroupAt(guide?.selectedGroupIndex ?: 0)
                    } else {
                        v.settingsBtn?.requestFocus() ?: focusNavRailHome()
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> false
            }
        }

        // 2b. Integrated Sidebar Footer: Settings Button
        if (focused != null && focused === v.settingsBtn) {
            val groupCount = groupAdapter?.itemCount ?: 0
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (groupCount > 0) {
                        val last = groupCount - 1
                        homeViewModel.selectGroup(last)
                        focusRecyclerPosition(v.groupsRecycler, last)
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val chCount = channelAdapter?.itemCount ?: 0
                    if (chCount > 0) {
                        focusChannelAt((guide?.selectedChannelIndex ?: 0).coerceIn(0, chCount - 1))
                    } else if (v.emptyActionBtn.isVisible) {
                        v.emptyActionBtn.requestFocus()
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    v.settingsBtn.performClick()
                    true
                }

                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT -> true
                else -> false
            }
        }

        // 3. Column 1: GROUPS list
        if (focused != null && isDescendantOf(focused, v.groupsRecycler)) {
            val itemView = v.groupsRecycler.findContainingItemView(focused)
            val pos = if (itemView != null) v.groupsRecycler.getChildAdapterPosition(itemView) else -1
            val count = groupAdapter?.itemCount ?: 0
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (pos in 0 until count - 1) {
                        val next = pos + 1
                        homeViewModel.selectGroup(next)
                        focusRecyclerPosition(v.groupsRecycler, next)
                    } else if (v.settingsBtn != null) {
                        v.settingsBtn.requestFocus()
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (pos > 0) {
                        val prev = pos - 1
                        homeViewModel.selectGroup(prev)
                        focusRecyclerPosition(v.groupsRecycler, prev)
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (navRail?.isVisible == true) {
                        focusNavRailHome()
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (pos in 0 until count) {
                        homeViewModel.selectGroup(pos)
                    }
                    val chCount = channelAdapter?.itemCount ?: 0
                    if (chCount > 0) {
                        val targetCh = (guide?.selectedChannelIndex ?: 0).coerceIn(0, chCount - 1)
                        focusChannelAt(targetCh)
                    } else if (v.emptyActionBtn.isVisible) {
                        v.emptyActionBtn.requestFocus()
                    }
                    true
                }

                else -> false
            }
        }

        // 4. Column 2: CHANNELS list
        if (focused != null && isDescendantOf(focused, v.channelsRecycler)) {
            val itemView = v.channelsRecycler.findContainingItemView(focused)
            val pos = if (itemView != null) v.channelsRecycler.getChildAdapterPosition(itemView) else -1
            val count = channelAdapter?.itemCount ?: 0
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (pos in 0 until count - 1) {
                        val next = pos + 1
                        homeViewModel.selectChannel(next)
                        focusRecyclerPosition(v.channelsRecycler, next)
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (pos > 0) {
                        val prev = pos - 1
                        homeViewModel.selectChannel(prev)
                        focusRecyclerPosition(v.channelsRecycler, prev)
                    } else {
                        v.searchInput.requestFocus()
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    focusGroupAt(guide?.selectedGroupIndex ?: 0)
                    true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (v.panelContainer?.isVisible == true && v.panelFavBtn != null) {
                        v.panelFavBtn.requestFocus()
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    val ch = guide?.visibleChannels?.getOrNull(pos) ?: guide?.selectedChannel
                    if (ch != null) {
                        homeViewModel.selectChannel(pos.coerceAtLeast(0))
                        launchChannel(ch)
                    }
                    true
                }

                else -> false
            }
        }

        // 5. Search EditText
        if (focused === v.searchInput) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    hideKeyboard()
                    val chCount = channelAdapter?.itemCount ?: 0
                    if (chCount > 0) {
                        focusChannelAt((guide?.selectedChannelIndex ?: 0).coerceIn(0, chCount - 1))
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    hideKeyboard()
                    v.providerChip.requestFocus()
                    true
                }

                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (v.searchInput.selectionStart <= 0) {
                        hideKeyboard()
                        focusGroupAt(guide?.selectedGroupIndex ?: 0)
                        true
                    } else {
                        false
                    }
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (v.searchInput.selectionEnd >= v.searchInput.length()) {
                        hideKeyboard()
                        if (v.searchClear.isVisible) {
                            v.searchClear.requestFocus()
                        } else if (v.panelContainer?.isVisible == true && v.panelFavBtn != null) {
                            v.panelFavBtn.requestFocus()
                        }
                        true
                    } else {
                        false
                    }
                }

                else -> false
            }
        }

        // 6. Search Clear button
        if (focused === v.searchClear) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    v.searchInput.requestFocus()
                    true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    v.panelFavBtn?.takeIf { v.panelContainer?.isVisible == true }?.requestFocus()
                    true
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    focusChannelAt(guide?.selectedChannelIndex ?: 0)
                    true
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    v.providerChip.requestFocus()
                    true
                }

                else -> false
            }
        }

        // 7. Top-Right Provider Refresh chip
        if (focused === v.providerChip) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    v.searchInput.requestFocus()
                    true
                }

                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    focusGroupAt(guide?.selectedGroupIndex ?: 0)
                    true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (v.panelContainer?.isVisible == true) {
                        (v.panelPreviewFrame ?: v.panelFavBtn)?.requestFocus()
                    }
                    true
                }

                KeyEvent.KEYCODE_DPAD_UP -> true
                else -> false
            }
        }

        // 8. Column 3: Info & Preview Panel (Preview Frame -> Favorite)
        if (focused != null && focused === v.panelPreviewFrame) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    focusChannelAt(guide?.selectedChannelIndex ?: 0)
                    true
                }

                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    v.panelFavBtn?.requestFocus()
                    true
                }

                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    v.panelPreviewFrame.performClick()
                    true
                }

                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> false
            }
        }

        if (focused != null && focused === v.panelFavBtn) {
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    focusChannelAt(guide?.selectedChannelIndex ?: 0)
                    true
                }

                KeyEvent.KEYCODE_DPAD_UP -> {
                    v.panelPreviewFrame?.requestFocus()
                    true
                }

                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_ENTER,
                KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    v.panelFavBtn.performClick()
                    true
                }

                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN -> true
                else -> false
            }
        }

        // 9. Fallback: if focus was nowhere (or lost), land predictably on the selected channel
        if (guide != null && guide.visibleChannels.isNotEmpty()) {
            focusChannelAt(guide.selectedChannelIndex)
            return true
        } else if (v.emptyActionBtn.isVisible) {
            v.emptyActionBtn.requestFocus()
            return true
        }
        return false
    }

    private fun isDescendantOf(child: View, parent: View): Boolean {
        var cur: View? = child
        while (cur != null) {
            if (cur === parent) return true
            cur = cur.parent as? View
        }
        return false
    }

    private fun focusNavRailHome() {
        val navRail = activity?.findViewById<View>(R.id.nav_rail_view) ?: return
        navRail.findViewById<View>(R.id.navigation_home)?.requestFocus() ?: navRail.requestFocus()
    }

    private fun focusGroupAt(index: Int) {
        val v = views ?: return
        val count = groupAdapter?.itemCount ?: 0
        if (count == 0) return
        val clamped = index.coerceIn(0, count - 1)
        focusRecyclerPosition(v.groupsRecycler, clamped)
    }

    private fun focusChannelAt(index: Int) {
        val v = views ?: return
        val count = channelAdapter?.itemCount ?: 0
        if (count == 0) return
        val clamped = index.coerceIn(0, count - 1)
        focusRecyclerPosition(v.channelsRecycler, clamped)
    }

    private fun focusRecyclerPosition(recycler: RecyclerView, position: Int) {
        val lm = recycler.layoutManager as? LinearLayoutManager
        val existing = recycler.findViewHolderForAdapterPosition(position)
        if (existing != null) {
            val top = existing.itemView.top
            val bottom = existing.itemView.bottom
            if (top < 0 || bottom > recycler.height) {
                recycler.scrollToPosition(position)
            }
            existing.itemView.requestFocus()
            return
        }

        if (lm != null) {
            val offset = (recycler.height / 3).coerceAtLeast(0)
            lm.scrollToPositionWithOffset(position, offset)
        } else {
            recycler.scrollToPosition(position)
        }
        recycler.post {
            recycler.findViewHolderForAdapterPosition(position)?.itemView?.requestFocus()
        }
    }

    private fun launchChannel(channel: LiveChannelEntry) {
        val state = (homeViewModel.homeState.value as? HomeViewModel.HomeState.Ready)?.guide
        val playlist = state?.visibleChannels.orEmpty().ifEmpty { listOf(channel) }
        val startIdx = playlist.indexOfFirst { it.url == channel.url }.coerceAtLeast(0)
        val cachedLoad = homeViewModel.getCachedLoadResponse(channel.url)
        homeViewModel.setPlayingChannelUrl(channel.url)
        (activity as? MainActivity)?.playLiveGuideChannel(
            channel = channel,
            playlist = playlist,
            startIndex = startIdx,
            listTitle = state?.listTitle ?: channel.groupName,
            cachedLoadResponse = cachedLoad,
        )
    }

    private fun renderHomeState(state: HomeViewModel.HomeState) {
        val v = views ?: return
        when (state) {
            HomeViewModel.HomeState.Loading -> {
                v.loading.isVisible = true
                v.channelsRecycler.isVisible = false
                v.emptyContainer.isVisible = false
                v.panelContainer?.isVisible = false
            }

            HomeViewModel.HomeState.NoExtensions -> {
                v.loading.isVisible = false
                v.channelsRecycler.isVisible = false
                v.panelContainer?.isVisible = false
                v.emptyContainer.isVisible = true
                v.emptyText.text =
                    "No extension installed yet.\nOpen Settings → Extensions to install Arabic Live TV."
                v.emptyActionBtn.isVisible = true
                v.emptyActionBtn.setText(R.string.extensions)
                v.emptyActionBtn.setOnClickListener {
                    findNavController().navigate(R.id.navigation_settings)
                }
                if (isWideGuide && !hasAppliedInitialTvFocus) {
                    hasAppliedInitialTvFocus = true
                    v.emptyActionBtn.post { v.emptyActionBtn.requestFocus() }
                }
            }

            is HomeViewModel.HomeState.Error -> {
                v.loading.isVisible = false
                v.channelsRecycler.isVisible = false
                v.panelContainer?.isVisible = false
                v.emptyContainer.isVisible = true
                v.emptyText.text = state.message.ifBlank { getString(R.string.error_loading_links_toast) }
                v.emptyActionBtn.isVisible = true
                v.emptyActionBtn.setText(R.string.reload_error)
                v.emptyActionBtn.setOnClickListener {
                    homeViewModel.loadHome(forceReload = true)
                }
                if (isWideGuide && !hasAppliedInitialTvFocus) {
                    hasAppliedInitialTvFocus = true
                    v.emptyActionBtn.post { v.emptyActionBtn.requestFocus() }
                }
            }

            is HomeViewModel.HomeState.Ready -> {
                val guide = state.guide
                v.loading.isVisible = false
                v.providerName.text = guide.apiName
                v.searchInput.hint = if (isWideGuide) {
                    "Search all channels of ${guide.apiName}"
                } else {
                    "Search all channels…"
                }

                if (v.searchInput.text?.toString().orEmpty() != guide.searchQuery) {
                    isUpdatingSearchField = true
                    v.searchInput.setText(guide.searchQuery)
                    v.searchInput.setSelection(guide.searchQuery.length)
                    isUpdatingSearchField = false
                }
                v.searchClear.isVisible = guide.searchQuery.isNotEmpty()

                val activeGroupIdx = if (guide.searchQuery.isNotBlank()) -1 else guide.selectedGroupIndex
                groupAdapter?.submit(guide.groups, activeGroupIdx)

                v.listTitle.text = guide.listTitle.ifBlank { "CHANNELS" }
                val totalCount = guide.visibleChannels.size
                v.channelCount.text = "$totalCount channel${if (totalCount == 1) "" else "s"}"

                if (guide.visibleChannels.isEmpty()) {
                    v.channelsRecycler.isVisible = false
                    v.emptyContainer.isVisible = true
                    v.emptyActionBtn.isVisible = false
                    v.emptyText.text = when {
                        guide.searchQuery.isNotBlank() -> "No channels match \"${guide.searchQuery}\"."
                        guide.groups.getOrNull(guide.selectedGroupIndex)?.isFavourites == true ->
                            "No favourite channels yet.\nPress Add to favourites on any channel to save it here."
                        else -> getString(R.string.no_data)
                    }
                    v.panelContainer?.isVisible = false
                } else {
                    v.emptyContainer.isVisible = false
                    v.channelsRecycler.isVisible = true
                    channelAdapter?.submit(
                        channels = guide.visibleChannels,
                        selected = if (isWideGuide) guide.selectedChannelIndex else -1,
                        playing = guide.playingUrl,
                        favourites = guide.favouriteUrls,
                    )
                    renderChannelPanel(guide)

                    // Give Android TV initial focus directly to the selected channel row (not Search EditText)
                    if (isWideGuide && !hasAppliedInitialTvFocus) {
                        hasAppliedInitialTvFocus = true
                        v.channelsRecycler.post {
                            focusChannelAt(guide.selectedChannelIndex)
                        }
                    }
                }
            }
        }
    }

    private fun renderChannelPanel(guide: LiveGuideUiState) {
        val v = views ?: return
        val panel = v.panelContainer ?: return
        val channel = guide.selectedChannel
        if (channel == null) {
            panel.isVisible = false
            return
        }
        panel.isVisible = true

        v.panelNum?.text = channel.number
        v.panelTitle?.text = channel.name
        v.panelSubtitle?.text = channel.groupName

        val isFav = guide.favouriteUrls.contains(channel.url)
        v.panelFavBtn?.isSelected = isFav
        v.panelFavText?.text = if (isFav) "Favorited" else "Favorite"
        v.panelFavIcon?.setImageResource(
            if (isFav) R.drawable.ic_baseline_star_24 else R.drawable.ic_baseline_star_border_24
        )
        context?.let { ctx ->
            val favColor = ContextCompat.getColor(
                ctx,
                if (isFav) R.color.obsidian_accent else R.color.obsidian_text_secondary
            )
            v.panelFavIcon?.setColorFilter(favColor)
            v.panelFavText?.setTextColor(favColor)
        }

        if (lastPanelChannelUrl != channel.url) {
            lastPanelChannelUrl = channel.url
            val logoView = v.panelLogo
            val fallback = v.panelLogoFallback
            if (logoView != null && fallback != null) {
                if (!channel.posterUrl.isNullOrBlank()) {
                    fallback.isVisible = false
                    logoView.isVisible = true
                    logoView.loadImage(channel.posterUrl, channel.posterHeaders) {
                        listener(
                            onError = { _, _ ->
                                logoView.isVisible = false
                                fallback.isVisible = true
                            },
                            onSuccess = { _, _ ->
                                fallback.isVisible = false
                                logoView.isVisible = true
                            }
                        )
                    }
                } else {
                    logoView.setImageDrawable(null)
                    logoView.isVisible = false
                    fallback.isVisible = true
                }
            }
        }

        renderChannelDetails(homeViewModel.channelDetails.value)
    }

    private fun renderChannelDetails(details: ChannelDetailsState?) {
        val plotView = views?.panelPlot ?: return
        val selectedUrl = (homeViewModel.homeState.value as? HomeViewModel.HomeState.Ready)
            ?.guide?.selectedChannel?.url ?: return
        if (details == null || details.url != selectedUrl) {
            plotView.text = "Loading channel details…"
            return
        }
        plotView.text = if (details.loading) "Loading channel details…" else details.plot
    }

    override fun onDestroyView() {
        if (CommonActivity.keyEventListener === tvKeyListener) {
            CommonActivity.keyEventListener = null
        }
        groupAdapter = null
        channelAdapter = null
        lastPanelChannelUrl = null
        views = null
        super.onDestroyView()
    }
}
