package com.kurobello.tallybook.feature.onboarding.viewmodel

import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccount

/** Where the flow was opened from: first launch records a guest choice, Profile just closes. */
enum class OnboardingEntry {
  FirstLaunch,
  Profile,
}

/** The one thing the flow is waiting for; the screen takes no other action meanwhile. */
internal enum class OnboardingTask {
  ChoosingAccount,
  ConnectingDrive,
  SavingGuestChoice,
}

internal sealed interface OnboardingUiState {
  val task: OnboardingTask?
  val error: GoogleAccessError?
  val isBusy: Boolean
    get() = task != null

  /** From Profile while the remembered account is read: no screen is chosen yet. */
  data object RestoringAccount : OnboardingUiState {
    override val task: OnboardingTask? = null
    override val error: GoogleAccessError? = null
  }

  data class Welcome(
      override val task: OnboardingTask? = null,
      override val error: GoogleAccessError? = null,
  ) : OnboardingUiState

  data class DriveAccess(
      val account: GoogleAccount,
      override val task: OnboardingTask? = null,
      override val error: GoogleAccessError? = null,
      /** An earlier erase of this account finished in the background and was not told yet. */
      val eraseNoticePending: Boolean = false,
      /** Opened on the remembered account, so there is no welcome screen to go back to. */
      val closesOnBack: Boolean = false,
  ) : OnboardingUiState
}

internal sealed interface OnboardingEffect {
  data object Finished : OnboardingEffect
}

internal val OnboardingUiState.blocksExit: Boolean
  get() = this is OnboardingUiState.DriveAccess && eraseNoticePending

internal fun OnboardingUiState.failed(error: GoogleAccessError): OnboardingUiState =
    when (this) {
      is OnboardingUiState.Welcome -> copy(task = null, error = error)
      is OnboardingUiState.DriveAccess -> copy(task = null, error = error)
      is OnboardingUiState.RestoringAccount -> this
    }
