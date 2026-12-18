package com.lagradost.cloudstream3.ui.settings

import android.widget.ImageView
import androidx.annotation.StringRes
import androidx.core.view.children
import androidx.core.view.updateLayoutParams
import androidx.fragment.app.Fragment
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.appbar.MaterialToolbar
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLandscape
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.utils.UIHelper.fixSystemBarsPadding

object SettingsFragment {
    fun Fragment?.setToolBarScrollFlags() {
        if (isLayout(TV or EMULATOR)) {
            val settingsAppbar = this?.view?.findViewById<MaterialToolbar>(R.id.settings_toolbar)
            settingsAppbar?.updateLayoutParams<AppBarLayout.LayoutParams> {
                scrollFlags = AppBarLayout.LayoutParams.SCROLL_FLAG_NO_SCROLL
            }
        }
    }

    fun Fragment?.setUpToolbar(title: String, showBack: Boolean = true) {
        if (this == null) return
        val settingsToolbar = view?.findViewById<MaterialToolbar>(R.id.settings_toolbar) ?: return

        settingsToolbar.apply {
            setTitle(title)
            if (showBack && isLayout(PHONE or EMULATOR)) {
                setNavigationIcon(R.drawable.ic_baseline_arrow_back_24)
                setNavigationOnClickListener {
                    activity?.onBackPressedDispatcher?.onBackPressed()
                }
            } else {
                navigationIcon = null
            }
        }
    }

    fun Fragment?.setUpToolbar(@StringRes title: Int, showBack: Boolean = true) {
        if (this == null) return
        val settingsToolbar = view?.findViewById<MaterialToolbar>(R.id.settings_toolbar) ?: return

        settingsToolbar.apply {
            setTitle(title)
            if (showBack && isLayout(PHONE or EMULATOR)) {
                setNavigationIcon(R.drawable.ic_baseline_arrow_back_24)
                children.firstOrNull { it is ImageView }?.tag = getString(R.string.tv_no_focus_tag)
                setNavigationOnClickListener {
                    safe { activity?.onBackPressedDispatcher?.onBackPressed() }
                }
            } else {
                navigationIcon = null
            }
        }
    }

    fun Fragment.setSystemBarsPadding() {
        view?.let {
            fixSystemBarsPadding(
                it,
                padLeft = isLayout(TV or EMULATOR),
                padBottom = isLandscape()
            )
        }
    }
}
