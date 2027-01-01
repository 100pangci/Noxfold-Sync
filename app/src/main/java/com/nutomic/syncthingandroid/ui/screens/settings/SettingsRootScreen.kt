package com.nutomic.syncthingandroid.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ImportExport
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Science
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.EntryProviderScope
import com.nutomic.syncthingandroid.R
import com.nutomic.syncthingandroid.service.SyncthingService
import com.nutomic.syncthingandroid.ui.adaptive.ListDetailPaneContent
import com.nutomic.syncthingandroid.ui.adaptive.ListDetailPaneRole
import com.nutomic.syncthingandroid.ui.LocalServiceTick
import com.nutomic.syncthingandroid.ui.LocalSyncthingService

@OptIn(ExperimentalMaterial3AdaptiveApi::class)
fun EntryProviderScope<SettingsRoute>.settingsRootEntry() {
    entry<SettingsRoute.Root>(metadata = ListDetailSceneStrategy.listPane()) {
        ListDetailPaneContent(ListDetailPaneRole.List) {
            SettingsRootScreen()
        }
    }
}

@Composable
fun SettingsRootScreen() {
    val navigator = LocalSettingsNavigator.current
    val stService = LocalSyncthingService.current
    val stServiceTick = LocalServiceTick.current

    val isSyncthingOptionsEnabled by remember(stService, stServiceTick) {
        derivedStateOf { stService != null && stService.currentState == SyncthingService.State.ACTIVE }
    }

    SettingsScaffold(
        title = stringResource(R.string.settings_title),
    ) {
        item {
            SettingsRootPreference(
                route = SettingsRoute.RunConditions,
                title = stringResource(R.string.run_conditions_title),
                summary = stringResource(R.string.run_conditions_summary),
                onClick = { navigator.navigateToRootDetail(SettingsRoute.RunConditions) },
            )
        }
        item {
            SettingsRootPreference(
                route = SettingsRoute.UserInterface,
                title = stringResource(R.string.category_user_interface),
                onClick = { navigator.navigateToRootDetail(SettingsRoute.UserInterface) },
            )
        }
        item {
            SettingsRootPreference(
                route = SettingsRoute.Behavior,
                title = stringResource(R.string.category_behaviour),
                onClick = { navigator.navigateToRootDetail(SettingsRoute.Behavior) },
            )
        }
        item {
            SettingsRootPreference(
                route = SettingsRoute.SyncthingOptions,
                title = stringResource(R.string.category_syncthing_options),
                summary = stringResource(R.string.category_syncthing_options_summary),
                onClick = { navigator.navigateToRootDetail(SettingsRoute.SyncthingOptions) },
                enabled = isSyncthingOptionsEnabled,
            )
        }
        item {
            SettingsRootPreference(
                route = SettingsRoute.ImportExport,
                title = stringResource(R.string.category_backup),
                onClick = { navigator.navigateToRootDetail(SettingsRoute.ImportExport) },
            )
        }
        item {
            SettingsRootPreference(
                route = SettingsRoute.Troubleshooting,
                title = stringResource(R.string.category_debug),
                onClick = { navigator.navigateToRootDetail(SettingsRoute.Troubleshooting) },
            )
        }
        item {
            SettingsRootPreference(
                route = SettingsRoute.Experimental,
                title = stringResource(R.string.category_experimental),
                onClick = { navigator.navigateToRootDetail(SettingsRoute.Experimental) },
            )
        }
        item {
            SettingsRootPreference(
                route = SettingsRoute.About,
                title = stringResource(R.string.category_about),
                onClick = { navigator.navigateToRootDetail(SettingsRoute.About) },
            )
        }
    }
}

/** A root settings row with a list-detail-only selected state. */
@Composable
private fun SettingsRootPreference(
    route: SettingsRoute,
    title: String,
    onClick: () -> Unit,
    summary: String? = null,
    enabled: Boolean = true,
) {
    val selected = LocalSelectedSettingsRoot.current == route
    val selectedContentColor = MaterialTheme.colorScheme.onSecondaryContainer
    val symbol = when (route) {
        SettingsRoute.RunConditions -> Icons.Outlined.Schedule
        SettingsRoute.UserInterface -> Icons.Outlined.Smartphone
        SettingsRoute.Behavior -> Icons.Outlined.Tune
        SettingsRoute.SyncthingOptions -> Icons.Outlined.Lan
        SettingsRoute.ImportExport -> Icons.Outlined.ImportExport
        SettingsRoute.Troubleshooting -> Icons.Outlined.Terminal
        SettingsRoute.Experimental -> Icons.Outlined.Science
        else -> Icons.Outlined.Info
    }
    val first = route == SettingsRoute.RunConditions || route == SettingsRoute.SyncthingOptions ||
        route == SettingsRoute.Troubleshooting
    val last = route == SettingsRoute.Behavior || route == SettingsRoute.ImportExport ||
        route == SettingsRoute.About
    val top = if (first) 20.dp else 4.dp
    val bottom = if (last) 20.dp else 4.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .padding(top = if (first) 12.dp else 2.dp)
            .clip(RoundedCornerShape(top, top, bottom, bottom))
            .background(
                if (selected) MaterialTheme.colorScheme.secondaryContainer
                else MaterialTheme.colorScheme.surfaceContainerLow
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 16.dp)
            .alpha(if (enabled) 1f else com.nutomic.syncthingandroid.ui.theme.DISABLED_ALPHA),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            symbol, contentDescription = null,
            tint = if (selected) selectedContentColor else MaterialTheme.colorScheme.primary,
        )
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = if (selected) selectedContentColor else Color.Unspecified,
            )
            if (summary != null) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (selected) selectedContentColor else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Icon(
            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
