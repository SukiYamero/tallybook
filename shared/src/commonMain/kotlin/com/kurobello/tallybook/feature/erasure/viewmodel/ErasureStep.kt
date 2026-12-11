package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.ErasureRefusal
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.dataset.Dataset

/** Why the owner's authentication did not lead to an erasure; nothing was changed. */
internal sealed interface ErasureProblem {
  /** The account the person chose is not the one that owns the data. */
  data object WrongAccount : ErasureProblem

  /** Authentication failed for [error]; the person stays on the final question and may retry. */
  data class Access(val error: GoogleAccessError) : ErasureProblem
}

/** Why an erasure did not start; each case has its own string and nothing was deleted. */
internal sealed interface ErasureMessage {
  /** The local store could not be read, or the erasure could not start. */
  data object CouldNotStart : ErasureMessage

  /** The linked account has no data on this phone. */
  data object NoRetained : ErasureMessage

  data object Offline : ErasureMessage

  data object NotSignedInAsOwner : ErasureMessage

  data class DriveAccess(val error: GoogleAccessError) : ErasureMessage
}

/**
 * The questions the flow asks. The final question stays up, busy, through [Authenticating] and
 * [Running]: it is the person's view of work that outlives the session it started from.
 */
internal sealed interface ErasureStep {
  data object Idle : ErasureStep

  /** [owner] is the account that must authenticate. */
  data class ConfirmFirst(val owner: Dataset.Google) : ErasureStep

  data class ConfirmFinal(val owner: Dataset.Google) : ErasureStep

  data object Authenticating : ErasureStep

  data object Running : ErasureStep
}

/** The account of the question that is up; `null` while there is none or the work already runs. */
internal val ErasureStep.askedOwner: Dataset.Google?
  get() =
      when (this) {
        is ErasureStep.ConfirmFirst -> owner
        is ErasureStep.ConfirmFinal -> owner
        ErasureStep.Idle,
        ErasureStep.Authenticating,
        ErasureStep.Running -> null
      }

/** This step while its question still belongs to the [linked] account; [ErasureStep.Idle] after. */
internal fun ErasureStep.forAccount(linked: Dataset.Google?): ErasureStep =
    if (askedOwner != null && askedOwner != linked) ErasureStep.Idle else this

internal val ErasureStep.asksFirst: Boolean
  get() = this is ErasureStep.ConfirmFirst

internal val ErasureStep.asksFinal: Boolean
  get() = this is ErasureStep.ConfirmFinal || isBusy

internal val ErasureStep.isBusy: Boolean
  get() = this == ErasureStep.Authenticating || this == ErasureStep.Running

/** What the person is told once, as a snackbar. */
internal sealed interface ErasureEffect {
  data class Problem(val problem: ErasureProblem) : ErasureEffect

  data class Refused(val message: ErasureMessage) : ErasureEffect

  /** The first run failed after it started; the final question stays up to try again. */
  data object EraseFailed : ErasureEffect

  /** The automatic resume failed; the snackbar offers to run it again. */
  data object ResumeFailed : ErasureEffect
}

/**
 * `null` for an outcome that shows nothing: an erasure ends on the welcome screen, and an
 * incomplete one is resumed by the app itself.
 */
internal fun ErasureOutcome.effect(): ErasureEffect? =
    when (this) {
      ErasureOutcome.Erased,
      is ErasureOutcome.Incomplete -> null
      is ErasureOutcome.Refused -> reason.message()?.let(ErasureEffect::Refused)
    }

/**
 * `null` when the refusal needs no message because the reaction that caused it tells the person.
 */
internal fun ErasureRefusal.message(): ErasureMessage? =
    when (this) {
      ErasureRefusal.ErasedElsewhere -> null
      ErasureRefusal.NoRetained,
      ErasureRefusal.TooManyDatasets,
      ErasureRefusal.LocalStorage -> ErasureMessage.CouldNotStart
      ErasureRefusal.NotSignedInAsOwner -> ErasureMessage.NotSignedInAsOwner
      ErasureRefusal.Offline -> ErasureMessage.Offline
      is ErasureRefusal.DriveUnavailable -> ErasureMessage.DriveAccess(error)
    }

/** `null` when the person cancelled, which is not a problem. */
internal fun GoogleAccessError.toProblem(): ErasureProblem? =
    when (this) {
      GoogleAccessError.Cancelled -> null
      GoogleAccessError.IdentityMismatch -> ErasureProblem.WrongAccount
      else -> ErasureProblem.Access(this)
    }

/** The message that says why the preflight cannot continue; `null` when it can or needs none. */
internal fun ErasePreflight.blocked(): ErasureMessage? =
    when (this) {
      is ErasePreflight.Ready -> null
      ErasePreflight.NotSignedInAsOwner -> ErasureMessage.NotSignedInAsOwner
      ErasePreflight.NoRetained -> ErasureMessage.NoRetained
      ErasePreflight.LocalStorage -> ErasureMessage.CouldNotStart
      ErasePreflight.ErasedElsewhere -> null
    }
