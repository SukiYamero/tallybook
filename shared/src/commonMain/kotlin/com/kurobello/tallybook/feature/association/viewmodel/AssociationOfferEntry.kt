package com.kurobello.tallybook.feature.association.viewmodel

import androidx.compose.runtime.Stable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What a screen needs to let the person reopen an offer they closed with "Ahora no". */
@Stable
internal interface AssociationOfferEntry {
  /** Whether the open dataset has an association or guest-merge offer to make. */
  val offerAvailable: StateFlow<Boolean>

  /** Shows the offer again, reading Drive first when the offer needs it. */
  fun onOpenOffer()
}

internal object NoAssociationOffer : AssociationOfferEntry {
  override val offerAvailable: StateFlow<Boolean> = MutableStateFlow(false)

  override fun onOpenOffer() = Unit
}
