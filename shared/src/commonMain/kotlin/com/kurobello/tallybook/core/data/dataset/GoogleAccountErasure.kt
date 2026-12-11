package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.platform.DeviceModel
import com.kurobello.tallybook.core.data.sync.DriveErasure
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.data.sync.DriveErasureResult
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.data.sync.EraseStamp
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.TooManyDatasets
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.toAccessError
import kotlin.time.Clock
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first

/** What the confirmation of an erasure may say, read without a Drive call. */
sealed interface ErasePreflight {
  /** The linked account has no dataset on this phone, so there is nothing of it to erase. */
  data object NoRetained : ErasePreflight

  /** No Google account is linked. */
  data object NotSignedInAsOwner : ErasePreflight

  /** The retained store or the link could not be read. */
  data object LocalStorage : ErasePreflight

  /**
   * The account's data is being erased because another device erased the account: that reaction
   * finishes by itself and tells the person, so there is nothing to confirm here.
   */
  data object ErasedElsewhere : ErasePreflight

  /** [marked]: the record already carries the erase marker, so an interrupted erase resumes. */
  data class Ready(val owner: Dataset.Google, val marked: Boolean = false) : ErasePreflight {
    // The owner names the account's dataset, which no report or log may carry.
    override fun toString(): String = "Ready"
  }
}

/** Why an erasure changed nothing: no gate was held, no marker was written, nothing was deleted. */
sealed interface ErasureRefusal {
  data object NoRetained : ErasureRefusal

  /** No Google account is linked, or the one that is cannot prove it owns the Drive. */
  data object NotSignedInAsOwner : ErasureRefusal

  /** The first Drive call could not reach Google. */
  data object Offline : ErasureRefusal

  /**
   * The store could not be read, the marker could not be written, or a hold on the account that
   * carries no erased-elsewhere intent kept the erase from starting: nothing is pending.
   */
  data object LocalStorage : ErasureRefusal

  /** The account's datasets do not fit the one erase marker an erase writes. */
  data object TooManyDatasets : ErasureRefusal

  data class DriveUnavailable(val error: GoogleAccessError) : ErasureRefusal

  /**
   * Another device's erase of the account is being finished on this phone, which owns the account's
   * data meanwhile: it tells the person itself, so this refusal has no message of its own.
   */
  data object ErasedElsewhere : ErasureRefusal
}

sealed interface ErasureOutcome {
  /** Drive and phone hold nothing of the account, and the person is signed out. */
  data object Erased : ErasureOutcome

  /** Drive was not proven empty: the marker stays and running the erasure again finishes it. */
  data class Incomplete(val reason: DriveErasureReason) : ErasureOutcome

  data class Refused(val reason: ErasureRefusal) : ErasureOutcome
}

/** Where the person lands once the erasure completes. */
internal enum class ErasureLanding {
  /** Signed out to the welcome screen, which the person is watching. */
  WelcomeScreen,

  /** Still on the guest they were using while the erase waited offline; no screen changes. */
  StayOnGuest,
}

private sealed interface Prepared {
  data class Ready(val plan: ErasePlan) : Prepared

  data class Refused(val reason: ErasureRefusal) : Prepared
}

private sealed interface Target {
  data class Found(val record: RetainedRecord) : Target

  /** The linked account has no record: only an owed sign-out can remain of its erasure. */
  data class Gone(val subject: String) : Target

  data class Blocked(val refusal: ErasureRefusal) : Target
}

private class Run(
    val progress: (Float) -> Unit,
    val landing: ErasureLanding,
    val mayStart: Boolean,
    val interactiveFallback: Boolean = false,
)

