package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.flow.Flow

/**
 * Who holds the guest's data. [Moved]: the guest was moved into this account's dataset and waits
 * for its first verified base. At most one record holds a claim other than [None].
 */
enum class GuestClaim {
  None,
  Moved,
}

/**
 * Who is clearing a record: only [ErasureCompleted] may remove one that carries the erase marker.
 */
enum class ClearAuthority {
  /** A local removal (the D3 erase, forgetting a record whose file is gone). */
  LocalErase,

  /** The Google erasure of the account, once every Tallybook file of its Drive is gone. */
  ErasureCompleted,

  /**
   * [ErasureCompleted] for an erase that finished while the person stayed on the guest, after
   * waiting offline: the same record rule, but the link lands as a guest link in the same write
   * instead of owing a sign-out to the welcome screen.
   */
  ErasureCompletedSilently,

  /**
   * The local finish of an erase another device made: only a record that carries the
   * [ErasedElsewhereIntent] may be cleared with it.
   */
  ErasedElsewhere,
}

/**
 * [convergedFrom] is the former dataset of a convergence whose local file still has to be deleted;
 * it never equals [dataset]'s own ID. [googleErasePending] is the unfinished-erase marker of this
 * account together with its frozen [ErasePlan], so a resume deletes exactly what the first run
 * decided; [erasedElsewhere] is the persisted reaction to an erase another device made. The two are
 * exclusive.
 */
data class RetainedRecord(
    val dataset: Dataset.Google,
    val guestClaim: GuestClaim,
    val convergedFrom: DatasetId? = null,
    val googleErasePending: ErasePlan? = null,
    val erasedElsewhere: ErasedElsewhereIntent? = null,
)

/** Whether an unfinished erase, the account's own or another device's, locks the record. */
internal val RetainedRecord.eraseLocked: Boolean
  get() = googleErasePending != null || erasedElsewhere != null

data class RetainedState(val records: List<RetainedRecord>) {
  fun recordOf(subject: String): RetainedRecord? = records.firstOrNull {
    it.dataset.subject == subject
  }

  /** The record that holds the guest claim; at most one does. */
  val claimed: RetainedRecord?
    get() = records.firstOrNull { it.guestClaim != GuestClaim.None }

  /** Whether any record names [id], as its dataset or as the former one of a convergence. */
  fun names(id: DatasetId): Boolean = records.any { it.dataset.id == id || it.convergedFrom == id }

  internal fun replacing(
      subject: String,
      transform: (RetainedRecord) -> RetainedRecord,
  ): RetainedState =
      copy(records = records.map { if (it.dataset.subject == subject) transform(it) else it })

  internal fun idsUsedExcept(subject: String): Set<DatasetId> =
      records
          .filter { it.dataset.subject != subject }
          .flatMapTo(mutableSetOf()) { listOfNotNull(it.dataset.id, it.convergedFrom) }

  companion object {
    val Empty = RetainedState(emptyList())
  }
}

/**
 * Device-scoped record of every Google dataset this installation keeps, one per account, with the
 * guest claim that survives a crash between linking and erasing the guest data. Every operation is
 * one atomic write.
 */
@Suppress("TooManyFunctions") // One atomic write per operation of the single store.
interface RetainedDatasetRepository {
  /**
   * A read failure, a document that is not valid or one that breaks an invariant is a
   * [DataOutcome.Failure], so a caller never mistakes an unreadable store for an empty one.
   */
  val state: Flow<DataOutcome<RetainedState>>

  /**
   * The subject whose Google erasure owes a sign-out, `null` when none does. It is not part of
   * [state]: a failed read is a failure, never "none".
   */
  val signOutPending: Flow<DataOutcome<String?>>

  /**
   * Whether a guest erase was started and has not finished, so the next start must finish it. Like
   * [signOutPending] it is outside [state]: a failed read is a failure, never "not owed".
   */
  val guestEraseOwed: Flow<DataOutcome<Boolean>>

  /**
   * Whether a silent erase still owes the clear of the platform credentials. Outside [state] like
   * [signOutPending]: a failed read is a failure, never "not owed".
   */
  val credentialClearOwed: Flow<DataOutcome<Boolean>>

  /**
   * The note to show once after another device erased the account's data; `null` when none is
   * pending. Outside [state] like [signOutPending]: a failed read is a failure, never "none".
   */
  val erasedElsewhereNotice: Flow<DataOutcome<ErasedElsewhereNotice?>>

  /**
   * Whether [subject]'s erase finished in the background and the person has not been told yet. A
   * failed read is a failure, never `false`.
   */
  suspend fun eraseCompletedNoticePending(subject: String): DataOutcome<Boolean>

  /** The record of [subject], derived from [state]. */
  fun record(subject: String): Flow<DataOutcome<RetainedRecord?>>

  /**
   * Adds the record of [dataset]'s subject. Retaining the dataset that is already stored leaves its
   * flags alone and writes nothing. Another ID for the same subject, or an ID that another record
   * uses, fails with [com.kurobello.tallybook.core.model.DataError.RetainedDatasetConflict]; so
   * does [guestPendingErase] while another subject holds the guest claim; a record that carries the
   * erase marker is refused with
   * [com.kurobello.tallybook.core.model.DataError.ErasePendingException].
   */
  suspend fun retain(dataset: Dataset.Google, guestPendingErase: Boolean): DataOutcome<Unit>

