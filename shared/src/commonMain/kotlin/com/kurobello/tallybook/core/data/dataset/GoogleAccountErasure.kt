package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.sync.DriveErasure
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.data.sync.DriveErasureResult
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.data.sync.EraseStamp
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.TooManyDatasets
import com.kurobello.tallybook.core.data.sync.toErasureReason
import com.kurobello.tallybook.core.data.sync.toStatus
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.toAccessError
import kotlin.time.Clock
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.first

/** What the confirmation of an erasure may say, read without a Drive call. */
sealed interface ErasePreflight {
  /** The linked account has no dataset on this phone, so there is nothing of it to erase. */
  data object NoRetained : ErasePreflight

  /** No Google account is linked. */
  data object NotSignedInAsOwner : ErasePreflight

  data object Offline : ErasePreflight

  /** The retained store or the link could not be read. */
  data object LocalStorage : ErasePreflight

  data class Ready(val owner: Dataset.Google) : ErasePreflight {
    // The owner names the account's dataset, which no report or log may carry.
    override fun toString(): String = "Ready"
  }
}

/** Why an erasure changed nothing: no gate was held, no marker was written, nothing was deleted. */
sealed interface ErasureRefusal {
  data object NoRetained : ErasureRefusal

  /** No Google account is linked, or the one that is cannot prove it owns the Drive. */
  data object NotSignedInAsOwner : ErasureRefusal

  data object Offline : ErasureRefusal

  /** The store could not be read, or the marker could not be written: nothing is pending. */
  data object LocalStorage : ErasureRefusal

  data class DriveUnavailable(val error: GoogleAccessError) : ErasureRefusal
}

sealed interface ErasureOutcome {
  /** Drive and phone hold nothing of the account, and the person is signed out. */
  data object Erased : ErasureOutcome

  /** Drive was not proven empty: the marker stays and running the erasure again finishes it. */
  data class Incomplete(val reason: DriveErasureReason) : ErasureOutcome

  data class Refused(val reason: ErasureRefusal) : ErasureOutcome
}

private sealed interface Planning

private data class Planned(val plan: ErasePlan) : Planning

private data class NotPlanned(val reason: DriveErasureReason) : Planning

private sealed interface Target {
  data class Found(val record: RetainedRecord) : Target

  /** The linked account has no record: only an owed sign-out can remain of its erasure. */
  data class Gone(val subject: String) : Target

  data class Blocked(val refusal: ErasureRefusal) : Target
}

/**
 * The full erasure of the signed-in account's data: every Tallybook file of its Drive, its dataset
 * and everything attributable to it on the phone, then the sign-out. Nothing of another account is
 * touched, and the Drive grant is never revoked (it is account-wide, and revoking it would turn the
 * D3 choice of the account's other devices into a permission prompt).
 *
 * The order makes every step safe to interrupt. The gate closes the window before the marker is
 * persisted (an ON_STOP flush must publish nothing), the marker keeps the dataset closed from then
 * on, the session closes before the first delete so nothing can upload, Drive goes before the
 * phone's files (those name what a kill leaves to resume), and the clear that ends the local half
 * records the owed sign-out in the same write, so a kill before the sign-out restarts on the
 * welcome screen. Running it again after any failure or kill finishes the work.
 *
 * The person's fresh owner authentication is the caller's step right before [erase]; this class
 * relies on the silent verified token it leaves and never opens UI. Closing the session completes
 * only when the shell leaves composition, which waits for the next foreground while the Activity is
 * stopped, so [erase] has no timeout and must only be started from the person's confirmation.
 */
