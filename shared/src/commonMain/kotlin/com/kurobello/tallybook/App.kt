package com.kurobello.tallybook

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.DriveConnectedNotice
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereReaction
import com.kurobello.tallybook.core.data.dataset.PendingErasureResumer
import com.kurobello.tallybook.core.data.dataset.SessionForegroundRelay
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.ThemeMode
import com.kurobello.tallybook.core.reporting.ErrorReporting
import com.kurobello.tallybook.core.ui.auth.GoogleAccessHost
import com.kurobello.tallybook.core.ui.component.TallybookLoadingState
import com.kurobello.tallybook.core.ui.component.TallybookRotateNotice
import com.kurobello.tallybook.core.ui.component.TallybookViewportOverlayHost
import com.kurobello.tallybook.core.ui.dataset.DatasetSessionShell
import com.kurobello.tallybook.core.ui.dataset.DatasetTransitionHost
import com.kurobello.tallybook.core.ui.dataset.LocalDatasetScope
import com.kurobello.tallybook.core.ui.dataset.SeedLocalizationEffect
import com.kurobello.tallybook.core.ui.devtools.DevelopmentTools
import com.kurobello.tallybook.core.ui.feedback.LocalAppModalCover
import com.kurobello.tallybook.core.ui.locale.ProvideAppLocale
import com.kurobello.tallybook.core.ui.navigation.Destination
import com.kurobello.tallybook.core.ui.navigation.Home
import com.kurobello.tallybook.core.ui.navigation.TallybookNavHost
import com.kurobello.tallybook.core.ui.navigation.UiCatalog
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.association.ui.AssociationSheetHost
import com.kurobello.tallybook.feature.association.ui.LocalAssociationOfferEntry
import com.kurobello.tallybook.feature.association.viewmodel.AssociationViewModel
import com.kurobello.tallybook.feature.erasure.ui.ErasedElsewhereNoticeHost
import com.kurobello.tallybook.feature.erasure.ui.ErasureDialogHost
import com.kurobello.tallybook.feature.erasure.ui.LocalErasureEntry
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasedElsewhereNoticeViewModel
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureViewModel
import com.kurobello.tallybook.feature.guesterase.ui.GuestEraseDialogHost
import com.kurobello.tallybook.feature.guesterase.ui.LocalGuestEraseEntry
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseViewModel
import com.kurobello.tallybook.feature.onboarding.ui.OnboardingRoute
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingEntry
import com.kurobello.tallybook.feature.sync.ui.BackupsMissingSheetHost
import com.kurobello.tallybook.feature.sync.ui.LocalBackupsMissingEntry
import com.kurobello.tallybook.feature.sync.ui.LocalWholeCopyChoiceEntry
import com.kurobello.tallybook.feature.sync.ui.WholeCopyChoiceSheetHost
import com.kurobello.tallybook.feature.sync.viewmodel.BackupsMissingViewModel
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyChoiceViewModel
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.loading

