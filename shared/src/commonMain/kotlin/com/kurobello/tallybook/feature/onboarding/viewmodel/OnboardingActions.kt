package com.kurobello.tallybook.feature.onboarding.viewmodel

import androidx.compose.runtime.Stable

@Stable
internal interface OnboardingActions {
  fun onContinueWithGoogle()

  fun onAllowDrive()

  /** Opens the account picker from the Drive screen; cancelling keeps the current account. */
  fun onUseAnotherAccount()

  /** Declines Google for now and remembers the account: guest at first launch, a close later. */
  fun onSkip()

  fun onBack()

  /** Dismisses the notice that an erase of this account finished in the background. */
  fun onEraseNoticeUnderstood()
}
