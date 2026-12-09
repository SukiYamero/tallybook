package com.kurobello.tallybook

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.ThemeMode
import com.kurobello.tallybook.core.reporting.ErrorReporting
import com.kurobello.tallybook.core.ui.auth.GoogleAccessHost
import com.kurobello.tallybook.core.ui.component.TallybookLoadingState
import com.kurobello.tallybook.core.ui.component.TallybookRotateNotice
import com.kurobello.tallybook.core.ui.component.TallybookViewportOverlayHost
import com.kurobello.tallybook.core.ui.dataset.DatasetSessionShell
import com.kurobello.tallybook.core.ui.dataset.LocalDatasetScope
import com.kurobello.tallybook.core.ui.dataset.SeedLocalizationEffect
import com.kurobello.tallybook.core.ui.locale.ProvideAppLocale
import com.kurobello.tallybook.core.ui.navigation.Destination
import com.kurobello.tallybook.core.ui.navigation.Home
import com.kurobello.tallybook.core.ui.navigation.TallybookNavHost
import com.kurobello.tallybook.core.ui.navigation.UiCatalog
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.onboarding.ui.OnboardingRoute
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingEntry
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.koinViewModel
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.loading
import tallybook.shared.generated.resources.retry
import tallybook.shared.generated.resources.startup_error_body
import tallybook.shared.generated.resources.startup_error_title

/** [onThemeModeChanged] lets the platform entry align system chrome with the in-app theme. */
@Composable
fun App(
    launchMode: AppLaunchMode = AppLaunchMode.Standard,
    developmentToolsEnabled: Boolean = false,
    onThemeModeChanged: (ThemeMode) -> Unit = {},
) {
  GoogleAccessHost()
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
        val uiState by viewModel.uiState.collectAsStateWithLifecycle()
        AppStartupContent(
            uiState = uiState,
            launchMode = launchMode,
            developmentToolsEnabled = developmentToolsEnabled,
            onRetry = viewModel::onRetry,
            appLocale = resolved.appLocale,
        )
        TallybookRotateNotice()
      }
    }
  }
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
    developmentToolsEnabled: Boolean,
    onRetry: () -> Unit,
    appLocale: AppLocale?,
) {
  val reporting: ErrorReporting = koinInject()
  val datasets: ActiveDatasetController = koinInject()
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
              developmentToolsEnabled = developmentToolsEnabled,
              onNavigated = reporting::navigated,
          )
        }
    AppStartupUiState.Error -> StartupError(onRetry)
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

@Composable
private fun StartupError(onRetry: () -> Unit) {
  Column(
      modifier = Modifier.fillMaxSize(),
      horizontalAlignment = Alignment.CenterHorizontally,
      verticalArrangement = Arrangement.Center,
  ) {
    Text(
        text = stringResource(Res.string.startup_error_title),
        style = MaterialTheme.typography.titleLarge,
    )
    Text(text = stringResource(Res.string.startup_error_body))
    Button(onClick = onRetry) { Text(stringResource(Res.string.retry)) }
  }
}
