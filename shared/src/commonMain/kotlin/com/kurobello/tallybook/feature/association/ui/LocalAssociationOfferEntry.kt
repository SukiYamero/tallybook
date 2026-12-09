package com.kurobello.tallybook.feature.association.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.kurobello.tallybook.feature.association.viewmodel.AssociationOfferEntry
import com.kurobello.tallybook.feature.association.viewmodel.NoAssociationOffer

/**
 * The app-level offer entry for screens inside a dataset session (Profile): the association
 * ViewModel lives in the window, not in a navigation entry, so it is handed down instead of being
 * resolved again.
 */
internal val LocalAssociationOfferEntry =
    staticCompositionLocalOf<AssociationOfferEntry> { NoAssociationOffer }
