package com.kurobello.tallybook.feature.erasure.ui

import com.kurobello.tallybook.core.data.dataset.GuestCopyState
import com.kurobello.tallybook.core.data.dataset.RetainedFacts
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureBlock
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureMessage
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureProblem
import com.kurobello.tallybook.feature.onboarding.ui.googleAccessErrorStrings
import org.jetbrains.compose.resources.StringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erasure_explain_guest_copy
import tallybook.shared.generated.resources.erasure_explain_guest_copy_diverged
import tallybook.shared.generated.resources.erasure_explain_guest_copy_unknown
import tallybook.shared.generated.resources.erasure_explain_offline
import tallybook.shared.generated.resources.erasure_explain_protected
import tallybook.shared.generated.resources.erasure_message_could_not_start
import tallybook.shared.generated.resources.erasure_no_retained
import tallybook.shared.generated.resources.erasure_not_signed_in
import tallybook.shared.generated.resources.erasure_problem_cleanup_pending
import tallybook.shared.generated.resources.erasure_problem_wrong_account

/** What the confirmation says about the guest-mode copy of the account's data; `null`: nothing. */
internal val guestCopyLines: Map<GuestCopyState, StringResource?> =
    mapOf(
        GuestCopyState.NotPending to null,
        GuestCopyState.Moved to Res.string.erasure_explain_guest_copy,
        GuestCopyState.Diverged to Res.string.erasure_explain_guest_copy_diverged,
        GuestCopyState.Unknown to Res.string.erasure_explain_guest_copy_unknown,
    )

/** The lines the confirmation adds for what the erasure also deletes, in the order shown. */
internal fun RetainedFacts?.factLines(): List<StringResource> =
    listOfNotNull(
        Res.string.erasure_explain_protected.takeIf { this?.hasProtectedCopy == true },
        this?.let { guestCopyLines.getValue(it.guestCopy) },
    )

internal val blockCopy: Map<ErasureBlock, StringResource> =
    mapOf(
        ErasureBlock.Offline to Res.string.erasure_explain_offline,
        ErasureBlock.NotSignedInAsOwner to Res.string.erasure_not_signed_in,
        ErasureBlock.NoRetained to Res.string.erasure_no_retained,
    )

/** The one string a problem of the owner's authentication is shown with. */
internal fun ErasureProblem.copy(): StringResource =
    when (this) {
      ErasureProblem.WrongAccount -> Res.string.erasure_problem_wrong_account
      is ErasureProblem.Retryable -> error.copy()
      is ErasureProblem.Access -> error.copy()
    }

/** `null` for the completion, which has its own sheet rather than a message. */
internal fun ErasureMessage.copy(): StringResource? =
    when (this) {
      ErasureMessage.Erased -> null
      ErasureMessage.CouldNotStart -> Res.string.erasure_message_could_not_start
      ErasureMessage.Offline -> Res.string.erasure_explain_offline
      ErasureMessage.NotSignedInAsOwner -> Res.string.erasure_not_signed_in
      is ErasureMessage.DriveAccess -> error.copy()
    }

private fun GoogleAccessError.copy(): StringResource =
    if (this == GoogleAccessError.CleanupPending) {
      Res.string.erasure_problem_cleanup_pending
    } else {
      googleAccessErrorStrings.getValue(this)
    }
