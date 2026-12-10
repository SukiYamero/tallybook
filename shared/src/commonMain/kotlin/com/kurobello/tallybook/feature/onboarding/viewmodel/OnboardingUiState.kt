package com.kurobello.tallybook.feature.onboarding.viewmodel

import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccount

/** Where the flow was opened from: first launch records a guest choice, Profile just closes. */
enum class OnboardingEntry {
  FirstLaunch,
  Profile,
}

internal sealed interface OnboardingUiState {
  val isBusy: Boolean
  val error: GoogleAccessError?

  data class Welcome(
      override val isBusy: Boolean = false,
      override val error: GoogleAccessError? = null,
  ) : OnboardingUiState

  data class DriveAccess(
      val account: GoogleAccount,
      override val isBusy: Boolean = false,
      override val error: GoogleAccessError? = null,
      /** An earlier erase of this account finished in the background and was not told yet. */
      val eraseNoticePending: Boolean = false,
  ) : OnboardingUiState
}

internal sealed interface OnboardingEffect {
  data object Finished : OnboardingEffect
}
