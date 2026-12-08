package com.kurobello.tallybook.feature.onboarding.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

internal class OnboardingViewModel(
    private val entry: OnboardingEntry,
    private val accountLinks: AccountLinkRepository,
    scope: CoroutineScope? = null,
) : ViewModel(), OnboardingActions {

  private val coroutineScope = scope ?: viewModelScope
  private val effectChannel = Channel<OnboardingEffect>(Channel.BUFFERED)
  private var operation: Job? = null
  private var finished = false

  val effects: Flow<OnboardingEffect> = effectChannel.receiveAsFlow()

  val uiState: StateFlow<OnboardingUiState>
    field = MutableStateFlow<OnboardingUiState>(OnboardingUiState.Welcome())

  override fun onContinueWithGoogle() {
    val state = uiState.value as? OnboardingUiState.Welcome ?: return
    if (state.isBusy || finished) return
    uiState.value = OnboardingUiState.Welcome(isBusy = true)
    launchOperation {
      uiState.value =
          when (val result = accountLinks.signIn()) {
            is GoogleAccessResult.Success -> OnboardingUiState.DriveAccess(result.value)
            is GoogleAccessResult.Failure -> OnboardingUiState.Welcome(error = result.error)
          }
    }
  }

  override fun onAllowDrive() {
    val state = uiState.value as? OnboardingUiState.DriveAccess ?: return
    if (state.isBusy || finished) return
    uiState.value = state.copy(isBusy = true, error = null)
    launchOperation {
      when (val result = accountLinks.connectDrive(state.account)) {
        is GoogleAccessResult.Success -> finish()
        is GoogleAccessResult.Failure -> uiState.value = state.copy(error = result.error)
      }
    }
  }

  override fun onSkip() {
    val state = uiState.value
    if (state.isBusy || finished) return
    if (entry == OnboardingEntry.Profile) {
      finish()
      return
    }
    uiState.value = setBusy(state)
    launchOperation {
      when (accountLinks.continueAsGuest()) {
        is DataOutcome.Success -> finish()
        is DataOutcome.Failure -> uiState.value = setError(state, GoogleAccessError.LocalStorage)
      }
    }
  }

  override fun onBack() {
    if (finished) return
    when (uiState.value) {
      is OnboardingUiState.DriveAccess -> {
        operation?.cancel()
        uiState.value = OnboardingUiState.Welcome()
      }
      is OnboardingUiState.Welcome -> if (entry == OnboardingEntry.Profile) finish()
    }
  }

  private fun launchOperation(block: suspend () -> Unit) {
    operation?.cancel()
    operation = coroutineScope.launch { block() }
  }

  private fun finish() {
    finished = true
    operation?.cancel()
    effectChannel.trySend(OnboardingEffect.Finished)
  }

  private fun setBusy(state: OnboardingUiState): OnboardingUiState =
      when (state) {
        is OnboardingUiState.Welcome -> state.copy(isBusy = true, error = null)
        is OnboardingUiState.DriveAccess -> state.copy(isBusy = true, error = null)
      }

  private fun setError(state: OnboardingUiState, error: GoogleAccessError): OnboardingUiState =
      when (state) {
        is OnboardingUiState.Welcome -> state.copy(isBusy = false, error = error)
        is OnboardingUiState.DriveAccess -> state.copy(isBusy = false, error = error)
      }
}
