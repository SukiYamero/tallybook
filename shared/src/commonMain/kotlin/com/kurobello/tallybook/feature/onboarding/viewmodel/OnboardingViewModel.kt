package com.kurobello.tallybook.feature.onboarding.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.DriveConnectedNotice
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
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
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal class OnboardingViewModel(
    private val entry: OnboardingEntry,
    private val accountLinks: AccountLinkRepository,
    private val retained: RetainedDatasetRepository,
    private val network: NetworkMonitor,
    private val driveConnected: DriveConnectedNotice,
    scope: CoroutineScope? = null,
) : ViewModel(), OnboardingActions {

  private val coroutineScope = scope ?: viewModelScope
  private val effectChannel = Channel<OnboardingEffect>(Channel.BUFFERED)
  private var operation: Job? = null
  private var finished = false
  private var acknowledging = false

  val effects: Flow<OnboardingEffect> = effectChannel.receiveAsFlow()

  val uiState: StateFlow<OnboardingUiState>
    field =
        MutableStateFlow(
            when (entry) {
              OnboardingEntry.FirstLaunch -> OnboardingUiState.Welcome()
              OnboardingEntry.Profile -> OnboardingUiState.RestoringAccount
            }
        )

  init {
    if (entry == OnboardingEntry.Profile) restoreSuggestedAccount()
  }

  override fun onContinueWithGoogle() {
    val state = uiState.value as? OnboardingUiState.Welcome ?: return
    if (state.isBusy || finished) return
    uiState.value = OnboardingUiState.Welcome(task = OnboardingTask.ChoosingAccount)
    launchOperation {
      uiState.value =
          when (val result = accountLinks.signIn()) {
            is GoogleAccessResult.Success -> retained.driveAccessFor(result.value)
            is GoogleAccessResult.Failure -> OnboardingUiState.Welcome(error = result.error)
          }
    }
  }

  override fun onUseAnotherAccount() {
    val state = uiState.value as? OnboardingUiState.DriveAccess ?: return
    if (state.isBusy || state.eraseNoticePending || finished) return
    uiState.value = state.copy(task = OnboardingTask.ChoosingAccount, error = null)
    launchOperation {
      uiState.value =
          when (val result = accountLinks.signIn()) {
            is GoogleAccessResult.Success ->
                retained.driveAccessFor(result.value, state.closesOnBack)
            is GoogleAccessResult.Failure ->
                state.copy(error = result.error.takeIf { it != GoogleAccessError.Cancelled })
          }
    }
  }

  private fun restoreSuggestedAccount() = launchOperation {
    val suggested = accountLinks.suggestedAccount()
    uiState.value =
        if (suggested == null) OnboardingUiState.Welcome()
        else retained.driveAccessFor(suggested, closesOnBack = true)
  }

  override fun onEraseNoticeUnderstood() {
    val state = uiState.value as? OnboardingUiState.DriveAccess ?: return
    if (!state.eraseNoticePending || acknowledging || finished) return
    acknowledging = true
    // Not `operation`: a new sign-in or Back must not cancel the write halfway.
    coroutineScope.launch {
      try {
        if (retained.acknowledgeEraseCompleted(state.account.subject) is DataOutcome.Success) {
          uiState.update { current ->
            if (current is OnboardingUiState.DriveAccess && current.account == state.account) {
              current.copy(eraseNoticePending = false)
            } else {
              current
            }
          }
        }
      } finally {
        acknowledging = false
      }
    }
  }

  override fun onAllowDrive() {
    val state = uiState.value as? OnboardingUiState.DriveAccess ?: return
    if (state.isBusy || state.eraseNoticePending || finished) return
    uiState.value = state.copy(task = OnboardingTask.ConnectingDrive, error = null)
    driveConnected.expect(state.account.subject)
    launchOperation {
      when (val result = accountLinks.connectDrive(state.account)) {
        is GoogleAccessResult.Success -> finish()
        is GoogleAccessResult.Failure -> {
          driveConnected.forget()
          uiState.value = state.copy(error = network.refusalFor(result.error))
        }
      }
    }
  }

  override fun onSkip() {
    val state = uiState.value
    if (state.isBusy || state.blocksExit || finished) return
    when (state) {
      is OnboardingUiState.RestoringAccount -> Unit
      is OnboardingUiState.Welcome ->
          if (entry == OnboardingEntry.Profile) {
            finish()
          } else {
            decline(state.copy(task = OnboardingTask.SavingGuestChoice, error = null))
          }
      is OnboardingUiState.DriveAccess ->
          decline(state.copy(task = OnboardingTask.SavingGuestChoice, error = null))
    }
  }

  // From Profile the person is a guest already: a suggestion that cannot be stored is no reason to
  // keep them here.
  private fun decline(saving: OnboardingUiState) {
    uiState.value = saving
    val account = (saving as? OnboardingUiState.DriveAccess)?.account
    launchOperation {
      val isSaved =
          if (entry == OnboardingEntry.Profile) {
            account?.let { accountLinks.suggestAccount(it) }
            true
          } else {
            accountLinks.continueAsGuest(account) is DataOutcome.Success
          }
      if (isSaved) finish() else uiState.value = saving.failed(GoogleAccessError.LocalStorage)
    }
  }

  override fun onBack() {
    val state = uiState.value
    if (finished || state.blocksExit) return
    when (state) {
      is OnboardingUiState.DriveAccess -> {
        operation?.cancel()
        driveConnected.forget()
        if (state.closesOnBack) finish() else uiState.value = OnboardingUiState.Welcome()
      }
      is OnboardingUiState.Welcome -> if (entry == OnboardingEntry.Profile) finish()
      is OnboardingUiState.RestoringAccount -> finish()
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
}
