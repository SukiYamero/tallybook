package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.profile.viewmodel.LocalAccessSetting
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileAccount
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileBackup
import kotlin.time.Duration.Companion.minutes

private val previewStatuses: List<SyncStatus?> =
    listOf(
        SyncStatus.UpToDate(PREVIEW_NOW - 5.minutes),
        SyncStatus.Pending,
        SyncStatus.BackingUp,
        SyncStatus.Converging,
        SyncStatus.ConvergenceBlocked,
        SyncStatus.ConsentRequired,
        SyncStatus.Failed("upload", retryable = true),
        SyncStatus.Failed("local", retryable = false),
        SyncStatus.Offline,
        SyncStatus.UpdateRequired,
        SyncStatus.ChoiceRequired,
        SyncStatus.BackupsMissing,
        SyncStatus.TooLarge,
        SyncStatus.CouldNotVerify,
        SyncStatus.CheckDate,
        SyncStatus.DriveFull,
        null,
    )

@Preview @Composable internal fun BackupStatusesLightPreview() = BackupStatusesPreview(dark = false)

@Preview @Composable internal fun BackupStatusesDarkPreview() = BackupStatusesPreview(dark = true)

@Composable
private fun BackupStatusesPreview(dark: Boolean) {
  TallybookTheme(darkTheme = dark) {
    Column(
        modifier =
            Modifier.background(TallybookTheme.colors.surface.deep)
                .padding(TallybookTheme.spacing.space16),
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
    ) {
      previewStatuses.forEach { status ->
        AccountCard(
            account = ProfileAccount.Google("person@example.com"),
            backup = ProfileBackup(status = status),
            localAccess = LocalAccessSetting.Ready(enabled = false),
            now = PREVIEW_NOW,
            entries =
                AccountEntries(
                    backupsMissing = {},
                    association = {}.takeIf { status == null },
                    choice = {},
                ),
            backupActions = PreviewProfileActions,
            onLink = {},
            onSignOut = {},
            onLocalAccessChanged = {},
            onRetryLocalAccess = {},
        )
      }
    }
  }
}