@Suppress("LongParameterList")
class GoogleAccountErasure
internal constructor(
    private val transitions: DatasetTransitions,
    private val datasets: ActiveDatasetController,
    private val retained: RetainedDatasetRepository,
    private val accountLinks: AccountLinkRepository,
    private val network: NetworkMonitor,
    private val eraser: RetainedDatasetEraser,
    private val storage: AssociationStorage,
    private val gate: ErasureGate,
    private val checkpoints: SyncCheckpoints,
    private val driveFor: (Dataset.Google) -> OwnerDrive,
    private val erasureFor: (OwnerDrive) -> DriveErasure,
    private val clock: Clock = Clock.System,
) {
  /** Reads what the confirmation needs; it calls neither Drive nor Google. */
  suspend fun preflight(): ErasePreflight =
      when (val target = target()) {
        is Target.Blocked ->
            if (target.refusal == ErasureRefusal.LocalStorage) {
              ErasePreflight.LocalStorage
            } else {
              ErasePreflight.NotSignedInAsOwner
            }
        is Target.Gone -> ErasePreflight.NoRetained
        is Target.Found ->
            if (network.available.first()) {
              ErasePreflight.Ready(target.record.dataset)
            } else {
              ErasePreflight.Offline
            }
      }

  /**
   * Erases the linked account's data, or resumes an erasure of it that was interrupted. `null`
   * means the run was cancelled or ended in the transition's retry state, which resumes it.
   */
  fun erase(): Deferred<ErasureOutcome?> =
      transitions.runTransition(TransitionKind.EraseGoogleAccount) { run() }

  private suspend fun TransitionScope.run(): ErasureOutcome =
      when (val target = target()) {
        is Target.Blocked -> ErasureOutcome.Refused(target.refusal)
        is Target.Gone -> finishOwedSignOut(target.subject)
        is Target.Found -> eraseRecord(target.record)
      }

  private suspend fun TransitionScope.eraseRecord(record: RetainedRecord): ErasureOutcome {
    val drive = driveFor(record.dataset)
    val refusal = refusalBeforeAnything(drive) ?: markAndStop(record)
    return if (refusal != null) {
      ErasureOutcome.Refused(refusal)
    } else {
      eraseDriveThenPhone(record, drive)
    }
  }

  private suspend fun TransitionScope.eraseDriveThenPhone(
      record: RetainedRecord,
      drive: OwnerDrive,
  ): ErasureOutcome {
    val owner = record.dataset
    val stopped =
        when (val planned = drive.planFor(record)) {
          is NotPlanned -> planned.reason
          is Planned -> {
            val stamp = EraseStamp(device = null, erasedAt = clock.now())
            val deletion =
                erasureFor(drive).erase(planned.plan, stagedFileIds(owner), stamp, ::reportProgress)
            (deletion as? DriveErasureResult.Incomplete)?.reason
          }
        }
    if (stopped != null) return ErasureOutcome.Incomplete(stopped)
    eraser.eraseLocal(
        subject = owner.subject,
        scope = LocalEraseScope.AllGoogleData,
        authority = ClearAuthority.ErasureCompleted,
        alsoGuestCopy = record.guestClaim != GuestClaim.None,
        afterFile = { checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.LocalFiles)) },
    )
    checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.RecordCleared))
    return finishOwedSignOut(owner.subject)
  }

  private suspend fun target(): Target {
    val state = (retained.state.first() as? DataOutcome.Success)?.data
    val link = (accountLinks.link.first() as? DataOutcome.Success)?.data
    return when {
      state == null || link == null -> Target.Blocked(ErasureRefusal.LocalStorage)
      link !is AccountLink.Google -> Target.Blocked(ErasureRefusal.NotSignedInAsOwner)
      else ->
          state.recordOf(link.account.subject)?.let(Target::Found)
              ?: Target.Gone(link.account.subject)
    }
  }

  /**
   * The preconditions, checked while nothing has changed: the network hint, and a first listing
   * through the owner's verified token, which proves the owner, the Drive access and the connection
   * in one request.
   */
  private suspend fun refusalBeforeAnything(drive: OwnerDrive): ErasureRefusal? =
      if (!network.available.first()) {
        ErasureRefusal.Offline
      } else {
        when (val call = drive.call { list(it) }) {
          is DriveCall.NoToken -> call.error.toRefusal()
          is DriveCall.Completed -> (call.result as? GoogleApiResult.Failure)?.error?.toRefusal()
        }
      }

  /**
   * Steps 0 to 2. The gate is held from here until the marker is persisted and the owner's session
   * is closed, and released by any exit before that: afterwards the marker is the lock. A failed
   * marker write is a refusal, not a failure: nothing was changed, so no erasure is pending.
   */
  private suspend fun markAndStop(record: RetainedRecord): ErasureRefusal? {
    val owner = record.dataset
    gate.hold(owner.subject)
    var marked = record.googleErasePending
    try {
      if (!marked) {
        if (retained.markGoogleErasePending(owner.subject) is DataOutcome.Failure) {
          return ErasureRefusal.LocalStorage
        }
        marked = true
      }
      checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.Persisted))
      if (datasets.sessionDataset() == owner) datasets.close()
      datasets
          .ensureOpen(Dataset.Guest)
          .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
      checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.SessionClosed))
      return null
    } finally {
      // A marker that is persisted but whose session is still open leaves the gate held: only the
      // gate stops that session's coordinator until the close runs.
      if (!marked || !datasets.isOpen(owner)) gate.release(owner.subject)
    }
  }

  /**
   * A create that Drive accepted after the session was cancelled is known by its ID, which is
   * persisted before the request. A dataset file that is gone or cannot be read (a resumed erasure)
   * names none, which is not an error.
   */
  private suspend fun stagedFileIds(owner: Dataset.Google): Set<String> =
      if (storage.exists(owner)) {
        setOfNotNull(storage.readSyncState(owner)?.staged?.fileId)
      } else {
        emptySet()
      }

  /**
   * The sign-out the clear recorded as owed, then the flag. A sign-out that fails is reported by
   * the link repository and leaves the flag, which startup recovery retries; the data is gone.
   */
  private suspend fun finishOwedSignOut(subject: String): ErasureOutcome {
    val owed = retained.signOutPending.first()
    return when {
      owed !is DataOutcome.Success -> ErasureOutcome.Refused(ErasureRefusal.LocalStorage)
      owed.data != subject -> ErasureOutcome.Refused(ErasureRefusal.NoRetained)
      else -> {
        if (accountLinks.signOut() is DataOutcome.Success) {
          checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.SignedOut))
          retained.clearSignOutPending()
        }
        ErasureOutcome.Erased
      }
    }
  }
}

