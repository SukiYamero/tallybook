package com.kurobello.tallybook.feature.sync.viewmodel

import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

@Stable
internal interface WholeCopyChoiceActions {
  /** "Conservar este teléfono": nothing is lost or removed, so it asks nothing more. */
  fun onKeepThisPhone()

  /** "Usar la copia de Google Drive": asks the second question; nothing is replaced yet. */
  fun onAskUseDrive()

  /** Confirms the second question and replaces this phone's copy. */
  fun onConfirmUseDrive()

  /** Cancels the second question and returns to the comparison. */
  fun onCancelUseDrive()

  /** Reads both copies again after an error; nothing was changed. */
  fun onRetry()

  /** "Ahora no" and every other way to close the sheet; nothing changes. */
  fun onNotNow()
}

/** What a screen needs to let the person reopen the choice they closed with "Ahora no". */
@Stable
internal interface WholeCopyChoiceEntry {
  /** Whether the dataset is currently paused for the whole-copy choice. */
  val isAvailable: StateFlow<Boolean>

  /** Shows the choice again; does nothing while the dataset is not paused for it. */
  fun onOpen()
}

internal object NoWholeCopyChoice : WholeCopyChoiceEntry {
  override val isAvailable: StateFlow<Boolean> = MutableStateFlow(false)

  override fun onOpen() = Unit
}
