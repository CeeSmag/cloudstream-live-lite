package com.lagradost.cloudstream3.utils

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity.Companion.deleteFileOnExit
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.AppUtils.parseJson
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okio.BufferedSink
import okio.buffer
import okio.sink
import java.io.File

/**
 * Copied and trimmed from official CloudStream InAppUpdater.kt,
 * wired to CeeSmag/cloudstream-live-lite GitHub Releases.
 */
object InAppUpdater {
    private const val GITHUB_USER_NAME = "CeeSmag"
    private const val GITHUB_REPO = "cloudstream-live-lite"
    private const val LOG_TAG = "InAppUpdater"

    @Serializable
    private data class GithubAsset(
        @JsonProperty("name") @SerialName("name") val name: String,
        @JsonProperty("size") @SerialName("size") val size: Int, // Size in bytes
        @JsonProperty("browser_download_url") @SerialName("browser_download_url") val browserDownloadUrl: String,
        @JsonProperty("content_type") @SerialName("content_type") val contentType: String, // application/vnd.android.package-archive
    )

    @Serializable
    private data class GithubRelease(
        @JsonProperty("tag_name") @SerialName("tag_name") val tagName: String,
        @JsonProperty("body") @SerialName("body") val body: String,
        @JsonProperty("assets") @SerialName("assets") val assets: List<GithubAsset>,
        @JsonProperty("target_commitish") @SerialName("target_commitish") val targetCommitish: String,
        @JsonProperty("prerelease") @SerialName("prerelease") val prerelease: Boolean,
        @JsonProperty("node_id") @SerialName("node_id") val nodeId: String,
    )

    @Serializable
    private data class Update(
        @JsonProperty("shouldUpdate") @SerialName("shouldUpdate") val shouldUpdate: Boolean,
        @JsonProperty("updateURL") @SerialName("updateURL") val updateURL: String?,
        @JsonProperty("updateVersion") @SerialName("updateVersion") val updateVersion: String?,
        @JsonProperty("changelog") @SerialName("changelog") val changelog: String?,
        @JsonProperty("updateNodeId") @SerialName("updateNodeId") val updateNodeId: String?,
    )

    private suspend fun Activity.getAppUpdate(): Update {
        return try {
            if (BuildConfig.DEBUG) {
                Update(false, null, null, null, null)
            } else {
                getReleaseUpdate()
            }
        } catch (e: Exception) {
            Log.e(LOG_TAG, Log.getStackTraceString(e))
            Update(false, null, null, null, null)
        }
    }

    private suspend fun Activity.getReleaseUpdate(): Update {
        val url = "https://api.github.com/repos/$GITHUB_USER_NAME/$GITHUB_REPO/releases"
        val headers = mapOf("Accept" to "application/vnd.github.v3+json")
        val response = parseJson<Array<GithubRelease>>(
            app.get(url, headers = headers).text
        ).toList()

        // Matches `cloudstreamTV-v4.9.8-lite.apk`, `cloudstreamlit-v4.9.5-lite.apk`, and `4.9.5.apk`
        val versionRegex = Regex("""(.*?((\d+)\.(\d+)\.(\d+)).*\.apk)""", RegexOption.IGNORE_CASE)
        val versionRegexLocal = Regex("""(.*?((\d+)\.(\d+)\.(\d+)).*)""")

        fun GithubRelease.apkAsset(): GithubAsset? =
            assets.firstOrNull {
                it.contentType == "application/vnd.android.package-archive" ||
                    it.name.endsWith(".apk", ignoreCase = true)
            }

        val foundList = response.filter { rel ->
            !rel.prerelease && rel.apkAsset() != null
        }.sortedWith(compareBy { release ->
            val nameOrTag = release.apkAsset()?.name ?: release.tagName
            (versionRegex.find(nameOrTag) ?: versionRegexLocal.find(release.tagName))?.groupValues?.let {
                it[3].toInt() * 100_000_000 + it[4].toInt() * 10_000 + it[5].toInt()
            } ?: 0
        })

        val found = foundList.lastOrNull()
        val foundAsset = found?.apkAsset()
        val foundVersion = foundAsset?.name?.let { versionRegex.find(it) }
            ?: found?.tagName?.let { versionRegexLocal.find(it) }

        if (foundAsset == null || foundVersion == null) {
            return Update(false, null, null, null, null)
        }

        val currentVersion = packageName?.let {
            packageManager.getPackageInfo(it, 0)
        }

        val currentVersionInt = currentVersion?.versionName?.let { versionName ->
            versionRegexLocal.find(versionName)?.groupValues?.let {
                it[3].toInt() * 100_000_000 + it[4].toInt() * 10_000 + it[5].toInt()
            }
        }
        val remoteVersionInt = foundVersion.groupValues.let {
            it[3].toInt() * 100_000_000 + it[4].toInt() * 10_000 + it[5].toInt()
        }

        val shouldUpdate = if (foundAsset.browserDownloadUrl.isBlank() || currentVersionInt == null) {
            false
        } else {
            currentVersionInt < remoteVersionInt
        }

        return Update(
            shouldUpdate = shouldUpdate,
            updateURL = foundAsset.browserDownloadUrl,
            updateVersion = found.tagName.removePrefix("v").ifBlank { foundVersion.groupValues[2] },
            changelog = found.body,
            updateNodeId = found.nodeId
        )
    }

