package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import com.kurobello.tallybook.core.data.export.MovimientoCsvLabels
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.ThemeMode
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileAccount
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileActions
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileExport
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileGuestErase
import com.kurobello.tallybook.feature.profile.viewmodel.ProfilePreferences
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileSetting
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileSettings
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileSheetKind
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileUiState
import kotlin.time.Instant

internal val PREVIEW_NOW = Instant.parse("2027-01-15T08:00:00Z")

private val previewPreferences =
    ProfilePreferences.Ready(
        ProfileSettings(Moneda.COP, AppPreferences(ThemeMode.SYSTEM, AppLocale.ES))
    )

@Preview
@Composable
internal fun ProfileLightPreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            canReportProblem = true,
            account = ProfileAccount.Guest(canLink = true),
        ),
        dark = false,
    )

private val guestEraseOffered = ProfileGuestErase(isOffered = true)

@Preview
@Composable
internal fun ProfileGuestEraseEntryPreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            account = ProfileAccount.Guest(canLink = true),
            guestErase = guestEraseOffered,
        ),
        dark = false,
    )

@Preview
@Composable
internal fun GuestEraseDialogLightPreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            account = ProfileAccount.Guest(canLink = true),
            guestErase = guestEraseOffered.copy(isConfirming = true),
        ),
        dark = false,
    )

@Preview
@Composable
internal fun GuestEraseDialogDarkNoAccountsPreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            account = ProfileAccount.Guest(canLink = true),
            guestErase = guestEraseOffered.copy(isConfirming = true, phoneHoldsAccounts = false),
        ),
        dark = true,
    )

@Preview
@Composable
internal fun GuestEraseDialogLargeTextPreview() {
  val density = LocalDensity.current
  CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale = 2f)) {
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            account = ProfileAccount.Guest(canLink = true),
            guestErase = guestEraseOffered.copy(isConfirming = true),
        ),
        dark = false,
    )
  }
}

@Preview
@Composable
internal fun ProfileDarkPreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            appVersion = "1.0",
            canReportProblem = true,
            account = ProfileAccount.Google("person@example.com"),
        ),
        dark = true,
    )

@Preview
@Composable
internal fun ProfileFailuresPreview() =
    ProfilePreview(
        ProfileUiState(
            previewPreferences,
            failedWrite = ProfileSetting.THEME,
            export = ProfileExport.FAILED,
            appVersion = "1.0",
        ),
        dark = false,
    )

@Preview
@Composable
internal fun ProfileUnavailablePreview() =
    ProfilePreview(ProfileUiState(ProfilePreferences.Unavailable), dark = false)

@Preview
@Composable
internal fun LanguageOptionsPreview() {
  TallybookTheme(darkTheme = false) {
    PreferenceOptionContent("Idioma", "", languageOptions(), AppLocale.EN, onSelect = {})
  }
}

@Composable
private fun ProfilePreview(uiState: ProfileUiState, dark: Boolean) {
  TallybookTheme(darkTheme = dark) {
    ProfileScreen(
        uiState,
        PreviewProfileActions,
        {},
        TallybookTheme.spacing.space0,
        AccountEntries(),
        PREVIEW_NOW,
    )
  }
}

@Suppress("TooManyFunctions")
internal object PreviewProfileActions : ProfileActions {
  override fun onOpenSheet(kind: ProfileSheetKind) = false

  override fun onDismissSheet() = Unit

  override fun onSheetHidden() = Unit

  override fun onSelectCurrency(moneda: Moneda) = Unit

  override fun onSelectLanguage(appLocale: AppLocale?) = Unit

  override fun onSelectTheme(themeMode: ThemeMode) = Unit

  override fun onErrorReportsChanged(enabled: Boolean) = Unit

  override fun onProblemReportMessageChanged(message: String) = Unit

  override fun onProblemReportEmailChanged(email: String) = Unit

  override fun onProblemReportEmailLeft() = Unit

  override fun onSendProblemReport() = Unit

  override fun onExport(labels: MovimientoCsvLabels) = Unit

  override fun onRetry() = Unit

  override fun onSignOut() = Unit

  override fun onGuestEraseRequested() = Unit

  override fun onGuestEraseConfirmed() = Unit

  override fun onGuestEraseDismissed() = Unit

  override fun onBackUpNow() = Unit

  override fun onReconnect() = Unit

  override fun onFreeUpSpace() = Unit

  override fun onOpenStore() = Unit
}