/**
 * The full erasure of the signed-in account's data, online only: every Tallybook file of its Drive,
 * its dataset and everything attributable to it on the phone, then the sign-out. Nothing of another
 * account is touched, and the Drive grant is never revoked (it is account-wide, and revoking it
 * would turn the D3 choice of the account's other devices into a permission prompt).
 *
 * The order makes every step safe to interrupt. The precondition changes nothing: it proves the
 * owner and the connection with the first Drive listing and freezes the datasets the erase covers
 * into an [ErasePlan]. The gate closes the window before the plan is persisted with the local
 * marker in one edit (an ON_STOP flush must publish nothing), the marker keeps the dataset closed
 * from then on, the session closes before the first delete so nothing can upload, a guest copy of
 * moved data goes next (it needs no network, so an erase that then waits offline never leaves it
 * usable), the Drive half writes its erase marker before it deletes anything, and Drive goes before
 * the phone's files (those name what a kill leaves to resume). The clear that ends the local half
 * records the owed sign-out, or lands the link as a guest link when the person stayed on the guest,
 * in the same write.
 *
 * Running it again after any failure or kill finishes the work from the persisted plan: [resume]
 * needs no re-authentication, only the verified silent token, and [erase] with a plan on the record
 * does the same. The person's fresh owner authentication is the caller's step right before the
 * first [erase]. Closing the session completes only when the shell leaves composition, which waits
 * for the next foreground while the Activity is stopped, so neither has a timeout and both must
 * only be started from the person's confirmation or by [PendingErasureResumer] in the foreground.
 */
