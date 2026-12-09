package com.kurobello.tallybook.feature.sync.viewmodel

import androidx.compose.runtime.Stable

@Stable
internal interface BackupsMissingActions {
  /** "Volver a respaldar": closes the sheet and uploads a fresh base. */
  fun onBackUpAgain()

  /** "No por ahora" and every other way to close the sheet; nothing changes. */
  fun onNotNow()

  /** "Borrar de este teléfono": asks the second question; nothing is erased yet. */
  fun onAskErase()

  /** Confirms the second question and starts the erase. */
  fun onConfirmErase()

  /** Cancels the second question and returns to the choice. */
  fun onCancelErase()
}
