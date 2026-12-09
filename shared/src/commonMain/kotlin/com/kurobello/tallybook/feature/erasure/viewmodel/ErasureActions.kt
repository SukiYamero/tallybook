package com.kurobello.tallybook.feature.erasure.viewmodel

import androidx.compose.runtime.Stable

@Stable
internal interface ErasureActions {
  /** Opens the confirmation for the linked account's erasure; nothing is erased yet. */
  fun start()

  /** Moves from the confirmation to the final question. */
  fun continueToFinal()

  /** Closes the confirmation, or returns from the final question to it. */
  fun cancel()

  /** Confirms the final question: asks the person to authenticate, then erases. */
  fun confirm()

  /** Closes the outcome message. */
  fun dismissResult()

  /** Authenticates the owner and resumes the unfinished erasure of the linked account. */
  fun retry()

  /** Opens the sign-in flow for an unfinished erasure of an account that is not the linked one. */
  fun signInAsOwner()

  /** "Ahora no": the pending sheet stays closed until the next foreground. */
  fun notNow()
}
