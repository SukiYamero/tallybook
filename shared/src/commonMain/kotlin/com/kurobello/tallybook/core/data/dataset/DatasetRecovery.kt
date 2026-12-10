package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.reporting.OrphanReporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

// Only the ID names the file; the subject is never read for an orphan.
private const val ORPHAN_SUBJECT = "orphan"

// One class per reason: the reporter dedupes by exception type, and the messages are fixed so a
// report never carries the file's ID.
private sealed class KeptOrphanException(message: String) : IllegalStateException(message) {
  class NoGuest : KeptOrphanException("Kept a dataset file while the guest database is missing")

  class NoSyncState : KeptOrphanException("Kept a dataset file without sync state")

  class NotBuilding : KeptOrphanException("Kept a dataset that no record names and is not building")

  class BuildHasProgress :
      KeptOrphanException("Kept a building dataset that has a verified base or a staged file")

  class Unreadable : KeptOrphanException("Kept a dataset file that could not be read or deleted")
}

private fun OrphanKeepReason.exception(): KeptOrphanException =
    when (this) {
      OrphanKeepReason.NoGuest -> KeptOrphanException.NoGuest()
      OrphanKeepReason.NoSyncState -> KeptOrphanException.NoSyncState()
      OrphanKeepReason.NotBuilding -> KeptOrphanException.NotBuilding()
      OrphanKeepReason.BuildHasProgress -> KeptOrphanException.BuildHasProgress()
      OrphanKeepReason.Unreadable -> KeptOrphanException.Unreadable()
    }

/**
 * Startup recovery after a crash or failure during association (decision D2). The guest file is
 * touched only through [GuestEraser]; a Google file is deleted only under the condition of
 * [discardIfAbandonedBuild]. A retained dataset whose file is missing is not repaired here:
 * selection turns it into an error and never opens a new dataset. It first finishes the sign-out
 * that a Google erasure owed ([OwedSignOut]), the platform credential clear a silent erase owed
 * ([OwedCredentialClear]), then the reaction of the linked account to an erase another device made
 * ([ErasedElsewhereFinisher]).
 */
