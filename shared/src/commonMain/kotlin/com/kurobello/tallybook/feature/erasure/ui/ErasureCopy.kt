package com.kurobello.tallybook.feature.erasure.ui

import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureEffect
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureMessage
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureProblem
import com.kurobello.tallybook.feature.onboarding.ui.googleAccessErrorStrings
import org.jetbrains.compose.resources.StringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erased_elsewhere_failed
import tallybook.shared.generated.resources.erasure_explain_offline
import tallybook.shared.generated.resources.erasure_message_could_not_start
import tallybook.shared.generated.resources.erasure_no_retained
import tallybook.shared.generated.resources.erasure_not_signed_in
import tallybook.shared.generated.resources.erasure_problem_cleanup_pending
import tallybook.shared.generated.resources.erasure_problem_wrong_account

/** The one string an effect is shown with. */
internal fun ErasureEffect.text(): StringResource =
    when (this) {
      is ErasureEffect.Problem -> problem.text()
      is ErasureEffect.Refused -> message.text()
      // The reaction of another device fails with the same sentence: one string, one meaning.
      ErasureEffect.EraseFailed,
      ErasureEffect.ResumeFailed -> Res.string.erased_elsewhere_failed
    }

internal fun ErasureProblem.text(): StringResource =
    when (this) {
      ErasureProblem.WrongAccount -> Res.string.erasure_problem_wrong_account
      is ErasureProblem.Retryable -> error.text()
      is ErasureProblem.Access -> error.text()
    }

internal fun ErasureMessage.text(): StringResource =
    when (this) {
      ErasureMessage.CouldNotStart -> Res.string.erasure_message_could_not_start
      ErasureMessage.NoRetained -> Res.string.erasure_no_retained
      ErasureMessage.Offline -> Res.string.erasure_explain_offline
      ErasureMessage.NotSignedInAsOwner -> Res.string.erasure_not_signed_in
      is ErasureMessage.DriveAccess -> error.text()
    }

private fun GoogleAccessError.text(): StringResource =
    if (this == GoogleAccessError.CleanupPending) {
      Res.string.erasure_problem_cleanup_pending
    } else {
      googleAccessErrorStrings.getValue(this)
    }
