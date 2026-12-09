package com.kurobello.tallybook.feature.erasure.viewmodel

import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What a screen inside a dataset session (Profile) needs to start an erasure. */
@Stable
internal interface ErasureEntry {
  /** The erasure needs the network, so the entry is an action only while this is `true`. */
  val available: StateFlow<Boolean>

  /** Opens the first question of the linked account's erasure; a no-op while offline. */
  fun start()
}

internal object NoErasure : ErasureEntry {
  override val available: StateFlow<Boolean> = MutableStateFlow(false)

  override fun start() = Unit
}