/** The plan over a raw listing and one generated marker ID; no listing proves nothing. */
private suspend fun OwnerDrive.planFor(record: RetainedRecord): Planning =
    when (val listing = listingRaw().fetched()) {
      is Fetched.Stopped -> NotPlanned(listing.reason)
      is Fetched.Got ->
          when (val markerId = call { generateIds(it, 1) }.fetched()) {
            is Fetched.Stopped -> NotPlanned(markerId.reason)
            is Fetched.Got -> {
              val ownIds = setOfNotNull(record.dataset.id, record.convergedFrom)
              when (val plan = ErasePlan.from(listing.value, ownIds, markerId.value.single())) {
                is ErasePlan -> Planned(plan)
                TooManyDatasets -> NotPlanned(DriveErasureReason.Unknown)
              }
            }
          }
    }

private sealed interface Fetched<out T> {
  data class Got<out T>(val value: T) : Fetched<T>

  data class Stopped(val reason: DriveErasureReason) : Fetched<Nothing>
}

private fun <T> DriveCall<T>.fetched(): Fetched<T> =
    when (this) {
      is DriveCall.NoToken -> Fetched.Stopped(error.toStatus().toErasureReason())
      is DriveCall.Completed ->
          when (val outcome = result) {
            is GoogleApiResult.Success -> Fetched.Got(outcome.value)
            is GoogleApiResult.Failure ->
                Fetched.Stopped(outcome.error.toStatus().toErasureReason())
          }
    }

private fun ActiveDatasetController.isOpen(owner: Dataset.Google): Boolean =
    (active.value as? ActiveDataset.Open)?.session?.dataset == owner

private fun GoogleAccessError.toRefusal(): ErasureRefusal =
    when (this) {
      GoogleAccessError.IdentityMismatch -> ErasureRefusal.NotSignedInAsOwner
      GoogleAccessError.Network -> ErasureRefusal.Offline
      else -> ErasureRefusal.DriveUnavailable(this)
    }

private fun GoogleApiError.toRefusal(): ErasureRefusal = toAccessError().toRefusal()
