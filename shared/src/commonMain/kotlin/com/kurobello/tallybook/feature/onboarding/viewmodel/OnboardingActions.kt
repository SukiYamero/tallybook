package com.kurobello.tallybook.feature.onboarding.viewmodel

import androidx.compose.runtime.Stable

@Stable
internal interface OnboardingActions {
  fun onContinueWithGoogle()

  fun onAllowDrive()

  /** Declines Google for now: guest on first launch, a plain close from Profile. */
  fun onSkip()

  fun onBack()
}
