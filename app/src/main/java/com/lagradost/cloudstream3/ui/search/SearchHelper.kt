package com.lagradost.cloudstream3.ui.search

import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity

object SearchHelper {
    fun handleSearchClickCallback(callback: SearchClickCallback) {
        val card = callback.card
        when (callback.action) {
            SEARCH_ACTION_LOAD, SEARCH_ACTION_PLAY_FILE -> {
                (activity as? MainActivity)?.playChannelDirectly(card)
            }

            SEARCH_ACTION_SHOW_METADATA -> {
                showToast(card.name, Toast.LENGTH_SHORT)
            }
        }
    }
}
