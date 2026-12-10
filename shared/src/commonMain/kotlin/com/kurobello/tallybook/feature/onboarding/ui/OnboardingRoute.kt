package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.kurobello.tallybook.core.ui.component.TallybookNoticeDialog
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingActions
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingEffect
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingEntry
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingUiState
import com.kurobello.tallybook.feature.onboarding.viewmodel.OnboardingViewModel
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import org.koin.core.parameter.parametersOf
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erase_completed_body
import tallybook.shared.generated.resources.erased_elsewhere_ok
import tallybook.shared.generated.resources.erased_elsewhere_title

@Composable
internal fun OnboardingRoute(
    entry: OnboardingEntry,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
  val viewModel: OnboardingViewModel = koinViewModel(key = entry.name) { parametersOf(entry) }
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val currentOnFinished by rememberUpdatedState(onFinished)
  LaunchedEffect(viewModel, lifecycle) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
      viewModel.effects.collect { effect ->
        when (effect) {
          OnboardingEffect.Finished -> currentOnFinished()
        }
      }
    }
  }
  // First launch leaves Back to the system on Welcome; Profile closes the flow through the VM so a
  // running sign-in is cancelled with it.
  NavigationBackHandler(
      state = rememberNavigationEventState(NavigationEventInfo.None),
      isBackEnabled = uiState is OnboardingUiState.DriveAccess || entry == OnboardingEntry.Profile,
      onBackCompleted = viewModel::onBack,
  )
  OnboardingContent(uiState = uiState, entry = entry, actions = viewModel, modifier = modifier)
}

@Composable
internal fun OnboardingContent(
    uiState: OnboardingUiState,
    entry: OnboardingEntry,
    actions: OnboardingActions,
    modifier: Modifier = Modifier,
) {
  when (uiState) {
    is OnboardingUiState.Welcome ->
        WelcomeScreen(
            state =
                WelcomeUiState(
                    isBusy = uiState.isBusy,
                    error = uiState.error?.let { googleAccessErrorText(it) },
                    offersGuest = entry == OnboardingEntry.FirstLaunch,
                ),
            onContinueWithGoogle = actions::onContinueWithGoogle,
            onSkip = actions::onSkip,
            modifier = modifier,
        )
    is OnboardingUiState.DriveAccess -> {
      DriveAccessScreen(
          state =
              DriveAccessUiState(
                  isBusy = uiState.isBusy,
                  accountEmail = uiState.account.email,
                  error = uiState.error?.let { googleAccessErrorText(it) },
              ),
          onAuthorize = actions::onAllowDrive,
          onSkip = actions::onSkip,
          onBack = actions::onBack,
          modifier = modifier,
      )
      TallybookNoticeDialog(
          visible = uiState.eraseNoticePending,
          title = stringResource(Res.string.erased_elsewhere_title),
          message = stringResource(Res.string.erase_completed_body),
          buttonLabel = stringResource(Res.string.erased_elsewhere_ok),
          onConfirm = actions::onEraseNoticeUnderstood,
      )
    }
  }
}
