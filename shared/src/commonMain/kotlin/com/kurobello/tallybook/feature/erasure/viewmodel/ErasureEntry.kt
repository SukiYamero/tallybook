package com.kurobello.tallybook.feature.erasure.viewmodel

import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What a screen inside a dataset session (Profile) needs to start or finish an erasure. */
@Stable
internal interface ErasureEntry {
  /** Every account whose Google erasure is unfinished. */
  val pending: StateFlow<List<PendingErase>>

  /** Opens the confirmation of the linked account's erasure. */
  fun start()

  /** Authenticates the owner and resumes the linked account's unfinished erasure. */
  fun retry()

  /** Signs out so the person can sign in with the account that owns an unfinished erasure. */
  fun signInAsOwner()
}

internal object NoErasure : ErasureEntry {
  override val pending: StateFlow<List<PendingErase>> = MutableStateFlow(emptyList())

  override fun start() = Unit

  override fun retry() = Unit

  override fun signInAsOwner() = Unit
}
