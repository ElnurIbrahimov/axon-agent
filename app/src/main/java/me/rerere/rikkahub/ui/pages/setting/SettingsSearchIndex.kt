package me.rerere.rikkahub.ui.pages.setting

import androidx.annotation.StringRes
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen

/**
 * One searchable entry in the settings search: a [SettingsTree] row, titled as the row is, or a
 * provider pseudo-entry built by the search page.
 */
data class SettingsSearchEntry(
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int? = null,
    @param:StringRes val groupRes: Int,
    val route: Screen,
    /**
     * Literal headline override for entries with no string resource (provider
     * pseudo-entries carry the user's own provider name).
     */
    val titleText: String? = null,
    /**
     * Terms for what lives below the row: "api key", "prompt caching", "webdav". They come from
     * [SettingsRow.searchTerms]; add one there when a page gains a notable sub-setting.
     */
    val extraTerms: List<String> = emptyList(),
    /** A row on the page (a switch, say): the page scrolls to it and pulses it. */
    @param:StringRes val highlightRes: Int? = null,
)

/**
 * The settings search, generated from [SettingsTree]: one entry per row that opens a page,
 * labelled with its group. The assistants page is reached from the home's assistant card rather
 * than from a group row, so it is listed by hand.
 */
fun settingsSearchIndex(developerMode: Boolean): List<SettingsSearchEntry> {
    val assistants = SettingsSearchEntry(
        titleRes = R.string.assistant_page_title,
        descriptionRes = R.string.setting_page_assistant_desc,
        groupRes = R.string.settings,
        route = Screen.Assistant,
    )
    val pages = listOf(assistants) + SettingsTree.flatMap { group ->
        group.rows
            .filter { developerMode || !it.developerOnly }
            .mapNotNull { row ->
                row.route?.let { route ->
                    SettingsSearchEntry(
                        titleRes = row.titleRes,
                        descriptionRes = row.descriptionRes,
                        groupRes = group.titleRes,
                        route = route,
                        extraTerms = row.searchTerms,
                    )
                }
            }
    }
    return pages
}

/**
 * One entry per row inside a page ([settingsRowIndex]), labelled with the page it is on, so a
 * search for a switch lands on the switch. Pages come first in the results.
 */
fun settingsRowEntries(developerMode: Boolean): List<SettingsSearchEntry> {
    val pageRows = SettingsTree.flatMap { it.rows }
        .filter { developerMode || !it.developerOnly }
        .filter { it.route != null }
    return settingsRowIndex.flatMap { (screen, titles) ->
        val page = pageRows.firstOrNull { it.route == screen } ?: return@flatMap emptyList()
        titles.filter { it != page.titleRes }.map { title ->
            SettingsSearchEntry(
                titleRes = title,
                groupRes = page.titleRes,
                route = screen,
                highlightRes = title,
            )
        }
    }
}

/**
 * One pseudo-entry per configured provider: it deep-links to the provider's detail page, so the
 * user's own provider names become searchable. It takes the group label of the providers row, so
 * one result list names that group one way.
 */
fun providerSearchEntries(providers: List<ProviderSetting>): List<SettingsSearchEntry> {
    val groupRes = SettingsTree.firstOrNull { group -> group.rows.any { it.route == Screen.SettingProvider } }
        ?.titleRes ?: R.string.setting_group_models
    return providers.map { provider ->
        SettingsSearchEntry(
            titleRes = R.string.setting_page_providers,
            titleText = provider.name,
            groupRes = groupRes,
            route = Screen.SettingProviderDetail(provider.id.toString()),
            extraTerms = listOf("provider", "api key"),
        )
    }
}
