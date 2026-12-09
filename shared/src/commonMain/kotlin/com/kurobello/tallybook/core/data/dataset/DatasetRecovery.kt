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
 * that a Google erasure owed ([finishOwedSignOut]).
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
) : StartupRecovery {
  @Suppress("TooGenericExceptionCaught")
  override suspend fun recover(scope: TransitionScope) {
    finishOwedSignOut()
    val outcome = retained.state.first()
    // A failed read of the store means no file can be called unrecorded, so nothing is deleted.
    if (outcome !is DataOutcome.Success) return
    val store = outcome.data
    // Only the linked account's former file: another account's files, signed out or not, are not
    // touched until that account is the one in use.
    val linked = (accountLinks.link.first() as? DataOutcome.Success)?.data as? AccountLink.Google
    finishConvergence(linked?.let { store.recordOf(it.account.subject) })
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
   * Finishes the sign-out an erasure owed, which its clear recorded in the same write that removed
   * the account's record: the link is signed out only while it is still that account's. A link that
   * is a guest, undecided or another account's means the person already signed out or into someone
   * else, who must not be signed out. A flag or link that cannot be read, and a sign-out that
   * fails, keep the flag for the next start; it never throws.
   */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun finishOwedSignOut() {
    try {
      val owed = (retained.signOutPending.first() as? DataOutcome.Success)?.data
      val link = (accountLinks.link.first() as? DataOutcome.Success)?.data
      if (owed != null && link != null) {
        val stillLinked = link is AccountLink.Google && link.account.subject == owed
        if (!stillLinked || accountLinks.signOut() is DataOutcome.Success) {
          retained.clearSignOutPending()
        }
      }
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.ACCOUNT_LINK_CLEAR, error)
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
   * Finishes a convergence that crashed before its former local file was deleted: deletes the file
   * of `convergedFrom`, sidecars first, then clears the flag. The flag is cleared only once the
   * file is confirmed gone, so any failure leaves both for the next start. The record read already
   * succeeded, and the file named is never the record's own dataset.
   */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun finishConvergence(record: RetainedRecord?) {
    val formerId = record?.convergedFrom ?: return
    // The DataStore parse already rejects this; the delete below cannot be undone.
    if (formerId == record.dataset.id) return
    val former = Dataset.Google(formerId, record.dataset.subject)
    try {
      if (storage.exists(former)) storage.delete(former)
      if (!storage.exists(former)) retained.clearConvergedFrom(record.dataset.subject)
    } catch (error: CancellationException) {
      throw error
    } catch (_: Exception) {
      // Left for the next start.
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
