package com.lagradost.cloudstream3.ui.home

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage

private const val PAYLOAD_STATE = "state"

/**
 * Group selector adapter: renders either horizontal pill chips (Phone portrait)
 * or vertical sidebar rows with channel counts (Android TV / Tablet landscape).
 *
 * Uses stable IDs and in-place payload updates so changing selection NEVER detaches
 * or steals Android TV D-pad focus.
 */
class LiveGroupAdapter(
    private val isChipMode: Boolean,
    private val onGroupSelected: (Int) -> Unit,
) : RecyclerView.Adapter<LiveGroupAdapter.GroupViewHolder>() {

    private var items: List<LiveGroupEntry> = emptyList()
    private var selectedIndex: Int = -1

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].name.hashCode().toLong()

    fun submit(groups: List<LiveGroupEntry>, selected: Int) {
        val oldSelected = selectedIndex
        val sameStructure = items.size == groups.size &&
            items.indices.all { i ->
                items[i].name == groups[i].name && items[i].channels.size == groups[i].channels.size
            }
        items = groups
        selectedIndex = selected

        if (!sameStructure) {
            notifyDataSetChanged()
            return
        }
        if (oldSelected != selected) {
            if (oldSelected in items.indices) notifyItemChanged(oldSelected, PAYLOAD_STATE)
            if (selected in items.indices) notifyItemChanged(selected, PAYLOAD_STATE)
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GroupViewHolder {
        val layoutRes = if (isChipMode) R.layout.item_live_group_chip else R.layout.item_live_group_row
        val view = LayoutInflater.from(parent.context).inflate(layoutRes, parent, false)
        return GroupViewHolder(view, isChipMode)
    }

    override fun onBindViewHolder(
        holder: GroupViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.isNotEmpty()) {
            holder.bindState(items[position], position == selectedIndex)
            return
        }
        onBindViewHolder(holder, position)
    }

    override fun onBindViewHolder(holder: GroupViewHolder, position: Int) {
        val group = items[position]
        holder.bindState(group, position == selectedIndex)

        holder.itemView.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) onGroupSelected(pos)
        }
    }

    class GroupViewHolder(view: View, private val isChipMode: Boolean) : RecyclerView.ViewHolder(view) {
        private val titleView: TextView = if (isChipMode) {
            view.findViewById(R.id.group_chip_title)
        } else {
            view.findViewById(R.id.group_title)
        }
        private val countView: TextView? = if (isChipMode) null else view.findViewById(R.id.group_count)

        fun bindState(group: LiveGroupEntry, selected: Boolean) {
            val ctx = itemView.context
            itemView.isSelected = selected
            titleView.text = group.name
            if (isChipMode) {
                titleView.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (selected) R.color.obsidian_accent else R.color.obsidian_text_secondary
                    )
                )
                titleView.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            } else {
                titleView.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (selected) R.color.obsidian_text else R.color.obsidian_text_secondary
                    )
                )
                titleView.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
                countView?.text = group.channels.size.toString()
                countView?.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (selected) R.color.obsidian_accent else R.color.obsidian_muted
                    )
                )
            }
        }
    }
}

/**
 * Numbered channel list adapter matching cloudstream-rs `ChannelRow`.
 * Shared between Phone portrait guide, TV/Tablet 3-column guide, and in-player ChannelOverlay.
 *
 * Uses stable IDs and in-place payload updates so D-pad navigation through channels NEVER
 * recycles or steals focus from the currently highlighted row.
 */
