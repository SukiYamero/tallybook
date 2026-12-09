package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow

// The erasure steps that this finisher shares with the Profile erase keep the same numbers, so one
// kill or hold point names the same state in both.
private const val SESSION_CLOSED = 2
private const val LOCAL_FILES = 7
private const val RECORD_CLEARED = 8
private const val SIGNED_OUT = 9

// A fixed message: a report must carry neither an ID nor a device name.
private class ErasedElsewhereFailedException :
    IllegalStateException("The erased-elsewhere reaction could not be finished")

/**
 * Finishes the reaction to an erase that another device made, from the persisted intent alone: no
 * Drive call, so it runs the same offline. Callers hold the transition lock: startup recovery and
 * the [TransitionKind.ErasedElsewhere] transition, and a kill between any two steps is finished by
 * the next of them.
 */
@Suppress("LongParameterList")
class ErasedElsewhereFinisher
internal constructor(
    private val retained: RetainedDatasetRepository,
    private val accountLinks: AccountLinkRepository,
    private val datasets: ActiveDatasetController,
    // A provider: the eraser reaches the platform's export storage, which a graph without an
    // Android context cannot build, and startup must not need it until an intent exists.
    private val eraser: () -> RetainedDatasetEraser,
    private val owedSignOut: OwedSignOut,
    private val gate: ErasureGate,
    private val reporter: DataFailureReporter = DataFailureReporter.None,
    private val checkpoints: SyncCheckpoints = SyncCheckpoints.None,
) {
  private val failed = Channel<Unit>(Channel.CONFLATED)

  /** One signal per failed [finish]; the intent stays, so the next start or selection retries. */
  val failures: Flow<Unit> = failed.receiveAsFlow()

  /**
   * Runs the reaction for [subject] when the linked account's record still carries the intent, and
   * returns whether it did. A record without the intent, no record, or a link on another account
   * leave everything as it is. A failure is reported without any content, signalled on [failures]
   * and rethrown; cancellation is only rethrown.
   */
  @Suppress("TooGenericExceptionCaught")
  suspend fun finish(subject: String): Boolean =
      try {
        attempt(subject)
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        reporter.onFailure(DataOperation.ERASED_ELSEWHERE, ErasedElsewhereFailedException())
        failed.trySend(Unit)
        throw error
      }

  private suspend fun attempt(subject: String): Boolean {
    val record = dueRecord(subject)
    if (record != null) react(subject, record)
    return record != null
  }

  /** The record to erase: it still carries the intent and its account is the linked one. */
  private suspend fun dueRecord(subject: String): RetainedRecord? {
    val record = retained.state.first().orThrow().recordOf(subject)
    if (record == null) {
      // Nothing is left to lock: a gate held for a record that is gone would refuse the next
      // dataset of the account.
      gate.release(subject)
      return null
    }
    val linked = accountLinks.link.first().orThrow().isAccount(subject)
    return record.takeIf { it.erasedElsewhere != null && linked }
  }

  private suspend fun react(subject: String, record: RetainedRecord) {
    // The persisted claim decides, never the guest file: a moved copy is the account's data, and
    // a resume after the first delete must still remove it.
    val alsoGuestCopy = record.guestClaim == GuestClaim.Moved
    val open = datasets.sessionDataset()
    if (open is Dataset.Google && open.subject == subject) {
      datasets.close()
      // The guest is not opened over a copy that is about to be deleted, which may be unreadable.
      if (!alsoGuestCopy) {
        datasets
            .ensureOpen(Dataset.Guest)
            .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
      }
    }
    checkpoints.reached(SyncCheckpoint.ErasureStep(SESSION_CLOSED))
    eraser()
        .eraseLocal(
            subject = subject,
            scope = LocalEraseScope.AllGoogleData,
            authority = ClearAuthority.ErasedElsewhere,
            alsoGuestCopy = alsoGuestCopy,
            afterFile = { checkpoints.reached(SyncCheckpoint.ErasureStep(LOCAL_FILES)) },
        )
    checkpoints.reached(SyncCheckpoint.ErasureStep(RECORD_CLEARED))
    owedSignOut.finish { checkpoints.reached(SyncCheckpoint.ErasureStep(SIGNED_OUT)) }
  }
}

private fun AccountLink.isAccount(subject: String): Boolean =
    this is AccountLink.Google && account.subject == subject
