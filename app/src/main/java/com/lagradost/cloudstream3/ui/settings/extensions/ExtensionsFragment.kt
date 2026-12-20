package com.lagradost.cloudstream3.ui.settings.extensions

import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.fragment.app.activityViewModels
import androidx.navigation.fragment.findNavController
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.MainActivity.Companion.afterRepositoryLoadedEvent
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.AddRepoInputBinding
import com.lagradost.cloudstream3.databinding.FragmentExtensionsBinding
import com.lagradost.cloudstream3.mvvm.observe
import com.lagradost.cloudstream3.mvvm.observeNullable
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.PluginUpdateReport
import com.lagradost.cloudstream3.plugins.RepositoryManager
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.result.FOCUS_SELF
import com.lagradost.cloudstream3.ui.result.setLinearListLayout
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.setSystemBarsPadding
import com.lagradost.cloudstream3.utils.AppContextUtils.addRepositoryDialog
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.Coroutines.main
import com.lagradost.cloudstream3.utils.InAppUpdater.runAutoUpdate
import com.lagradost.cloudstream3.utils.UIHelper.dismissSafe
import com.lagradost.cloudstream3.utils.UIHelper.hideProgress
import com.lagradost.cloudstream3.utils.UIHelper.showProgress
import com.lagradost.cloudstream3.utils.UIHelper.toPx