class LiveChannelAdapter(
    private val showFavouriteToggle: Boolean,
    private val showGroupSubtitle: Boolean,
    private val onChannelClick: (LiveChannelEntry, Int) -> Unit,
    private val onChannelFocused: ((LiveChannelEntry, Int) -> Unit)? = null,
    private val onToggleFavourite: ((LiveChannelEntry) -> Unit)? = null,
) : RecyclerView.Adapter<LiveChannelAdapter.ChannelViewHolder>() {

    private var items: List<LiveChannelEntry> = emptyList()
    private var selectedIndex: Int = -1
    private var playingUrl: String? = null
    private var favouriteUrls: Set<String> = emptySet()

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long = items[position].url.hashCode().toLong()

    fun submit(
        channels: List<LiveChannelEntry>,
        selected: Int,
        playing: String?,
        favourites: Set<String>,
    ) {
        val oldSelected = selectedIndex
        val oldPlaying = playingUrl
        val oldFavs = favouriteUrls

        val sameList = items.size == channels.size &&
            items.indices.all { i -> items[i].url == channels[i].url && items[i].number == channels[i].number }

        items = channels
        selectedIndex = selected
        playingUrl = playing
        favouriteUrls = favourites

        if (!sameList) {
            notifyDataSetChanged()
            return
        }

        val changed = HashSet<Int>()
        if (oldSelected != selected) {
            if (oldSelected in items.indices) changed.add(oldSelected)
            if (selected in items.indices) changed.add(selected)
        }
        if (oldPlaying != playing) {
            if (oldPlaying != null) {
                items.indexOfFirst { it.url == oldPlaying }.takeIf { it >= 0 }?.let(changed::add)
            }
            if (playing != null) {
                items.indexOfFirst { it.url == playing }.takeIf { it >= 0 }?.let(changed::add)
            }
        }
        if (oldFavs != favourites) {
            val toggled = (oldFavs - favourites) + (favourites - oldFavs)
            items.forEachIndexed { idx, ch ->
                if (ch.url in toggled) changed.add(idx)
            }
        }
        for (pos in changed) {
            notifyItemChanged(pos, PAYLOAD_STATE)
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_live_channel_row, parent, false)
        return ChannelViewHolder(view)
    }

    override fun onBindViewHolder(
        holder: ChannelViewHolder,
        position: Int,
        payloads: MutableList<Any>,
    ) {
        if (payloads.isNotEmpty()) {
            val item = items[position]
            holder.bindState(
                selected = position == selectedIndex,
                playing = playingUrl != null && item.url == playingUrl,
                isFavourite = favouriteUrls.contains(item.url),
                showFavouriteToggle = showFavouriteToggle,
            )
            return
        }
        onBindViewHolder(holder, position)
    }

    override fun onBindViewHolder(holder: ChannelViewHolder, position: Int) {
        val item = items[position]
        val isSelected = position == selectedIndex
        val isPlaying = playingUrl != null && item.url == playingUrl
        val isFav = favouriteUrls.contains(item.url)

        holder.bindFull(
            item = item,
            selected = isSelected,
            playing = isPlaying,
            isFavourite = isFav,
            showFavouriteToggle = showFavouriteToggle,
            showGroupSubtitle = showGroupSubtitle,
        )

        holder.itemView.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onChannelClick(items[pos], pos)
            }
        }

        holder.itemView.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onChannelFocused?.invoke(items[pos], pos)
                }
            }
        }

        if (showFavouriteToggle) {
            holder.favBtn.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onToggleFavourite?.invoke(items[pos])
                }
            }
        }
    }

    class ChannelViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val numText: TextView = view.findViewById(R.id.channel_number)
        private val logoView: ImageView = view.findViewById(R.id.channel_logo)
        private val logoFallback: ImageView = view.findViewById(R.id.channel_logo_fallback)
        private val nameText: TextView = view.findViewById(R.id.channel_name)
        private val groupSubText: TextView = view.findViewById(R.id.channel_group_sub)
        private val playingDot: View = view.findViewById(R.id.channel_playing_dot)
        private val favIndicator: ImageView = view.findViewById(R.id.channel_fav_indicator)
        val favBtn: ImageButton = view.findViewById(R.id.channel_fav_btn)

        private var loadedLogoUrl: String? = null

        fun bindState(
            selected: Boolean,
            playing: Boolean,
            isFavourite: Boolean,
            showFavouriteToggle: Boolean,
        ) {
            val ctx = itemView.context
            val active = selected || playing
            itemView.isSelected = active
            numText.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (active) R.color.obsidian_accent else R.color.obsidian_muted
                )
            )
            nameText.setTypeface(null, if (active) Typeface.BOLD else Typeface.NORMAL)
            playingDot.isVisible = playing
            favIndicator.isVisible = !showFavouriteToggle && isFavourite

            favBtn.isVisible = showFavouriteToggle
            if (showFavouriteToggle) {
                favBtn.setImageResource(
                    if (isFavourite) R.drawable.ic_baseline_star_24 else R.drawable.ic_baseline_star_border_24
                )
                favBtn.setColorFilter(
                    ContextCompat.getColor(
                        ctx,
                        if (isFavourite) R.color.obsidian_accent else R.color.obsidian_muted
                    )
                )
            }
        }

        fun bindFull(
            item: LiveChannelEntry,
            selected: Boolean,
            playing: Boolean,
            isFavourite: Boolean,
            showFavouriteToggle: Boolean,
            showGroupSubtitle: Boolean,
        ) {
            numText.text = item.number
            nameText.text = item.name

            groupSubText.isVisible = showGroupSubtitle
            if (showGroupSubtitle) {
                groupSubText.text = item.groupName
            }

            bindState(selected, playing, isFavourite, showFavouriteToggle)

            if (loadedLogoUrl != item.posterUrl) {
                loadedLogoUrl = item.posterUrl
                if (!item.posterUrl.isNullOrBlank()) {
                    logoFallback.isVisible = false
                    logoView.isVisible = true
                    logoView.loadImage(item.posterUrl, item.posterHeaders) {
                        listener(
                            onError = { _, _ ->
                                logoView.isVisible = false
                                logoFallback.isVisible = true
                            },
                            onSuccess = { _, _ ->
                                logoFallback.isVisible = false
                                logoView.isVisible = true
                            }
                        )
                    }
                } else {
                    logoView.setImageDrawable(null)
                    logoView.isVisible = false
                    logoFallback.isVisible = true
                }
            }
        }
    }
}
