package com.kurobello.tallybook.feature.association.viewmodel

import androidx.compose.runtime.Stable

@Stable
internal interface AssociationActions {
  /** Starts the move or merge the sheet offers; a second call while it runs does nothing. */
  fun onConfirm()

  /** "Ahora no" and every other way to close the sheet; nothing is recorded. */
  fun onDismiss()

  /** Reads the account again after [AssociationSheet.InspectFailed]. */
  fun onRetry()
}
