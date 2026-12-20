package com.lagradost.cloudstream3.plugins

import com.fasterxml.jackson.annotation.JsonProperty

/** Result of installing, reinstalling or updating one extension. [error] is a user-readable reason. */
data class PluginInstallResult(
    val success: Boolean,
    val error: String? = null,
    /** True when a new version failed and the previously installed version was put back. */
    val keptPreviousVersion: Boolean = false,
)

/** One installed extension that has, or had, a newer version in its repository. */
data class PluginUpdateEntry(
    val name: String,
    val internalName: String,
    val repositoryUrl: String,
    val fromVersion: Int?,
    val toVersion: Int,
    val error: String? = null,
    val keptPreviousVersion: Boolean = false,
) {
    val versionText: String
        get() = if (fromVersion == null || fromVersion < 0) "v$toVersion" else "v$fromVersion → v$toVersion"
}

/** Everything one update pass did, so the UI can say exactly what happened to each extension. */
data class PluginUpdateReport(
    val updated: List<PluginUpdateEntry> = emptyList(),
    val failed: List<PluginUpdateEntry> = emptyList(),
    /** Name and installed version of extensions that are already current. */
    val upToDate: List<Pair<String, Int?>> = emptyList(),
    /** Installed extensions their repositories no longer list, or that could not be checked. */
    val notChecked: List<Pair<String, String>> = emptyList(),
    val repositoryErrors: List<String> = emptyList(),
    val installedCount: Int = 0,
    val checkedAt: Long = System.currentTimeMillis(),
) {
    val updatedNames: List<String> get() = updated.map { it.name }
    val hasProblems: Boolean get() = failed.isNotEmpty() || notChecked.isNotEmpty()

    /** One line for a status label or toast. */
    fun shortSummary(): String = when {
        installedCount == 0 -> "No extensions installed"
        failed.isNotEmpty() -> {
            val first = failed.first()
            val more = if (failed.size > 1) " (+${failed.size - 1} more)" else ""
            "Update failed: ${first.name}$more — ${first.error ?: "unknown error"}"
        }

        updated.isNotEmpty() -> "Updated ${updated.joinToString(", ") { "${it.name} ${it.versionText}" }}"
        notChecked.isNotEmpty() -> "Could not check ${notChecked.first().first}: ${notChecked.first().second}"
        else -> "All extensions are up to date"
    }

    /** Multi-line explanation for a result dialog, one line per extension. */
    fun detailLines(): List<String> = buildList {
        updated.forEach { add("✓ ${it.name} updated ${it.versionText}") }
        failed.forEach {
            val kept = if (it.fromVersion != null && it.fromVersion >= 0) {
                " The installed v${it.fromVersion} is still in use."
            } else ""
            add("✗ ${it.name} ${it.versionText} failed:\n   ${it.error ?: "unknown error"}$kept")
        }
        notChecked.forEach { (name, reason) -> add("! ${name}: $reason") }
        upToDate.forEach { (name, version) ->
            add("• $name${version?.takeIf { it >= 0 }?.let { " v$it" } ?: ""} is up to date")
        }
        if (installedCount == 0) add("No extensions are installed yet. Open a repository below to install one.")
        repositoryErrors.distinct().forEach { add("! Repository: $it") }
    }
}

/** Persisted outcome of the last update pass (manual or automatic), shown in Settings. */
data class PluginUpdateStatus(
    @JsonProperty("checkedAt") val checkedAt: Long,
    @JsonProperty("summary") val summary: String,
    @JsonProperty("failed") val failed: Boolean,
    @JsonProperty("automatic") val automatic: Boolean,
)
