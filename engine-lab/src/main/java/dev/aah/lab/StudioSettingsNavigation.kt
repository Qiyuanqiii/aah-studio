package dev.aah.lab

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

private enum class SettingsGroup(val title: Int) {
    APPLICATION(R.string.studio_settings_application),
    MODEL_TOOLS(R.string.studio_settings_model_tools),
    TASKS(R.string.studio_settings_tasks),
    ABOUT(R.string.studio_settings_about),
}

internal enum class SettingsPage(
    val title: Int,
    val symbol: StudioSymbol,
    private val group: SettingsGroup? = null,
    val description: Int? = null,
) {
    ROOT(R.string.studio_settings_title, StudioSymbol.Settings),
    THEME(R.string.studio_settings_theme, StudioSymbol.Palette, SettingsGroup.APPLICATION,
        R.string.studio_settings_theme_description),
    LANGUAGE(R.string.studio_language_title, StudioSymbol.Device, SettingsGroup.APPLICATION,
        R.string.studio_language_summary),
    ACCESSIBILITY(R.string.studio_settings_accessibility, StudioSymbol.Device, SettingsGroup.APPLICATION,
        R.string.studio_settings_accessibility_description),
    MODEL(R.string.studio_settings_model, StudioSymbol.Layers, SettingsGroup.MODEL_TOOLS,
        R.string.studio_settings_model_description),
    PLAN(R.string.studio_settings_plan, StudioSymbol.Chat, SettingsGroup.MODEL_TOOLS,
        R.string.studio_settings_plan_description),
    CONNECTIONS(R.string.studio_settings_connections, StudioSymbol.Link, SettingsGroup.MODEL_TOOLS,
        R.string.studio_settings_connections_description),
    DEVICE_ASSISTANT(R.string.studio_device_assistant_title, StudioSymbol.Device, SettingsGroup.MODEL_TOOLS,
        R.string.studio_device_assistant_summary),
    ENGINE(R.string.studio_settings_engine, StudioSymbol.Terminal, SettingsGroup.TASKS,
        R.string.studio_settings_engine_description),
    APPROVALS(R.string.studio_settings_approvals, StudioSymbol.Shield, SettingsGroup.TASKS,
        R.string.studio_settings_approvals_description),
    GIT(R.string.studio_settings_git, StudioSymbol.Git, SettingsGroup.TASKS,
        R.string.studio_settings_git_description),
    SIGNING(R.string.studio_settings_signing, StudioSymbol.Key, SettingsGroup.TASKS,
        R.string.studio_settings_signing_description),
    LICENSE(R.string.studio_settings_license, StudioSymbol.File, SettingsGroup.ABOUT,
        R.string.studio_settings_license_description),
    ;

    companion object {
        internal fun navigation(allowPlan: Boolean): List<Pair<Int, List<SettingsPage>>> =
            SettingsGroup.entries.map { group ->
                group.title to entries.filter { it.group == group && (it != PLAN || allowPlan) }
            }.filter { it.second.isNotEmpty() }
    }
}

private val StudioThemeMode.settingsThemeLabel: Int get() = when (this) {
    StudioThemeMode.NATIVE -> R.string.studio_settings_theme_native
    StudioThemeMode.LIGHT -> R.string.studio_settings_theme_light
    StudioThemeMode.DARK -> R.string.studio_settings_theme_dark
    StudioThemeMode.MIST -> R.string.studio_settings_theme_mist
    StudioThemeMode.SKETCHBOOK -> R.string.studio_settings_theme_sketchbook
}

@Composable
internal fun StudioSettingsNavigation(
    page: SettingsPage,
    showPlan: Boolean,
    wide: Boolean,
    modifier: Modifier,
    scroll: ScrollState,
    onSelect: (SettingsPage) -> Unit,
) {
    Column(
        modifier.then(if (wide) Modifier.selectableGroup() else Modifier).verticalScroll(scroll).padding(vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SettingsPage.navigation(showPlan).forEachIndexed { index, (title, pages) ->
            if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                color = MaterialTheme.colorScheme.outlineVariant)
            Text(
                stringResource(title),
                Modifier.padding(horizontal = 10.dp).semantics { heading() },
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                pages.forEach { item ->
                    ToolRow(
                        stringResource(item.title), item.symbol, { onSelect(item) },
                        supporting = when {
                            item == SettingsPage.THEME -> stringResource(
                                R.string.studio_settings_theme_summary,
                                stringResource(LocalStudioVisuals.current.mode.settingsThemeLabel),
                                stringResource(R.string.studio_settings_theme_description),
                            )
                            wide -> null
                            else -> item.description?.let { stringResource(it) }
                        },
                        selected = if (wide) page == item else null,
                        selectionRole = Role.Tab,
                    )
                }
            }
        }
    }
}
