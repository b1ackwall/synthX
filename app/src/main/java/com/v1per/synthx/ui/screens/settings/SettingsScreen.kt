package com.v1per.synthx.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.viewmodel.compose.viewModel
import com.v1per.synthx.BuildConfig
import com.v1per.synthx.R
import com.v1per.synthx.ui.components.SettingsDetailScaffold
import com.v1per.synthx.ui.theme.Accent
import com.v1per.synthx.ui.theme.Background
import com.v1per.synthx.ui.theme.Hairline
import com.v1per.synthx.ui.theme.Spacing
import com.v1per.synthx.ui.theme.Strokes
import com.v1per.synthx.ui.theme.SynthXTheme
import com.v1per.synthx.ui.theme.TextPrimary
import com.v1per.synthx.ui.theme.TextTertiary

@Composable
fun SettingsScreen(
    topBar: @Composable () -> Unit,
    onLibraryManagementClick: () -> Unit,
    onBackupsAndRestoreClick: () -> Unit,
    onSxmicClick: () -> Unit,
    onDeveloperSettingsClick: () -> Unit,
) {
    // Settings owns no state of its own yet — the ViewModel is instantiated to keep the
    // one-ViewModel-per-screen wiring in place for the next setting that lands here.
    viewModel<SettingsViewModel>(factory = SettingsViewModel.Factory())

    SettingsDetailScaffold(topBar = topBar) {
        SettingsScreenContent(
            onLibraryManagementClick = onLibraryManagementClick,
            onBackupsAndRestoreClick = onBackupsAndRestoreClick,
            onSxmicClick = onSxmicClick,
            onDeveloperSettingsClick = onDeveloperSettingsClick,
        )
    }
}

@Composable
private fun SettingsScreenContent(
    onLibraryManagementClick: () -> Unit,
    onBackupsAndRestoreClick: () -> Unit,
    onSxmicClick: () -> Unit,
    onDeveloperSettingsClick: () -> Unit,
) {
    Column {
        SettingsRow(
            title = stringResource(R.string.settings_library_management),
            onClick = onLibraryManagementClick,
        )
        SettingsRow(
            title = stringResource(R.string.settings_backups_and_restore),
            onClick = onBackupsAndRestoreClick,
        )
        // sXmic pairing talks to the PC over the local network, and only debug builds hold the INTERNET and
        // ACCESS_LOCAL_NETWORK permissions (src/debug/AndroidManifest.xml), so the entry is debug-only like
        // Developer Settings below. To widen it, move both permissions to src/main/AndroidManifest.xml and drop
        // this gate.
        if (BuildConfig.DEBUG) {
            SettingsRow(
                title = stringResource(R.string.settings_sxmic),
                onClick = onSxmicClick,
            )
        }
        // Developer Settings exposes a debug-only root library organization check
        // that must never be reachable in a signed production
        // build. Recorded decision: gate the entry point on BuildConfig.DEBUG rather
        // than relying on nobody tapping it — this is the only place the screen is reachable
        // from, so hiding the row is sufficient to keep it off production.
        if (BuildConfig.DEBUG) {
            SettingsRow(
                title = stringResource(R.string.settings_developer_settings),
                onClick = onDeveloperSettingsClick,
            )
        }
    }
}

@Composable
internal fun SettingsRow(title: String, enabled: Boolean = true, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }

    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(
                    enabled = enabled,
                    interactionSource = interactionSource,
                    indication = ripple(color = Accent),
                    onClick = onClick,
                )
                .padding(horizontal = Spacing.HorizontalPadding, vertical = Spacing.md),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = TextPrimary,
                modifier = Modifier
                    .weight(1f)
                    .padding(end = Spacing.md),
            )
            Icon(
                imageVector = Icons.Default.ChevronRight,
                contentDescription = null,
                tint = TextTertiary,
            )
        }
        HorizontalDivider(
            thickness = Strokes.Hairline,
            color = Hairline,
        )
    }
}

@Preview(name = "Settings", showBackground = true)
@Composable
private fun SettingsScreenPreview() {
    SynthXTheme {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Background,
        ) {
            SettingsScreenContent(
                onLibraryManagementClick = {},
                onBackupsAndRestoreClick = {},
                onSxmicClick = {},
                onDeveloperSettingsClick = {},
            )
        }
    }
}