/** [onThemeModeChanged] lets the platform entry align system chrome with the in-app theme. */
@Composable
fun App(
    launchMode: AppLaunchMode = AppLaunchMode.Standard,
    developmentTools: DevelopmentTools? = null,
    onThemeModeChanged: (ThemeMode) -> Unit = {},
) {
  GoogleAccessHost()
  val transitions: DatasetTransitions = koinInject()
  val sessionForeground: SessionForegroundRelay = koinInject()
  val pendingErasure: PendingErasureResumer = koinInject()
  LaunchedEffect(transitions) { transitions.start() }
  LaunchedEffect(pendingErasure) { pendingErasure.start() }
  LaunchedEffect(sessionForeground) { sessionForeground.start() }
  val display: AppDisplayViewModel = koinViewModel()
  val settings by display.settings.collectAsStateWithLifecycle()
  val resolved = settings
  if (resolved == null) {
    TallybookTheme {}
    return
  }
  val currentOnThemeModeChanged by rememberUpdatedState(onThemeModeChanged)
  LaunchedEffect(resolved.themeMode) { currentOnThemeModeChanged(resolved.themeMode) }
  ProvideAppLocale(resolved.appLocale?.languageTag) {
    TallybookTheme(darkTheme = resolved.themeMode.isDark(isSystemInDarkTheme())) {
      TallybookViewportOverlayHost {
        val viewModel: AppStartupViewModel = koinViewModel()
        val association: AssociationViewModel = koinViewModel()
        val backupsMissing: BackupsMissingViewModel = koinViewModel()
        val wholeCopyChoice: WholeCopyChoiceViewModel = koinViewModel()
        val guestErase: GuestEraseViewModel = koinViewModel()
        val erasure: ErasureViewModel = koinViewModel()
        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
        // Not lifecycle-aware: the first frame after a restart must already show the latest state.
        val transitionState by transitions.state.collectAsState()
        DatasetTransitionHost(
            state = transitionState,
            onRetrySelection = transitions::retrySelection,
        ) {
          CompositionLocalProvider(
              LocalAssociationOfferEntry provides association,
              LocalBackupsMissingEntry provides backupsMissing,
              LocalWholeCopyChoiceEntry provides wholeCopyChoice,
              LocalGuestEraseEntry provides guestErase,
              LocalErasureEntry provides erasure,
              LocalAppModalCover provides isCoveredByAppModal(transitionState),
          ) {
            AppStartupContent(
                uiState = uiState,
                launchMode = launchMode,
                developmentTools = developmentTools,
                appLocale = resolved.appLocale,
            )
          }
          AssociationSheetHost(association)
          BackupsMissingSheetHost(backupsMissing)
          WholeCopyChoiceSheetHost(wholeCopyChoice)
          GuestEraseDialogHost(guestErase)
          ErasureDialogHost(erasure)
          ErasedElsewhereHost(onboarding = uiState == AppStartupUiState.Onboarding)
        }
        TallybookRotateNotice()
      }
    }
  }
}

@Composable
private fun ErasedElsewhereHost(onboarding: Boolean) {
  val reaction: ErasedElsewhereReaction = koinInject()
  ErasedElsewhereNoticeHost(
      viewModel = koinViewModel<ErasedElsewhereNoticeViewModel>(),
      onboarding = onboarding,
      failures = reaction.failures,
      onRetry = reaction::retry,
  )
}

private fun ThemeMode.isDark(systemDark: Boolean): Boolean =
    when (this) {
      ThemeMode.SYSTEM -> systemDark
      ThemeMode.LIGHT -> false
      ThemeMode.DARK -> true
    }

@Composable
private fun AppStartupContent(
    uiState: AppStartupUiState,
    launchMode: AppLaunchMode,
    developmentTools: DevelopmentTools?,
    appLocale: AppLocale?,
) {
  val reporting: ErrorReporting = koinInject()
  val datasets: ActiveDatasetController = koinInject()
  val driveConnected: DriveConnectedNotice = koinInject()
  when (uiState) {
    AppStartupUiState.Initializing -> StartupLoading()
    AppStartupUiState.Onboarding ->
        OnboardingRoute(entry = OnboardingEntry.FirstLaunch, onFinished = {})
    is AppStartupUiState.Ready ->
        DatasetSessionShell(
            controller = datasets,
            sessionKey = uiState.sessionKey,
            loading = { StartupLoading() },
        ) {
          SeedLocalizationEffect(
              koinInject(scope = LocalDatasetScope.current),
              appLocale,
              uiState.sessionKey,
          )
          TallybookNavHost(
              startDestination = startDestinationFor(launchMode),
              developmentTools = developmentTools,
              onNavigated = reporting::navigated,
              driveConnected = driveConnected.due,
          )
        }
  }
}

internal fun startDestinationFor(launchMode: AppLaunchMode): Destination =
    when (launchMode) {
      AppLaunchMode.Standard -> Home
      AppLaunchMode.UiCatalog -> UiCatalog
    }

@Composable
private fun StartupLoading() {
  TallybookLoadingState(
      contentDescription = stringResource(Res.string.loading),
      modifier = Modifier.fillMaxSize(),
  )
}
