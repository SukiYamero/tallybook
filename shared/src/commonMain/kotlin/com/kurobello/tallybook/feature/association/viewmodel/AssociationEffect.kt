package com.kurobello.tallybook.feature.association.viewmodel

/** One-shot work the sheet host does on the platform for the view model. */
internal sealed interface AssociationEffect {
  /** Opens [uri]; [fallbackUri] is tried when the first cannot be opened. */
  data class OpenUri(val uri: String, val fallbackUri: String? = null) : AssociationEffect
}
