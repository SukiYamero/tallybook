package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.ErasureRefusal
import com.kurobello.tallybook.core.data.dataset.GuestCopyState
import com.kurobello.tallybook.core.data.dataset.RetainedFacts
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.dataset.Dataset

/** Why the confirmation cannot continue. */
internal enum class ErasureBlock {
  Offline,
  NotSignedInAsOwner,
  NoRetained,
}

/** Why the owner's authentication did not lead to an erasure; nothing was changed. */
internal sealed interface ErasureProblem {
  /** The account the person chose is not the one that owns the data. */
  data object WrongAccount : ErasureProblem

  /** Asking again can succeed, so the person stays on the confirmation. */
  data class Retryable(val error: GoogleAccessError) : ErasureProblem

  data class Access(val error: GoogleAccessError) : ErasureProblem
}

/** What the person is told once an erasure ended; each case has its own string. */
internal sealed interface ErasureMessage {
  /** Drive and phone hold nothing of the account; the other phones keep their own copy. */
  data object Erased : ErasureMessage

  /** The erasure could not start and nothing was deleted or marked. */
  data object CouldNotStart : ErasureMessage

  data object Offline : ErasureMessage

  data object NotSignedInAsOwner : ErasureMessage

  data class DriveAccess(val error: GoogleAccessError) : ErasureMessage
}

internal sealed interface ErasureStep {
  data object Idle : ErasureStep

  /**
   * [facts] is what the erasure deletes besides the dataset, known only while [block] is `null`
   * (the preflight reads nothing while offline). [owner] is the account that must authenticate and
   * [email] names its Drive, `null` when the link could not be read.
   */
  data class Explain(
      val owner: Dataset.Google?,
      val facts: RetainedFacts?,
      val block: ErasureBlock?,
      val problem: ErasureProblem? = null,
      val email: String? = null,
  ) : ErasureStep {
    val canContinue: Boolean
      get() = block == null

    /** Whether the guest-mode data on this phone is erased too, moved into the account or not. */
    val erasesGuestCopy: Boolean
      get() = facts != null && facts.guestCopy != GuestCopyState.NotPending
  }

  /** The last question; [explain] is what the person was shown and returns on cancel. */
  data class ConfirmFinal(val explain: Explain) : ErasureStep {
    val facts: RetainedFacts?
      get() = explain.facts

    val erasesGuestCopy: Boolean
      get() = explain.erasesGuestCopy
  }

  data object Authenticating : ErasureStep

  data object Running : ErasureStep

  data class Done(val message: ErasureMessage) : ErasureStep
}

/** An account whose Google erasure is unfinished. */
internal data class PendingErase(
    val owner: Dataset.Google,
    /** The stored link is this account's, so the erasure can be retried right here. */
    val ownerSignedIn: Boolean,
    /** This account's dataset is the one that would open now, and cannot until it finishes. */
    val isActiveSelection: Boolean,
)

internal data class PendingSheet(val entry: PendingErase, val problem: ErasureProblem?)

internal data class ErasureUiState(
    val step: ErasureStep = ErasureStep.Idle,
    val pendingSheet: PendingSheet? = null,
)

/** `null` for an outcome that is not final: an incomplete erasure is shown as a pending one. */
internal fun ErasureOutcome.message(): ErasureMessage? =
    when (this) {
      ErasureOutcome.Erased -> ErasureMessage.Erased
      is ErasureOutcome.Incomplete -> null
      is ErasureOutcome.Refused -> reason.message()
    }

internal fun ErasureRefusal.message(): ErasureMessage =
    when (this) {
      ErasureRefusal.NoRetained,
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
      GoogleAccessError.CleanupPending,
      GoogleAccessError.Network -> ErasureProblem.Retryable(this)
      else -> ErasureProblem.Access(this)
    }

internal fun ErasePreflight.toStep(): ErasureStep =
    when (this) {
      is ErasePreflight.Ready -> ErasureStep.Explain(owner, facts, block = null)
      ErasePreflight.Offline -> blocked(ErasureBlock.Offline)
      ErasePreflight.NotSignedInAsOwner -> blocked(ErasureBlock.NotSignedInAsOwner)
      ErasePreflight.NoRetained -> blocked(ErasureBlock.NoRetained)
      ErasePreflight.LocalStorage -> ErasureStep.Done(ErasureMessage.CouldNotStart)
    }

internal fun ErasureStep.withEmail(email: String?): ErasureStep =
    if (this is ErasureStep.Explain) copy(email = email) else this

private fun blocked(block: ErasureBlock) = ErasureStep.Explain(owner = null, facts = null, block)