class ExtensionsFragment : BaseFragment<FragmentExtensionsBinding>(
    BaseFragment.BindingCreator.Inflate(FragmentExtensionsBinding::inflate)
) {
    private val extensionViewModel: ExtensionsViewModel by activityViewModels()
    private val pluginViewModel: PluginsViewModel by activityViewModels()
    private var hasAppliedInitialFocus = false

    private fun isWideScreen(): Boolean {
        return isLayout(TV or EMULATOR) || resources.configuration.smallestScreenWidthDp >= 600
    }

    override fun onResume() {
        super.onResume()
        afterRepositoryLoadedEvent += ::reloadRepositories
    }

    override fun onStop() {
        super.onStop()
        afterRepositoryLoadedEvent -= ::reloadRepositories
    }

    private fun reloadRepositories(success: Boolean = true) {
        extensionViewModel.loadStats()
        extensionViewModel.loadRepositories()
    }

    override fun fixLayout(view: View) {
        setSystemBarsPadding()
    }

    override fun onBindingCreated(binding: FragmentExtensionsBinding) {
        val wide = isWideScreen()
        hasAppliedInitialFocus = false

        binding.settingsBackBtn.isVisible = wide
        binding.settingsTvHints.isVisible = wide
        if (wide) {
            val sidePad = 88.toPx
            binding.settingsContentColumn.setPadding(
                sidePad,
                24.toPx,
                sidePad,
                18.toPx
            )
        }

        binding.settingsBackBtn.setOnClickListener {
            dispatchBackPressed()
        }

        val versionLabel = "v${BuildConfig.VERSION_NAME}"
        binding.headerVersionBadge.text = versionLabel
        binding.currentVersionText.text = versionLabel

        binding.checkUpdateButton.setOnClickListener {
            val act = activity ?: return@setOnClickListener
            showToast(R.string.check_for_update, Toast.LENGTH_SHORT)
            ioSafe {
                val report = PluginManager.checkAndUpdateOnlinePlugins(act, forceRefresh = true)
                main { applyUpdateReport(report) }
                val appUpdateFound = act.runAutoUpdate()
                when {
                    // Failures get a dialog with the reason for each extension.
                    report.hasProblems -> PluginUpdateFeedback.showReport(act, report) {
                        runManualExtensionUpdate()
                    }

                    !appUpdateFound -> {
                        val msg = if (report.updated.isNotEmpty()) {
                            "${report.shortSummary()} · App is up to date"
                        } else {
                            "App and extensions are up to date"
                        }
                        showToast(msg, Toast.LENGTH_SHORT)
                    }

                    report.updated.isNotEmpty() -> showToast(report.shortSummary(), Toast.LENGTH_LONG)
                }
            }
        }

        binding.updateExtensionsButton.setOnClickListener {
            runManualExtensionUpdate()
        }
        showLastUpdateStatus()
        refreshAvailableExtensionUpdates()

        binding.installedPluginsCard.setOnClickListener {
            findNavController().navigate(
                R.id.navigation_settings_extensions_to_navigation_settings_plugins,
                PluginsFragment.newLocalInstance(
                    getString(R.string.extensions),
                )
            )
        }

        binding.addRepoCard.setOnClickListener {
            openAddRepositoryDialog()
        }

        binding.restoreDefaultRepoCard.setOnClickListener {
            hasAppliedInitialFocus = false
            ioSafe {
                RepositoryManager.addRepository(RepositoryManager.DEFAULT_LIVE_REPO)
                extensionViewModel.loadStats()
                extensionViewModel.loadRepositories()
                main {
                    showToast("Restored Arabic Live TV repository", Toast.LENGTH_SHORT)
                }
            }
        }

        binding.repoRecyclerView.apply {
            itemAnimator = null
            setLinearListLayout(
                isHorizontal = false,
                nextUp = R.id.add_repo_card,
                nextDown = FOCUS_SELF,
                nextRight = FOCUS_SELF,
                nextLeft = FOCUS_SELF
            )
            adapter = RepoAdapter(false, {
                findNavController().navigate(
                    R.id.navigation_settings_extensions_to_navigation_settings_plugins,
                    PluginsFragment.newInstance(it)
                )
            }, { repo ->
                main {
                    val uiContext = context ?: binding.root.context
                    val builder = AlertDialog.Builder(uiContext)
                    val dialogClickListener =
                        DialogInterface.OnClickListener { _, which ->
                            if (which == DialogInterface.BUTTON_POSITIVE) {
                                ioSafe {
                                    RepositoryManager.removeRepository(
                                        uiContext.applicationContext,
                                        repo
                                    )
                                    extensionViewModel.loadStats()
                                    extensionViewModel.loadRepositories()
                                }
                            }
                        }

                    builder.setTitle(R.string.delete_repository)
                        .setMessage(uiContext.getString(R.string.delete_repository_plugins))
                        .setPositiveButton(R.string.delete, dialogClickListener)
                        .setNegativeButton(R.string.cancel, dialogClickListener)
                        .show().setDefaultFocus()
                }
            })
        }

        observe(extensionViewModel.repositories) { repos ->
            val missingDefault = repos.none { it.url == RepositoryManager.DEFAULT_LIVE_REPO.url }
            binding.restoreDefaultRepoCard.isVisible = missingDefault
            val nextDownFromActions = if (missingDefault) R.id.restore_default_repo_card else R.id.repo_recycler_view
            binding.addRepoCard.nextFocusDownId = nextDownFromActions
            binding.installedPluginsCard.nextFocusDownId = nextDownFromActions

            binding.repoRecyclerView.isVisible = repos.isNotEmpty()
            binding.blankRepoScreen.isVisible = repos.isEmpty() && !missingDefault
            (binding.repoRecyclerView.adapter as? RepoAdapter)?.submitList(repos.toList())
            pluginViewModel.updatePluginList(binding.root.context, repos.toList())

            if (wide && !hasAppliedInitialFocus) {
                hasAppliedInitialFocus = true
                if (repos.isNotEmpty()) {
                    binding.repoRecyclerView.post {
                        binding.repoRecyclerView
                            .findViewHolderForAdapterPosition(0)
                            ?.itemView
                            ?.requestFocus()
                            ?: binding.checkUpdateButton.requestFocus()
                    }
                } else if (missingDefault) {
                    binding.restoreDefaultRepoCard.post {
                        binding.restoreDefaultRepoCard.requestFocus()
                    }
                } else {
                    binding.checkUpdateButton.post {
                        binding.checkUpdateButton.requestFocus()
                    }
                }
            }
        }

        observeNullable(extensionViewModel.pluginStats) { value ->
            if (value == null) {
                binding.settingsStatsSummary.text = ""
                binding.installedPluginsLabel.text = "Installed Extensions"
                return@observeNullable
            }
            binding.settingsStatsSummary.text =
                "${value.downloaded} installed · ${value.notDownloaded} available"
            binding.installedPluginsLabel.text = "Installed (${value.downloaded})"
        }

        reloadRepositories()
    }

    private var manualUpdateRunning = false

    /** Manual "Update extensions": re-fetches every repository and installs newer versions now. */
    private fun runManualExtensionUpdate() {
        val act = activity ?: return
        if (manualUpdateRunning) {
            showToast("Extension update already running…", Toast.LENGTH_SHORT)
            return
        }
        manualUpdateRunning = true
        binding?.updateExtensionsStatus?.text = "Checking repositories and downloading updates…"
        binding?.updateExtensionsBadge?.isVisible = false
        ioSafe {
            try {
                val report = PluginManager.checkAndUpdateOnlinePlugins(act, forceRefresh = true)
                main { applyUpdateReport(report) }
                if (report.hasProblems || report.updated.isNotEmpty() || report.installedCount == 0) {
                    PluginUpdateFeedback.showReport(act, report) { runManualExtensionUpdate() }
                } else {
                    showToast(report.shortSummary(), Toast.LENGTH_SHORT)
                }
            } finally {
                manualUpdateRunning = false
            }
        }
    }

    private fun applyUpdateReport(report: PluginUpdateReport) {
        if (report.updated.isNotEmpty()) {
            extensionViewModel.loadStats()
            extensionViewModel.loadRepositories()
        }
        showLastUpdateStatus()
        val binding = binding ?: return
        binding.updateExtensionsBadge.isVisible = report.installedCount > 0
        binding.updateExtensionsBadge.text = when {
            report.failed.isNotEmpty() -> "Failed"
            report.updated.isNotEmpty() -> "Updated"
            else -> "Up to date"
        }
        binding.updateExtensionsBadge.setTextColor(
            ContextCompat.getColor(
                binding.root.context,
                if (report.failed.isNotEmpty()) R.color.obsidian_danger else R.color.obsidian_accent
            )
        )
    }

    /** Shows when the last manual or automatic update ran and what it did. */
    private fun showLastUpdateStatus() {
        val binding = binding ?: return
        val status = PluginManager.getLastUpdateStatus() ?: return
        val time = DateUtils.getRelativeTimeSpanString(
            status.checkedAt,
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS
        )
        val kind = if (status.automatic) "Auto" else "Manual"
        binding.updateExtensionsStatus.text = "$kind check $time · ${status.summary}"
        binding.updateExtensionsStatus.setTextColor(
            ContextCompat.getColor(
                binding.root.context,
                if (status.failed) R.color.obsidian_danger else R.color.obsidian_text_secondary
            )
        )
    }

    /** Quietly looks for newer versions (no download) so the row can say "1 update" before a click. */
    private fun refreshAvailableExtensionUpdates() {
        val ctx = context?.applicationContext ?: return
        ioSafe {
            val available = PluginManager.findAvailableUpdates(ctx)
            main {
                if (manualUpdateRunning) return@main
                val binding = binding ?: return@main
                if (available.isEmpty()) return@main
                binding.updateExtensionsBadge.isVisible = true
                binding.updateExtensionsBadge.text =
                    if (available.size == 1) "1 update" else "${available.size} updates"
                binding.updateExtensionsBadge.setTextColor(
                    ContextCompat.getColor(binding.root.context, R.color.obsidian_accent)
                )
                binding.updateExtensionsStatus.setTextColor(
                    ContextCompat.getColor(binding.root.context, R.color.obsidian_text)
                )
                binding.updateExtensionsStatus.text = "Available: " + available.joinToString(", ") {
                    "${it.name} ${it.versionText}"
                } + " · Select to install"
            }
        }
    }

    private fun openAddRepositoryDialog() {
        val ctx = context ?: return
        val dialogBinding = AddRepoInputBinding.inflate(LayoutInflater.from(ctx), null, false)
        val dialog = AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setView(dialogBinding.root)
            .create()
        dialog.show()

        (activity?.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager)
            ?.primaryClip?.getItemAt(0)?.text?.toString()?.let { copiedText ->
                if (copiedText.contains(RepoAdapter.SHAREABLE_REPO_SEPARATOR)) {
                    val (name, url) = copiedText.split(
                        RepoAdapter.SHAREABLE_REPO_SEPARATOR,
                        limit = 2
                    )
                    dialogBinding.repoUrlInput.setText(url.trim())
                    dialogBinding.repoNameInput.setText(name.trim())
                } else if (copiedText.startsWith("http")) {
                    dialogBinding.repoUrlInput.setText(copiedText.trim())
                }
            }

        dialogBinding.applyBtt.setOnClickListener secondListener@{
            val name = dialogBinding.repoNameInput.text?.toString()
            val urlInput = dialogBinding.repoUrlInput.text?.toString()
            if (urlInput.isNullOrEmpty()) {
                showToast(R.string.error_invalid_url, Toast.LENGTH_SHORT)
                return@secondListener
            }
            dialogBinding.applyBtt.showProgress()
            ioSafe {
                try {
                    val url = RepositoryManager.parseRepoUrl(urlInput)
                    if (url.isNullOrBlank()) {
                        showToast(R.string.error_invalid_data, Toast.LENGTH_SHORT)
                        return@ioSafe
                    }
                    val repoResult = RepositoryManager.parseRepositoryDetailed(url)
                    val repository = repoResult.data
                    if (repository == null) {
                        showToast(
                            repoResult.error ?: getString(R.string.no_repository_found_error),
                            Toast.LENGTH_LONG
                        )
                        return@ioSafe
                    }

                    val fixedName = if (!name.isNullOrBlank()) name else repository.name
                    val newRepo = RepositoryData(repository.iconUrl, fixedName, url, repository.description)
                    RepositoryManager.addRepository(newRepo)
                    extensionViewModel.loadStats()
                    extensionViewModel.loadRepositories()

                    dialog.dismissSafe(activity)

                    val plugins = RepositoryManager.getRepoPlugins(newRepo)
                    if (plugins.isNullOrEmpty()) {
                        showToast(R.string.no_plugins_found_error, Toast.LENGTH_LONG)
                        return@ioSafe
                    }

                    this@ExtensionsFragment.activity?.addRepositoryDialog(newRepo)
                } finally {
                    dialogBinding.applyBtt.hideProgress()
                }
            }
        }
        dialogBinding.cancelBtt.setOnClickListener {
            dialog.dismissSafe(activity)
        }
    }
}
