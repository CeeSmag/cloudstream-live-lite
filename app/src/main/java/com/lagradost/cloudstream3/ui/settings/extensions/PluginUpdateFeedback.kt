package com.lagradost.cloudstream3.ui.settings.extensions

import android.app.Activity
import android.content.DialogInterface
import androidx.appcompat.app.AlertDialog
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.plugins.PluginUpdateReport
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.Coroutines.runOnMainThread

/**
 * Dialogs that say what an extension install or update did, instead of a bare "Error" toast.
 * Every dialog is reachable with a TV remote: the default focus lands on the main button.
 */
object PluginUpdateFeedback {

    /** Per-extension result of an update pass, with Retry when something failed. */
    fun showReport(activity: Activity?, report: PluginUpdateReport, onRetry: (() -> Unit)? = null) {
        val title = when {
            report.installedCount == 0 -> "No extensions installed"
            report.failed.isNotEmpty() && report.updated.isNotEmpty() -> "Some extensions were not updated"
            report.failed.isNotEmpty() -> "Extension update failed"
            report.updated.isNotEmpty() -> "Extensions updated"
            report.notChecked.isNotEmpty() -> "Some extensions could not be checked"
            else -> "Extensions are up to date"
        }
        show(
            activity,
            title,
            report.detailLines().joinToString("\n\n"),
            if (report.hasProblems) onRetry else null
        )
    }

    /** One extension failed to install, update or reinstall. */
    fun showFailure(activity: Activity?, title: String, reason: String, onRetry: (() -> Unit)? = null) {
        show(activity, title, reason, onRetry)
    }

    private fun show(activity: Activity?, title: String, message: String, onRetry: (() -> Unit)?) {
        if (activity == null) return
        runOnMainThread {
            if (activity.isFinishing || activity.isDestroyed) return@runOnMainThread
            try {
                val builder = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                    .setTitle(title)
                    .setMessage(message)
                if (onRetry != null) {
                    builder.setPositiveButton("Retry") { _, _ -> onRetry() }
                    builder.setNegativeButton("Close", null)
                } else {
                    builder.setPositiveButton("OK", null)
                }
                builder.show().setDefaultFocus(DialogInterface.BUTTON_POSITIVE)
            } catch (t: Throwable) {
                logError(t)
            }
        }
    }
}
