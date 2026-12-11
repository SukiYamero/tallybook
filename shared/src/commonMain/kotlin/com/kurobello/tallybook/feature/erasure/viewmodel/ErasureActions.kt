package com.kurobello.tallybook.feature.erasure.viewmodel

import androidx.compose.runtime.Stable

@Stable
internal interface ErasureActions {
  /** Moves from the first question to the final one. */
  fun continueToFinal()

  /** Closes the question that is open; nothing is erased. */
  fun cancel()

  /** Confirms the final question: asks the person to authenticate, then erases. */
  fun confirm()

  /** The person's tap on the failure of the automatic resume. */
  fun retryResume()
}