    private val updateLock = Mutex()

    private suspend fun Activity.downloadUpdate(url: String): Boolean {
        try {
            Log.d(LOG_TAG, "Downloading update: $url")
            val appUpdateName = "cloudstreamTV"
            val appUpdateSuffix = "apk"

            // Delete all old updates
            this.cacheDir.listFiles()?.filter {
                it.name.startsWith(appUpdateName) && it.extension == appUpdateSuffix
            }?.forEach { deleteFileOnExit(it) }

            val downloadedFile = File.createTempFile(appUpdateName, ".$appUpdateSuffix", this.cacheDir)
            val sink: BufferedSink = downloadedFile.sink().buffer()

            updateLock.withLock {
                sink.writeAll(app.get(url).body.source())
                sink.close()
                openApk(this, Uri.fromFile(downloadedFile))
            }

            return true
        } catch (e: Exception) {
            logError(e)
            return false
        }
    }

    private fun openApk(context: Context, uri: Uri) = safe {
        val path = uri.path ?: return@safe
        val contentUri = FileProvider.getUriForFile(
            context, BuildConfig.APPLICATION_ID + ".provider", File(path)
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        }
        context.startActivity(installIntent)
    }

    /**
     * Checks GitHub releases on CeeSmag/cloudstream-live-lite and prompts the user to Install or Cancel.
     * Returns true if a newer update was found and the prompt was shown, false otherwise.
     */
    suspend fun Activity.runAutoUpdate(): Boolean {
        val update = getAppUpdate()
        if (!update.shouldUpdate || update.updateURL == null) {
            return false
        }

        runOnUiThread {
            safe {
                if (isFinishing || isDestroyed) return@safe
                val currentVersion = packageName?.let {
                    packageManager.getPackageInfo(it, 0)
                }

                val builder = AlertDialog.Builder(this, R.style.AlertDialogCustom)
                builder.setTitle(
                    getString(R.string.new_update_format).format(
                        currentVersion?.versionName, update.updateVersion
                    )
                )

                val logRegex = Regex("\\[(.*?)]\\((.*?)\\)")
                val sanitizedChangelog = update.changelog?.replace(logRegex) { matchResult ->
                    matchResult.groupValues[1]
                }

                builder.setMessage(sanitizedChangelog)
                builder.apply {
                    setPositiveButton(R.string.update) { _, _ ->
                        showToast(R.string.download_started, Toast.LENGTH_LONG)
                        ioSafe {
                            if (!downloadUpdate(update.updateURL)) {
                                runOnUiThread {
                                    showToast(R.string.download_failed, Toast.LENGTH_LONG)
                                }
                            }
                        }
                    }

                    setNegativeButton(R.string.cancel) { _, _ -> }
                }
                builder.show().setDefaultFocus(DialogInterface.BUTTON_POSITIVE)
            }
        }
        return true
    }
}
