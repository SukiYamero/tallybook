package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.andThen
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.map
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine

/**
 * The link the app acts on. While an erasure's sign-out is still owed, the account it names has no
 * data left and the person has not chosen again, so it reads as [AccountLink.Undecided]: no screen,
 * offer, dataset or Drive call may treat the person as signed in to it. Any other link is itself.
 */
internal fun AccountLink.unlessSignOutOwed(owed: String?): AccountLink =
    if (this is AccountLink.Google && account.subject == owed) AccountLink.Undecided else this

/** Either input that cannot be read is a failure: nothing may assume which account is in use. */
internal fun effectiveLink(
    link: Flow<DataOutcome<AccountLink>>,
    signOutPending: Flow<DataOutcome<String?>>,
): Flow<DataOutcome<AccountLink>> =
    combine(link, signOutPending) { linked, owed ->
      linked.andThen { current -> owed.map(current::unlessSignOutOwed) }
    }
