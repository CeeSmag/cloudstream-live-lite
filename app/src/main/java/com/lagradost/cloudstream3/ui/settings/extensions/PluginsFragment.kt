package com.lagradost.cloudstream3.ui.settings.extensions

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isVisible
import androidx.lifecycle.ViewModelProvider
import com.lagradost.cloudstream3.AllLanguagesName
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.FragmentPluginsBinding
import com.lagradost.cloudstream3.mvvm.observe
import com.lagradost.cloudstream3.ui.BaseFragment
import com.lagradost.cloudstream3.ui.result.FOCUS_SELF
import com.lagradost.cloudstream3.ui.result.setLinearListLayout
import com.lagradost.cloudstream3.ui.setRecycledViewPool
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.setSystemBarsPadding
import com.lagradost.cloudstream3.utils.AppContextUtils.getApiProviderLangSettings
import com.lagradost.cloudstream3.utils.AppContextUtils.setDefaultFocus
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.UIHelper.toPx

const val PLUGINS_BUNDLE_DATA = "data"
const val PLUGINS_BUNDLE_LOCAL = "isLocal"

class PluginsFragment : BaseFragment<FragmentPluginsBinding>(
    BaseFragment.BindingCreator.Inflate(FragmentPluginsBinding::inflate)
) {
    private lateinit var pluginViewModel: PluginsViewModel
    private var hasAppliedInitialFocus = false

    private fun isWideScreen(): Boolean {
        return isLayout(TV or EMULATOR) || resources.configuration.smallestScreenWidthDp >= 600
    }

    override fun onDestroyView() {
        pluginViewModel.clear()
        super.onDestroyView()
    }

    override fun fixLayout(view: View) {
        setSystemBarsPadding()
    }

    override fun onBindingCreated(binding: FragmentPluginsBinding) {
        pluginViewModel = ViewModelProvider(this)[PluginsViewModel::class.java]
        hasAppliedInitialFocus = false

        pluginViewModel.tvTypes.clear()
        pluginViewModel.selectedLanguages = listOf()
        pluginViewModel.clear()

        activity?.let {
            val providerLangs = it.getApiProviderLangSettings().toList()
            if (!providerLangs.contains(AllLanguagesName)) {
                pluginViewModel.selectedLanguages = mutableListOf("none") + providerLangs
            }
        }

        val repositoryData = arguments?.getString(PLUGINS_BUNDLE_DATA)?.let { data ->
            tryParseJson<RepositoryData>(data)
        }
        val isLocal = arguments?.getBoolean(PLUGINS_BUNDLE_LOCAL) == true

        if (repositoryData == null) {
            dispatchBackPressed()
            return
        }

        val wide = isWideScreen()
        binding.pluginsTitle.text = repositoryData.name
        binding.pluginsSubtitle.text = if (isLocal) {
            "Installed extensions · Select an extension to update, reinstall or remove"
        } else {
            "Select an extension to install, update or remove"
        }

        binding.pluginsBackBtn.setOnClickListener {
            dispatchBackPressed()
        }

        binding.pluginsDownloadAllBtn.isVisible = !isLocal
        binding.pluginsDownloadAllBtn.setOnClickListener {
            PluginsViewModel.downloadAll(activity, repositoryData, pluginViewModel)
        }

        binding.pluginRecyclerView.apply {
            itemAnimator = null
            if (wide) {
                val sidePad = 88.toPx
                setPadding(sidePad, 20.toPx, sidePad, 48.toPx)
            }
            setLinearListLayout(
                isHorizontal = false,
                nextUp = R.id.plugins_back_btn,
                nextDown = FOCUS_SELF,
                nextRight = FOCUS_SELF,
                nextLeft = FOCUS_SELF,
            )
            setRecycledViewPool(PluginAdapter.sharedPool)
            adapter = PluginAdapter(
                iconClickCallback = {
                    pluginViewModel.handlePluginAction(activity, listOf(repositoryData), it, isLocal)
                },
                updateClickCallback = { item ->
                    pluginViewModel.updatePlugin(activity, listOf(repositoryData), item, isLocal)
                },
                manageClickCallback = { item ->
                    showManageDialog(item, repositoryData, isLocal)
                },
            )
        }

        binding.pluginsRetryBtn.setOnClickListener {
            pluginViewModel.updatePluginList(context, listOf(repositoryData), forceRefresh = true)
        }

        observe(pluginViewModel.isLoading) { loading ->
            binding.pluginsLoading.isVisible = loading
        }

        observe(pluginViewModel.loadError) { error ->
            val hasError = !error.isNullOrBlank()
            binding.pluginsErrorContainer.isVisible = hasError
            if (hasError) {
                binding.pluginsErrorText.text = error
                if (wide) {
                    binding.pluginsRetryBtn.post { binding.pluginsRetryBtn.requestFocus() }
                }
            }
        }

        observe(pluginViewModel.filteredPlugins) { (scrollToTop, list) ->
            (binding.pluginRecyclerView.adapter as? PluginAdapter)?.submitList(list)
            binding.pluginRecyclerView.isVisible = list.isNotEmpty()
            if (list.isNotEmpty()) {
                binding.pluginsErrorContainer.isVisible = false
            }
            if (scrollToTop) {
                binding.pluginRecyclerView.scrollToPosition(0)
            }
            if (wide && !hasAppliedInitialFocus && list.isNotEmpty()) {
                hasAppliedInitialFocus = true
                binding.pluginRecyclerView.post {
                    binding.pluginRecyclerView
                        .findViewHolderForAdapterPosition(0)
                        ?.itemView
                        ?.requestFocus()
                        ?: binding.pluginsBackBtn.requestFocus()
                }
            }
        }

        if (isLocal) {
            pluginViewModel.updatePluginListLocal(context)
        } else {
            pluginViewModel.updatePluginList(context, listOf(repositoryData))
        }
    }

    /**
     * Actions for an installed extension. On TV, OK used to delete it straight away; this menu
     * puts Update and Reinstall first and asks before deleting.
     */
    private fun showManageDialog(item: PluginViewData, repositoryData: RepositoryData, isLocal: Boolean) {
        val ctx = context ?: return
        val name = item.pluginWrapper.plugin.name.removeSuffix("Provider")
        val installed = item.installedVersion?.takeIf { it >= 0 }?.let { "v$it" }
        val online = item.onlineWrapper?.plugin?.version?.let { "v$it" }

        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        if (item.updateAvailable) {
            labels += "Update to $online"
            actions += { pluginViewModel.updatePlugin(activity, listOf(repositoryData), item, isLocal) }
        }
        if (item.onlineWrapper != null || !isLocal) {
            labels += "Reinstall ${online ?: ""}".trim()
            actions += {
                pluginViewModel.updatePlugin(activity, listOf(repositoryData), item, isLocal, reinstall = true)
            }
        }
        labels += "Delete"
        actions += { confirmDelete(item, repositoryData, isLocal, name) }

        val title = buildString {
            append(name)
            if (installed != null) append(" · installed $installed")
            if (item.updateAvailable && online != null) append(" · $online available")
        }
        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle(title)
            .setItems(labels.toTypedArray()) { _, which -> actions.getOrNull(which)?.invoke() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun confirmDelete(item: PluginViewData, repositoryData: RepositoryData, isLocal: Boolean, name: String) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx, R.style.AlertDialogCustom)
            .setTitle("Delete $name?")
            .setMessage("The extension and its channels will be removed. You can install it again from its repository.")
            .setPositiveButton(R.string.delete) { _, _ ->
                pluginViewModel.handlePluginAction(activity, listOf(repositoryData), item.pluginWrapper, isLocal)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .setDefaultFocus()
    }

    companion object {
        fun newInstance(repositoryData: RepositoryData): Bundle {
            return Bundle().apply {
                putString(PLUGINS_BUNDLE_DATA, repositoryData.toJson())
                putBoolean(PLUGINS_BUNDLE_LOCAL, false)
            }
        }

        fun newLocalInstance(name: String): Bundle {
            return Bundle().apply {
                putString(PLUGINS_BUNDLE_DATA, RepositoryData("", name, "").toJson())
                putBoolean(PLUGINS_BUNDLE_LOCAL, true)
            }
        }
    }
}
