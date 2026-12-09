package com.kurobello.tallybook.feature.erasure.ui

import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureBlock
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureMessage
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureProblem
import com.kurobello.tallybook.feature.onboarding.ui.googleAccessErrorStrings
import org.jetbrains.compose.resources.StringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erasure_explain_offline
import tallybook.shared.generated.resources.erasure_message_could_not_start
import tallybook.shared.generated.resources.erasure_no_retained
import tallybook.shared.generated.resources.erasure_not_signed_in
import tallybook.shared.generated.resources.erasure_problem_cleanup_pending
import tallybook.shared.generated.resources.erasure_problem_wrong_account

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
