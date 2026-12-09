package com.kurobello.tallybook.feature.profile.viewmodel

import com.kurobello.tallybook.core.data.dataset.RetainedState
import com.kurobello.tallybook.core.model.DataOutcome
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal interface GuestEraseActions {
  fun onGuestEraseRequested()

  fun onGuestEraseConfirmed()

  fun onGuestEraseDismissed()
}

/** What Profile needs to offer the guest erase; a session that is not the guest's has none. */
internal class ProfileGuestEraseDependencies(
    val erase: () -> Deferred<Unit?>,
    val phoneHoldsAccounts: Flow<Boolean>,
)

/**
 * [phoneHoldsAccounts] starts true and stays true while the store cannot be read: the confirmation
 * must never imply the phone is wiped when another account's data may be on it.
 */
internal data class ProfileGuestErase(
    val isOffered: Boolean = false,
    val phoneHoldsAccounts: Boolean = true,
    val isConfirming: Boolean = false,
    val isErasing: Boolean = false,
)

internal fun Flow<DataOutcome<RetainedState>>.holdsAccounts(): Flow<Boolean> = map {
  (it as? DataOutcome.Success)?.data?.records?.isNotEmpty() ?: true
}
