package com.lagradost.cloudstream3

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.res.Resources
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.View.NO_ID
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.appcompat.widget.SearchView
import androidx.core.view.children
import androidx.core.view.isNotEmpty
import com.google.android.material.chip.ChipGroup
import com.google.android.material.navigationrail.NavigationRailView
import com.lagradost.cloudstream3.databinding.ToastBinding
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.Globals.updateTv
import com.lagradost.cloudstream3.utils.AppContextUtils.isRtl
import com.lagradost.cloudstream3.utils.UIHelper.showInputMethod
import com.lagradost.cloudstream3.utils.UIHelper.toPx
import com.lagradost.cloudstream3.utils.UiText
import java.lang.ref.WeakReference
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

enum class FocusDirection {
    Start,
    End,
    Up,
    Down,
}

object CommonActivity {

    private var _activity: WeakReference<Activity>? = null
    var activity
        get() = _activity?.get()
        private set(value) {
            _activity = WeakReference(value)
        }

    @MainThread
    fun setActivityInstance(newActivity: Activity?) {
        activity = newActivity
    }

    val displayMetrics: DisplayMetrics = Resources.getSystem().displayMetrics

    val screenWidth: Int
        get() = max(displayMetrics.widthPixels, displayMetrics.heightPixels)

    val screenHeight: Int
        get() = min(displayMetrics.widthPixels, displayMetrics.heightPixels)

    val screenWidthWithOrientation: Int
        get() = displayMetrics.widthPixels

    val screenHeightWithOrientation: Int
        get() = displayMetrics.heightPixels

    var keyEventListener: ((Pair<KeyEvent?, Boolean>) -> Boolean)? = null

    private var currentToast: Toast? = null

    fun showToast(@StringRes message: Int, duration: Int? = null) {
        val act = activity ?: return
        act.runOnUiThread {
            showToast(act, act.getString(message), duration)
        }
    }

    fun showToast(message: String?, duration: Int? = null) {
        val act = activity ?: return
        act.runOnUiThread {
            showToast(act, message, duration)
        }
    }

    fun showToast(message: UiText?, duration: Int? = null) {
        val act = activity ?: return
        if (message == null) return
        act.runOnUiThread {
            showToast(act, message.asString(act), duration)
        }
    }

    @MainThread
    fun showToast(act: Activity?, text: UiText, duration: Int) {
        if (act == null) return
        text.asStringNull(act)?.let {
            showToast(act, it, duration)
        }
    }

    @MainThread
    fun showToast(act: Activity?, @StringRes message: Int, duration: Int? = null) {
        if (act == null) return
        showToast(act, act.getString(message), duration)
    }

    const val TAG = "COMPACT"

    @MainThread
    fun showToast(act: Activity?, message: String?, duration: Int? = null) {
        if (act == null || message == null) return
        Log.i(TAG, "showToast = $message")

        try {
            currentToast?.cancel()
        } catch (e: Exception) {
            logError(e)
        }

        try {
            val binding = ToastBinding.inflate(act.layoutInflater)
            binding.text.text = message.trim()

            val toast = Toast(act)
            toast.duration = duration ?: Toast.LENGTH_SHORT
            toast.setGravity(Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM, 0, 5.toPx)
            @Suppress("DEPRECATION")
            toast.view = binding.root
            currentToast = toast
            toast.show()

            val handler = Handler(Looper.getMainLooper())
            val ref = WeakReference(toast)
            handler.postDelayed({
                if (ref.get() == currentToast) {
                    currentToast = null
                }
            }, 10_000)
        } catch (e: Exception) {
            logError(e)
        }
    }

    fun Context.updateLocale() {
        // Always English UI
        val locale = Locale.ENGLISH
        val config = resources.configuration
        Locale.setDefault(locale)
        config.setLocale(locale)
        @Suppress("DEPRECATION")
        resources.updateConfiguration(config, resources.displayMetrics)
    }

    fun init(act: Activity) {
        setActivityInstance(act)
        val componentActivity = activity as? ComponentActivity ?: return
        componentActivity.updateLocale()
        componentActivity.updateTv()
    }