@Suppress("LongParameterList")
internal class DatasetRecovery(
    private val retained: RetainedDatasetRepository,
    private val storage: AssociationStorage,
    private val eraser: GuestEraser,
    private val ledger: OrphanReportLedger,
    private val reporter: OrphanReporter,
    private val accountLinks: AccountLinkRepository,
    private val failures: DataFailureReporter,
    private val owedSignOut: OwedSignOut = OwedSignOut(retained, accountLinks, failures),
    private val erasedElsewhere: ErasedElsewhereFinisher? = null,
    // A provider: the eraser reaches the platform's export storage, which startup must not need
    // until an erase has something to delete.
    private val guestCopyEraser: (() -> RetainedDatasetEraser)? = null,
    private val owedCredentialClear: OwedCredentialClear =
        OwedCredentialClear(retained, accountLinks, failures),
) : StartupRecovery {
  @Suppress("TooGenericExceptionCaught")
  override suspend fun recover(scope: TransitionScope) {
    owedSignOut.finish()
    owedCredentialClear.finish()
    releaseForeignClaim()
    eraseGuestCopiesOfPendingErasures()
    finishErasedElsewhere()
    val outcome = retained.state.first()
    // A failed read of the store means no file can be called unrecorded, so nothing is deleted.
    if (outcome !is DataOutcome.Success) return
    val store = outcome.data
    // Only the linked account's former file: another account's files, signed out or not, are not
    // touched until that account is the one in use.
    val linked = (accountLinks.link.first() as? DataOutcome.Success)?.data as? AccountLink.Google
    finishConvergence(storage, retained, linked?.let { store.recordOf(it.account.subject) })
    val recorded =
        store.records.flatMapTo(mutableSetOf()) { listOfNotNull(it.dataset.id, it.convergedFrom) }
    val ids =
        try {
          storage.googleDatasetIds()
        } catch (error: CancellationException) {
          throw error
        } catch (_: Exception) {
          return
        }
    // The datasets and former files of every account are never orphans: a former file is deleted
    // above or retried next start.
    ids.filter { it !in recorded }.forEach { discardIfAbandonedBuild(it) }
    forgetDeletedOrphans()
    eraser.eraseIfBackedUp()
  }

  /**
   * Finishes the convergence of [opened] right after its session opened at runtime, the same finish
   * startup does. It runs only when the link is still the account that owns [opened] and the
   * retained record names it, so a signed-out phone or another account's sign-in finishes nothing.
   */
  override suspend fun finishConvergence(opened: Dataset.Google) {
    val store = (retained.state.first() as? DataOutcome.Success)?.data ?: return
    val linked = (accountLinks.link.first() as? DataOutcome.Success)?.data as? AccountLink.Google
    if (linked?.account?.subject != opened.subject) return
    finishConvergence(
        storage,
        retained,
        store.recordOf(opened.subject)?.takeIf { it.dataset == opened },
    )
  }

  /**
   * Finishes the linked account's reaction to an erase made elsewhere before anything is selected,
   * so no dataset of that account opens first. The finisher reports its own failure and the intent
   * makes the selection retry it; this never throws.
   */
  @Suppress("TooGenericExceptionCaught", "SwallowedException")
  private suspend fun finishErasedElsewhere() {
    val finisher = erasedElsewhere ?: return
    val linked = (accountLinks.link.first() as? DataOutcome.Success)?.data as? AccountLink.Google
    if (linked == null) return
    try {
      finisher.finish(linked.account.subject)
    } catch (error: CancellationException) {
      throw error
    } catch (_: Exception) {
      // Already reported and signalled by the finisher.
    }
  }

  /**
   * Deletes the moved guest copy of every account whose erase is locked, its own pending erase or
   * the intent of one made elsewhere, before anything is selected: a phone that stays offline then
   * never opens that copy as a usable guest, which the erase would delete anyway. It needs no
   * network and never throws. A claim that could not be released stays, and the guest is refused
   * while it does (see [ErasureOpenPolicy]), so startup fails into its retry screen.
   */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun eraseGuestCopiesOfPendingErasures() {
    val provide = guestCopyEraser ?: return
    try {
      val state = (retained.state.first() as? DataOutcome.Success)?.data ?: return
      state.records
          .filter { it.eraseLocked && it.guestClaim == GuestClaim.Moved }
          .forEach {
            provide().eraseGuestCopy(it.dataset.subject, clearExports = it.erasedElsewhere != null)
          }
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.DATASET_ERASE_GUEST, error)
    }
  }

  /**
   * Releases a guest claim that the linked account does not hold, which only earlier builds could
   * leave (a signed-out account's, or another account's): with the lock, nobody can use the guest
   * while a claim is held, and nothing could finish passing that data on. The guest is never
   * touched, and a claim of the linked account stays, since the lock keeps its guest safe. A claim
   * on a record that an erase locks, its own pending erase or the intent of one made elsewhere,
   * also stays: the moved copy is account data, and finishing that erase deletes it. A store or
   * link that cannot be read releases nothing; it never throws.
   */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun releaseForeignClaim() {
    try {
      val holder = (retained.state.first() as? DataOutcome.Success)?.data?.claimed ?: return
      val link = (accountLinks.link.first() as? DataOutcome.Success)?.data ?: return
      val linked = (link as? AccountLink.Google)?.account?.subject == holder.dataset.subject
      if (!linked && !holder.eraseLocked) {
        retained.clearGuestPendingErase(holder.dataset.subject)
      }
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.RETAINED_DATASET_CLEAR_GUEST_PENDING_ERASE, error)
    }
  }

  /**
   * Deletes the Google file of [id], sidecars first, only when ALL of these hold; otherwise it is
   * kept, and reported unless a record names it:
   * 1. The store read succeeded and no record of any account names [id] (as its dataset or its
   *    `convergedFrom`); a record that names it, with or without a guest claim, is never touched.
   * 2. The guest database still exists.
   * 3. The file is readable and has a `sync_state` row whose association is `building`.
   * 4. It has no verified base and nothing staged. Applied files do not count: a join applies
   *    Drive's files before its record exists, so such a file holds only a copy of Drive plus rows
   *    the guest still has. That holds because a `building` dataset is never opened as a session
   *    ([ActiveDatasetController] refuses it), so nothing the person did is ever written to it.
   *
   * A `ready` marker, a missing `sync_state` row and an unreadable file are always kept, so a
   * `ready` file is never deleted here. There are exactly two exceptions anywhere. The first is
   * [DatasetConvergence], which rebuilds a stale `ready` file of its own winner inside a validated
   * run: that file was never opened as a session (only the record switch that follows `ready` lets
   * it open), so it holds only rows still on Drive or still in the retained, untouched loser. The
   * second and last is [DatasetJoin] rebuilding a stale `ready` build of the joining account's own
   * dataset, killed before its record was written, once another account holds the guest claim or
   * the guest database is gone: the build already merged guest rows that now belong to exactly one
   * other place, and everything else in it is still on Drive. A stale file left by either is
   * therefore kept and reported here, once. A kept orphan is reported once per reason (see [keep])
   * and the report never names the file.
   */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun discardIfAbandonedBuild(id: DatasetId) {
    val orphan = Dataset.Google(id, ORPHAN_SUBJECT)
    try {
      if (!storage.exists(Dataset.Guest)) {
        keep(id, OrphanKeepReason.NoGuest)
        return
      }
      val state = storage.withDatabase(orphan) { it.state.readTransaction { current() } }
      when {
        state == null -> keep(id, OrphanKeepReason.NoSyncState)
        state.association != AssociationState.Building -> keep(id, OrphanKeepReason.NotBuilding)
        state.verifiedBaseFileId != null || state.staged != null ->
            keep(id, OrphanKeepReason.BuildHasProgress)
        else -> storage.delete(orphan)
      }
    } catch (error: CancellationException) {
      throw error
    } catch (_: Exception) {
      keep(id, OrphanKeepReason.Unreadable)
    }
  }

  /**
   * Marked only when the reporter handed the event on: a dedupe or a switch that is off leaves the
   * orphan to be offered again at the next start.
   */
  private suspend fun keep(id: DatasetId, reason: OrphanKeepReason) {
    if (ledger.shouldReport(id, reason) && reporter.report(reason, reason.exception())) {
      ledger.markReported(id, reason)
    }
  }

  /**
   * A directory listing alone is not trusted to say a file is gone: a failed or momentarily empty
   * one would wipe the ledger and re-report every orphan. Each entry is checked on its own, and one
   * failed check abandons the pruning.
   */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun forgetDeletedOrphans() {
    val gone =
        try {
          ledger.entries().filterTo(mutableSetOf()) { (id, _) ->
            !storage.exists(Dataset.Google(id, ORPHAN_SUBJECT))
          }
        } catch (error: CancellationException) {
          throw error
        } catch (_: Exception) {
          return
        }
    ledger.forget(gone)
  }
}