  /**
   * Sets the claim of [subject] to [GuestClaim.Moved], for guest data that moved into the dataset
   * after its record was written: [retain] of an already stored dataset never re-arms it. Without a
   * record it fails with [com.kurobello.tallybook.core.model.DataError.InvalidInput]; while another
   * subject holds the claim, with
   * [com.kurobello.tallybook.core.model.DataError.RetainedDatasetConflict].
   */
  suspend fun markGuestPendingErase(subject: String): DataOutcome<Unit>

  /** Releases the claim of [subject]; without a record it succeeds and writes nothing. */
  suspend fun clearGuestPendingErase(subject: String): DataOutcome<Unit>

  /**
   * Replaces the retained dataset [from] with [to] in one write, keeping the flags, and records
   * [from] as `convergedFrom` so a crash before its file is deleted is finished by recovery.
   * Repeating a call that already took effect succeeds without writing.
   *
   * Both datasets must belong to the same subject, whose record must exist. Any other case fails
   * and writes nothing: equal IDs or no record with
   * [com.kurobello.tallybook.core.model.DataError.InvalidInput]; a record that names neither
   * dataset, one that still has a pending `convergedFrom`, or a [to] that another record uses, with
   * [com.kurobello.tallybook.core.model.DataError.RetainedDatasetConflict]. A record that carries
   * the erase marker is refused with
   * [com.kurobello.tallybook.core.model.DataError.ErasePendingException].
   */
  suspend fun convergeTo(from: Dataset.Google, to: Dataset.Google): DataOutcome<Unit>

  /** Clears only `convergedFrom` of [subject]'s record; without a record it writes nothing. */
  suspend fun clearConvergedFrom(subject: String): DataOutcome<Unit>

  /**
   * Marks [subject]'s Google erasure as unfinished and stores its [plan], in one edit of the record
   * itself so no state "record gone, marker alive" or "marker without its plan" exists. A record
   * that is already marked keeps the plan it has: the frozen set never changes. Without a record it
   * fails with [com.kurobello.tallybook.core.model.DataError.InvalidInput]. The marker leaves only
   * with the record, through [clear] with [ClearAuthority.ErasureCompleted] or
   * [ClearAuthority.ErasureCompletedSilently].
   */
  suspend fun markGoogleErasePending(subject: String, plan: ErasePlan): DataOutcome<Unit>

  /**
   * Records, in one edit of the record, that the erase of [subject] has used its one pre-marker
   * delete to make room on a full Drive, so no resume deletes another file before the marker. A
   * record without a pending erase is [com.kurobello.tallybook.core.model.DataError.InvalidInput].
   */
  suspend fun markEraseRoomFreed(subject: String): DataOutcome<Unit>

  /**
   * Records that another device erased the datasets [namedIds] of [subject]'s account, in one edit
   * of the record. It changes nothing and answers [ErasedElsewhereMark.NotApplicable] when there is
   * no record, the record carries the erase marker, or neither its dataset nor its `convergedFrom`
   * is in [namedIds] (a stale request after the record moved to a newer dataset). The same intent
   * again is a no-op, and a different [device] keeps the first. [device] is already sanitized.
   */
  suspend fun markErasedElsewhere(
      subject: String,
      namedIds: Set<DatasetId>,
      device: String?,
  ): DataOutcome<ErasedElsewhereMark>

  /**
   * Removes the record of [subject] only. A record that carries the erase marker is removed only
   * with [ClearAuthority.ErasureCompleted] or [ClearAuthority.ErasureCompletedSilently], and one
   * that carries the [ErasedElsewhereIntent] only with [ClearAuthority.ErasedElsewhere], which also
   * needs that intent; any other combination fails with
   * [com.kurobello.tallybook.core.model.DataError.ErasePendingException] and changes nothing.
   * [ClearAuthority.ErasureCompleted] and [ClearAuthority.ErasedElsewhere] also record, in the same
   * write, that [subject]'s sign-out is owed ([signOutPending]); [ClearAuthority.ErasedElsewhere]
   * also records the notice ([erasedElsewhereNotice]). [ClearAuthority.ErasureCompletedSilently]
   * instead makes the link a guest link, when it is still [subject]'s, records a notice keyed by
   * [subject] that the person sees when they next sign in with that account, and records that the
   * platform credential clear is owed ([credentialClearOwed]).
   */
  suspend fun clear(subject: String, authority: ClearAuthority): DataOutcome<Unit>

  /** Forgets the notice; succeeds when none is pending. */
  suspend fun acknowledgeErasedElsewhere(): DataOutcome<Unit>

  /** Forgets only [subject]'s erase-completed notice; succeeds when it has none. */
  suspend fun acknowledgeEraseCompleted(subject: String): DataOutcome<Unit>

  /** Forgets that a sign-out is owed; succeeds when none is. */
  suspend fun clearSignOutPending(): DataOutcome<Unit>

  /** Forgets that a platform credential clear is owed; succeeds when none is. */
  suspend fun clearCredentialClearOwed(): DataOutcome<Unit>

  /** Records that a guest erase is owed (or, with `false`, that none is); idempotent. */
  suspend fun setGuestEraseOwed(owed: Boolean): DataOutcome<Unit>
}

/**
 * The record of [subject]; the only record when there is no subject to ask for. A subject without a
 * record never falls back to another account's.
 */
internal fun RetainedState.recordFor(subject: String?): RetainedRecord? =
    if (subject != null) recordOf(subject) else records.singleOrNull()
