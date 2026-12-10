package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow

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
    val due = isDue(subject)
    if (due) react(subject)
    return due
  }

  /**
   * Whether the account's record still carries the intent and the account is the linked one. A
   * store or link that cannot be read is nothing due and no failure: selection already shows that
   * error, and the intent is read again at the next start or selection.
   */
  private suspend fun isDue(subject: String): Boolean {
    val state = (retained.state.first() as? DataOutcome.Success)?.data ?: return false
    val record = state.recordOf(subject)
    // Nothing is left to lock: a gate held for a record that is gone would refuse the next dataset
    // of the account.
    if (record == null) gate.release(subject)
    val link = (accountLinks.link.first() as? DataOutcome.Success)?.data
    return record?.erasedElsewhere != null && link?.isAccount(subject) == true
  }

  private suspend fun react(subject: String) {
    val eraser = eraser()
    val open = datasets.sessionDataset()
    val closesOwnSession = open is Dataset.Google && open.subject == subject
    if (closesOwnSession) datasets.close()
    // The moved copy goes before anything that can fail, so a rollback that opens the guest finds
    // no claim over it: the persisted claim decides, never the guest file, and a resume after the
    // first delete still removes it.
    eraser.eraseGuestCopy(subject, clearExports = true)
    if (closesOwnSession) {
      datasets
          .ensureOpen(Dataset.Guest)
          .fold(onSuccess = {}, onFailure = { throw OpenFailure(Dataset.Guest, it) })
    }
    checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.SessionClosed))
    eraser.eraseLocal(
        subject = subject,
        scope = LocalEraseScope.AllGoogleData,
        authority = ClearAuthority.ErasedElsewhere,
        afterFile = { checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.LocalFiles)) },
    )
    checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.RecordCleared))
    owedSignOut.finish { checkpoints.reached(ErasureSteps.checkpoint(ErasureSteps.SignedOut)) }
  }
}

private fun AccountLink.isAccount(subject: String): Boolean =
    this is AccountLink.Google && account.subject == subject
