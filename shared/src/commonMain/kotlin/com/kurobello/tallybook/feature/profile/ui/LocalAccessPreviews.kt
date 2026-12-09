package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import com.kurobello.tallybook.feature.profile.viewmodel.LocalAccessSetting
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileAccount
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileUiState

@Preview
@Composable
internal fun ProfileSignedOutLightPreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            account = ProfileAccount.SignedOut(canSignIn = true),
            localAccess = LocalAccessSetting.Ready(enabled = true),
        ),
        dark = false,
    )

@Preview
@Composable
internal fun ProfileSignedOutDarkPreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            account = ProfileAccount.SignedOut(canSignIn = true),
            localAccess = LocalAccessSetting.Ready(enabled = true, saveFailed = true),
        ),
        dark = true,
    )

@Preview
@Composable
internal fun ProfileLocalAccessOffLightPreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            account = ProfileAccount.Google("person@example.com"),
            localAccess = LocalAccessSetting.Ready(enabled = false),
        ),
        dark = false,
    )

@Preview
@Composable
internal fun ProfileLocalAccessOnDarkPreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            account = ProfileAccount.Google("person@example.com"),
            localAccess = LocalAccessSetting.Ready(enabled = true, isSaving = true),
        ),
        dark = true,
    )

@Preview
@Composable
internal fun ProfileLocalAccessUnavailablePreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            account = ProfileAccount.SignedOut(canSignIn = true),
            localAccess = LocalAccessSetting.Unavailable,
        ),
        dark = false,
    )