    fun loadThemes(act: Activity?) {
        if (act == null) return
        act.theme.applyStyle(R.style.AmoledModeLight, true)
        act.updateTv()
        if (isLayout(TV)) act.theme.applyStyle(R.style.AppThemeTvOverlay, true)
        act.theme.applyStyle(R.style.LoadedStyle, true)
    }

    private fun localLook(from: View, id: Int): View? {
        if (id == NO_ID) return null
        var currentLook: View = from
        for (i in 0..15) {
            currentLook.findViewById<View?>(id)?.let { return it }
            currentLook = (currentLook.parent as? View) ?: break
        }
        return null
    }

    private fun View.hasContent(): Boolean {
        return isShown && when (this) {
            is ViewGroup -> this.isNotEmpty()
            else -> true
        }
    }

    fun continueGetNextFocus(
        root: Any?,
        view: View,
        direction: FocusDirection,
        nextId: Int,
        depth: Int = 0
    ): View? {
        if (nextId == NO_ID) return null

        var next = when (root) {
            is Activity -> root.findViewById(nextId)
            is View -> root.rootView.findViewById<View?>(nextId)
            else -> null
        } ?: return null

        next = localLook(view, nextId) ?: next
        val shown = next.hasContent()

        val hasChildrenThatWantsFocus = (next as? ViewGroup)?.let { parent ->
            parent.descendantFocusability == ViewGroup.FOCUS_AFTER_DESCENDANTS && parent.isNotEmpty()
        } ?: false
        if (!next.isFocusable && shown && !hasChildrenThatWantsFocus) return null

        if (!shown) {
            if (next == view) return null
            return getNextFocus(root, next, direction, depth + 1)
        }

        (when (next) {
            is ChipGroup -> next.children.firstOrNull { it.isFocusable && it.isShown }
            is NavigationRailView -> next.findViewById(next.selectedItemId) ?: next.findViewById(R.id.navigation_home)
            else -> null
        })?.let {
            return it
        }

        return next
    }

    fun getNextFocus(
        root: Any?,
        view: View?,
        direction: FocusDirection,
        depth: Int = 0
    ): View? {
        if (view == null || depth >= 10 || root == null) return null

        var nextId = when (direction) {
            FocusDirection.Start -> if (view.isRtl()) view.nextFocusRightId else view.nextFocusLeftId
            FocusDirection.Up -> view.nextFocusUpId
            FocusDirection.End -> if (view.isRtl()) view.nextFocusLeftId else view.nextFocusRightId
            FocusDirection.Down -> view.nextFocusDownId
        }

        if (nextId == NO_ID) {
            nextId = view.nextFocusForwardId
            if (nextId == NO_ID) return null
        }
        return continueGetNextFocus(root, view, direction, nextId, depth)
    }

    fun onKeyDown(act: Activity?, keyCode: Int, event: KeyEvent?): Boolean? = null

    fun dispatchKeyEvent(act: Activity?, event: KeyEvent?): Boolean? {
        if (act == null) return null

        // Give active screen (e.g., LiveGuide TV controller or GeneratorPlayer) first authority
        // over D-pad/remote keys so navigation is 100% deterministic.
        if (keyEventListener?.invoke(Pair(event, false)) == true) {
            return true
        }

        val currentFocus = act.currentFocus
        event?.keyCode?.let { keyCode ->
            if (currentFocus == null || event.action != KeyEvent.ACTION_DOWN) return@let
            val nextView = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> getNextFocus(act, currentFocus, FocusDirection.Start)
                KeyEvent.KEYCODE_DPAD_RIGHT -> getNextFocus(act, currentFocus, FocusDirection.End)
                KeyEvent.KEYCODE_DPAD_UP -> getNextFocus(act, currentFocus, FocusDirection.Up)
                KeyEvent.KEYCODE_DPAD_DOWN -> getNextFocus(act, currentFocus, FocusDirection.Down)
                else -> null
            }

            if (nextView != null) {
                nextView.requestFocus()
                keyEventListener?.invoke(Pair(event, true))
                return true
            }

            @SuppressLint("RestrictedApi")
            if ((keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) &&
                (act.currentFocus is SearchView || act.currentFocus is SearchView.SearchAutoComplete)
            ) {
                showInputMethod(act.currentFocus?.findFocus())
            }
        }
        return null
    }
}