@Suppress("LongParameterList", "TooManyFunctions")
class GoogleAccountErasure
internal constructor(
    private val transitions: DatasetTransitions,
    private val datasets: ActiveDatasetController,
    private val retained: RetainedDatasetRepository,
    private val accountLinks: AccountLinkRepository,
    private val eraser: RetainedDatasetEraser,
    private val storage: AssociationStorage,
    private val gate: ErasureGate,
    private val checkpoints: SyncCheckpoints,
    private val owedSignOut: OwedSignOut,
    private val deviceModel: DeviceModel,
    private val ownerProof: suspend (Dataset.Google) -> GoogleAccessResult<GoogleAccount>,
    private val driveFor: (Dataset.Google) -> OwnerDrive,
    private val erasureFor: (OwnerDrive) -> DriveErasure,
    private val clock: Clock = Clock.System,
    private val owedCredentialClear: OwedCredentialClear =
        OwedCredentialClear(retained, accountLinks),
) {
  /**
   * The linked account's dataset while this phone holds its record, `null` otherwise (no link, a
   * link without a record, an unreadable store): the only account an erasure can target.
   */
  val owner: Flow<Dataset.Google?> =
      combine(retained.state, accountLinks.link) { state, link ->
            val subject = ((link as? DataOutcome.Success)?.data as? AccountLink.Google)?.account
            subject?.let { (state as? DataOutcome.Success)?.data?.recordOf(it.subject)?.dataset }
          }
          .distinctUntilChanged()

  /** Reads what the confirmation needs; it calls neither Drive, Google nor the network. */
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
            if (target.record.erasedElsewhere != null) {
              ErasePreflight.ErasedElsewhere
            } else {
              ErasePreflight.Ready(target.record.dataset, target.record.googleErasePending != null)
            }
      }

  /**
   * Erases the linked account's data, or finishes an erasure of it that was interrupted. `null`
   * means the run was cancelled or failed and left the transition idle; the marker, when it was
   * written, stays.
   */
  fun erase(): Deferred<ErasureOutcome?> =
      transitions.runTransition(TransitionKind.EraseGoogleAccount) {
        run(Run(::reportProgress, ErasureLanding.WelcomeScreen, mayStart = true))
      }

  /**
   * Finishes the erasure that the linked account's record carries a plan for. A record without one
   * is [ErasureRefusal.NoRetained]: a resume never starts an erasure. With [interactiveFallback]
   * (only from a person's tap) a missing consent is asked for once through the owner proof; without
   * it the verified silent token is all it needs.
   */
  internal suspend fun resume(
      progress: (Float) -> Unit,
      landing: ErasureLanding,
      interactiveFallback: Boolean = false,
  ): ErasureOutcome =
      run(Run(progress, landing, mayStart = false, interactiveFallback = interactiveFallback))

  private suspend fun run(options: Run): ErasureOutcome =
      when (val target = target()) {
        is Target.Blocked -> ErasureOutcome.Refused(target.refusal)
        is Target.Gone ->
            if (options.landing == ErasureLanding.WelcomeScreen) {
              finishOwedSignOutOfGone(target.subject)
            } else {
              ErasureOutcome.Refused(ErasureRefusal.NoRetained)
            }
        is Target.Found -> eraseRecord(target.record, options)
      }

  private suspend fun eraseRecord(record: RetainedRecord, run: Run): ErasureOutcome {
    val drive = driveFor(record.dataset)
    val owned = record.googleErasePending
    val refusal =
        when {
          record.erasedElsewhere != null -> ErasureRefusal.ErasedElsewhere
          owned == null && !run.mayStart -> ErasureRefusal.NoRetained
          owned != null && run.interactiveFallback -> ownerProofRefusal(drive, record.dataset)
          else -> null
        }
    if (refusal != null) return ErasureOutcome.Refused(refusal)
    return when (
        val prepared = if (owned != null) Prepared.Ready(owned) else prepare(drive, record)
    ) {
      is Prepared.Refused -> ErasureOutcome.Refused(prepared.reason)
      is Prepared.Ready -> proceed(record, prepared.plan, newlyPlanned = owned == null, drive, run)
    }
  }

  private suspend fun proceed(
      record: RetainedRecord,
      plan: ErasePlan,
      newlyPlanned: Boolean,
      drive: OwnerDrive,
      run: Run,
  ): ErasureOutcome {
    lockAndClose(record, plan, newlyPlanned)?.let {
      return ErasureOutcome.Refused(it)
    }
    eraser.eraseGuestCopy(record.dataset.subject)
    openGuest(tolerateFailure = false)
    checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.GuestCopyErased))
    return eraseDriveThenPhone(record.dataset, plan, drive, run)
  }

  private suspend fun eraseDriveThenPhone(
      owner: Dataset.Google,
      plan: ErasePlan,
      drive: OwnerDrive,
      run: Run,
  ): ErasureOutcome {
    val stamp = EraseStamp(deviceModel.name(), clock.now())
    val deletion =
        erasureFor(drive)
            .erase(
                plan,
                stagedFileIds(owner),
                stamp,
                run.progress,
                onRoomFreed = { retained.markEraseRoomFreed(owner.subject) is DataOutcome.Success },
            )
    if (deletion is DriveErasureResult.Incomplete) return ErasureOutcome.Incomplete(deletion.reason)
    val silent = run.landing == ErasureLanding.StayOnGuest
    eraser.eraseLocal(
        subject = owner.subject,
        scope = LocalEraseScope.AllGoogleData,
        authority =
            if (silent) ClearAuthority.ErasureCompletedSilently
            else ClearAuthority.ErasureCompleted,
        alsoGuestCopy = false,
        afterFile = { checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.LocalFiles)) },
    )
    checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.RecordCleared))
    if (silent) {
      // The clear already landed the link as a guest link and owes the platform credential clear,
      // which startup retries if this one fails or the process dies first.
      owedCredentialClear.finish()
      checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.SignedOut))
    } else {
      // A sign-out that fails leaves the flag, which startup recovery retries; the data is gone.
      owedSignOut.finish { checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.SignedOut)) }
    }
    return ErasureOutcome.Erased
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
   * Step 0, while nothing has changed: a first listing through the owner's verified token, which
   * proves the owner, the Drive access and the connection in one request, and the marker's file ID.
   * The plan names the record's datasets and every dataset the listing shows.
   */
  private suspend fun prepare(drive: OwnerDrive, record: RetainedRecord): Prepared =
      when (val listing = drive.listingRaw().fetched()) {
        is Fetched.Refused -> Prepared.Refused(listing.reason)
        is Fetched.Got ->
            when (val markerId = drive.call { generateIds(it, 1) }.fetched()) {
              is Fetched.Refused -> Prepared.Refused(markerId.reason)
              is Fetched.Got -> planOf(listing.value, record, markerId.value.single())
            }
      }

  private fun planOf(listing: Listing, record: RetainedRecord, markerId: String): Prepared =
      when (
          val plan =
              ErasePlan.from(
                  listing,
                  setOfNotNull(record.dataset.id, record.convergedFrom),
                  markerId,
              )
      ) {
        is ErasePlan -> Prepared.Ready(plan)
        TooManyDatasets -> Prepared.Refused(ErasureRefusal.TooManyDatasets)
      }

  /**
   * The silent token first; only a missing consent asks the person, once. A wrong account, a
   * cancelled picker or any other failure refuses and changes nothing.
   */
  private suspend fun ownerProofRefusal(drive: OwnerDrive, owner: Dataset.Google): ErasureRefusal? {
    val silent = drive.grant()
    val consentMissing =
        silent is GoogleAccessResult.Failure && silent.error == GoogleAccessError.ConsentRequired
    return if (consentMissing) {
      (ownerProof(owner) as? GoogleAccessResult.Failure)?.error?.toRefusal()
    } else {
      null
    }
  }

  /**
   * Steps 1 and 2. The gate is held from here until the plan is persisted and the owner's session
   * is closed, and released by any exit before that: afterwards the marker is the lock. A failed
   * marker write is a refusal, not a failure: nothing was changed, so no erasure is pending.
   */
  private suspend fun lockAndClose(
      record: RetainedRecord,
      plan: ErasePlan,
      newlyPlanned: Boolean,
  ): ErasureRefusal? {
    val owner = record.dataset
    // A persisted plan is this erasure's own lock, and a plan and an erased-elsewhere intent never
    // coexist, so every hold on the account is a leftover of this erasure's earlier runs. A new
    // plan needs the account to itself: a hold it did not take belongs to a reaction.
    val hold =
        if (newlyPlanned) {
          gate.tryHold(owner.subject) ?: return heldAccountRefusal(owner)
        } else {
          gate.hold(owner.subject)
        }
    var marked = !newlyPlanned
    return try {
      if (
          newlyPlanned &&
              retained.markGoogleErasePending(owner.subject, plan) is DataOutcome.Failure
      ) {
        ErasureRefusal.LocalStorage
      } else {
        marked = true
        checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.Persisted))
        if (datasets.sessionDataset() == owner) datasets.close()
        openGuest(tolerateFailure = record.guestClaim == GuestClaim.Moved)
        checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.SessionClosed))
        null
      }
    } finally {
      // A marker that is persisted but whose session is still open leaves the gate held: only the
      // gate stops that session's coordinator until the close runs.
      if (!marked || !datasets.isOpen(owner)) {
        if (newlyPlanned) gate.release(hold) else gate.release(owner.subject)
      }
    }
  }

  /**
   * Silent only while the record really carries the intent that the holding reaction tells the
   * person about; a reaction that is still marking, or that failed to and released, would otherwise
   * drop the confirmed erase with no message.
   */
  private suspend fun heldAccountRefusal(owner: Dataset.Google): ErasureRefusal {
    val state = (retained.state.first() as? DataOutcome.Success)?.data
    return if (state?.recordOf(owner.subject)?.erasedElsewhere != null) {
      ErasureRefusal.ErasedElsewhere
    } else {
      ErasureRefusal.LocalStorage
    }
  }

  /**
   * A guest copy of moved data that cannot be opened is exactly what the next step deletes, so it
   * must not stop the erase before that step; the guest is opened again over a fresh file after it.
   */
  private suspend fun openGuest(tolerateFailure: Boolean) {
    datasets.ensureOpen(Dataset.Guest).fold(onSuccess = {}) {
      if (!tolerateFailure) throw OpenFailure(Dataset.Guest, it)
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

  // The record is already gone, so only the sign-out it owed can be finished; one owed to another
  // account, or none, is not this erasure's.
  private suspend fun finishOwedSignOutOfGone(subject: String): ErasureOutcome {
    val owed = retained.signOutPending.first()
    return when {
      owed !is DataOutcome.Success -> ErasureOutcome.Refused(ErasureRefusal.LocalStorage)
      owed.data != subject -> ErasureOutcome.Refused(ErasureRefusal.NoRetained)
      else -> {
        owedSignOut.finish { checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.SignedOut)) }
        ErasureOutcome.Erased
      }
    }
  }
}

private sealed interface Fetched<out T> {
  data class Got<out T>(val value: T) : Fetched<T>

  data class Refused(val reason: ErasureRefusal) : Fetched<Nothing>
}

private fun <T> DriveCall<T>.fetched(): Fetched<T> =
    when (this) {
      is DriveCall.NoToken -> Fetched.Refused(error.toRefusal())
      is DriveCall.Completed ->
          when (val outcome = result) {
            is GoogleApiResult.Success -> Fetched.Got(outcome.value)
            is GoogleApiResult.Failure -> Fetched.Refused(outcome.error.toRefusal())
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
