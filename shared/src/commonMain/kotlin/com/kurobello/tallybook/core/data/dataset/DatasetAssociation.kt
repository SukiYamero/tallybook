package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.sync.CycleControl
import com.kurobello.tallybook.core.data.sync.SyncRepairs
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.fold
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint.AssociationStep
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow

/** What linking an account offers, decided from the account's Drive and this device's data. */
sealed interface AssociationInspection {
  /** Drive or the guest data could not be read; nothing changed and asking again is safe. */
  data object Retry : AssociationInspection

  /**
   * The account already has a dataset to join. [guestCounts] is `null` when this device holds only
   * predefined data, or the guest data is claimed by another account, so there is nothing to ask
   * about; [tooLarge]: a backup of the guest data would not fit, so the guest data is not offered
   * the join.
   */
  data class Join(
      val datasetId: DatasetId,
      val email: String,
      val guestCounts: AssociationCounts?,
      val tooLarge: Boolean,
  ) : AssociationInspection {
    // The email identifies a person and must not reach logs through the data-class default.
    override fun toString(): String = "Join(guestCounts=$guestCounts, tooLarge=$tooLarge)"
  }

  /** The account's files need a newer app; nothing can be joined now and nothing changes. */
  data object UpdateRequired : AssociationInspection

  /** The account's files cannot be read; nothing can be joined now and nothing changes. */
  data object Unreadable : AssociationInspection

  /**
   * The guest holds only predefined data, or data that another account claimed, so the Google
   * dataset needs no move.
   */
  data object SeedsOnly : AssociationInspection

  /** [tooLarge]: a backup of this data would not fit, so the move is not offered. */
  data class Offer(val counts: AssociationCounts, val email: String, val tooLarge: Boolean) :
      AssociationInspection {
    // The email identifies a person and must not reach logs through the data-class default.
    override fun toString(): String = "Offer(counts=$counts, tooLarge=$tooLarge)"
  }
}

private const val OFFSET_COPIED = 2
private const val OFFSET_READY = 3
private const val OFFSET_RETAINED = 4
private const val OFFSET_OPENED = 5

private val CLOSED = AssociationStep(AssociationSteps.MOVE.first)
private val BUILDING = AssociationStep(AssociationSteps.MOVE.first + 1)
private val COPIED = AssociationStep(AssociationSteps.MOVE.first + OFFSET_COPIED)
private val READY = AssociationStep(AssociationSteps.MOVE.first + OFFSET_READY)
private val RETAINED = AssociationStep(AssociationSteps.MOVE.first + OFFSET_RETAINED)
private val OPENED = AssociationStep(AssociationSteps.MOVE.first + OFFSET_OPENED)

/**
 * Decision D2: linking a Google account with no Tallybook backup moves this device's data into a
 * new Google dataset once the person confirms, and the guest file stays until that dataset has a
 * verified base (task24 deletes it).
 *
 * Every operation runs through [DatasetTransitions.runTransition], so it outlives the shell its own
 * close removes. [move] and [createFromSeeds] close the guest session, and that close completes
 * only when the shell leaves composition, which waits for the next foreground while the Activity is
 * stopped. They therefore have no timeout and must only be started from the person's tap, never
 * from a background path.
 */
class DatasetAssociation
@Suppress("LongParameterList")
internal constructor(
    private val transitions: DatasetTransitions,
    private val datasets: ActiveDatasetController,
    private val accountLinks: AccountLinkRepository,
    private val retained: RetainedDatasetRepository,
    private val inspector: AssociationInspector,
    private val storage: AssociationStorage,
    private val changeClock: ChangeClock,
    internal val joiner: DatasetJoin,
    private val stuckJoins: UpdateRequiredLedger,
    internal val checkpoints: SyncCheckpoints = SyncCheckpoints.None,
    private val ids: DatasetIdFactory = DatasetIdFactory.Random,
) {
  private val staleTargets = Channel<Unit>(Channel.CONFLATED)
  private val newerAppSignals = Channel<Unit>(Channel.CONFLATED)

  /**
   * A [join] found that Drive no longer names the dataset it was asked for. The join did nothing:
   * whoever offered that dataset must inspect again and offer the new one, because retrying the
   * same ID can never succeed.
   */
  val targetChanged: Flow<Unit> = staleTargets.receiveAsFlow()

  /**
   * A [join] found Drive files that only a newer app can read. It undid everything, and retrying
   * can never succeed: whoever started it tells the person to update instead.
   */
  val updateRequired: Flow<Unit> = newerAppSignals.receiveAsFlow()

  /**
   * Reads Drive and the guest data; changes nothing. [ignoreStuck] is the person's own request to
   * try again, which a dataset whose join ended update-required is offered for.
   */
  suspend fun inspect(ignoreStuck: Boolean = false): AssociationInspection =
      transitions
          .runTransition(TransitionKind.AssociationInspect) { inspector.inspect(ignoreStuck) }
          .await() ?: AssociationInspection.Retry

  /** What the guest dataset holds, for the merge offer; `null` when it could not be read. */
  @Suppress("TooGenericExceptionCaught")
  suspend fun guestCounts(): AssociationCounts? =
      try {
        storage.captureGuest().fold(onSuccess = ::countsOf, onFailure = { null })
      } catch (error: CancellationException) {
        throw error
      } catch (_: Exception) {
        null
      }

  /** Opens a new Google dataset that holds only predefined data; the guest stays as it is. */
  fun createFromSeeds(): Deferred<Unit?> =
      transitions.runTransition(TransitionKind.AssociationCreate) {
        val account = linkedAccount()
        retained.requireNotErasing(account.subject)
        if (!openRetained(account)) {
          val owner = newDataset(account)
          var retainedOwner = false
          onFailure { if (!retainedOwner) storage.delete(owner) }
          storage.withDatabase(owner) { it.state.create(owner.subject, AssociationState.Ready) }
          retained.retain(owner, guestPendingErase = false).orThrow()
          retainedOwner = true
          datasets.openOrThrow(owner)
        }
        stuckJoins.forget(account.subject)
      }

  /**
   * Moves the guest data into a new Google dataset in six steps, each reported to the checkpoints
   * once done: close the guest, create the dataset in `building`, copy and verify, mark it `ready`,
   * retain it, open it. A failure before step 5 deletes the new file and leaves the guest
   * untouched.
   */
  fun move(): Deferred<Unit?> =
      transitions.runTransition(TransitionKind.AssociationMove) {
        val account = linkedAccount()
        retained.requireNotErasing(account.subject)
        if (!openRetained(account)) {
          // The guest data waits for its claimant, so no other account moves it.
          if (retained.claimedBesides(account.subject)) throw DataError.RetainedDatasetConflict()
          moveInto(newDataset(account))
        }
        stuckJoins.forget(account.subject)
      }

  /**
   * Adopts the dataset [datasetId] that the account's Drive already holds (the one inspection
   * offered): applies every file into a new local copy, merges this phone's guest data into it,
   * repairs what the merge brought, and opens it. Nothing changes on a failure. The guest erase is
   * armed only when guest data moved, and happens once the moved rows are in an acknowledged change
   * file.
   */
  fun join(datasetId: DatasetId): Deferred<Unit?> =
      transitions.runTransition(TransitionKind.AssociationJoin) {
        val account = linkedAccount()
        retained.requireNotErasing(account.subject)
        if (!openRetained(account)) {
          try {
            joiner.run(
                this,
                Dataset.Google(datasetId, account.subject),
                withGuest = !retained.claimedBesides(account.subject),
            )
            stuckJoins.forget(account.subject)
          } catch (_: JoinFailure.TargetChanged) {
            staleTargets.trySend(Unit)
          } catch (failure: JoinFailure.UpdateRequired) {
            // A link that moved meanwhile has had its entries swept already; this one would outlive
            // the account.
            if (isLinked(accountLinks, retained, account.subject)) {
              stuckJoins.remember(account.subject, datasetId, failure.files)
            }
            newerAppSignals.trySend(Unit)
          }
        }
      }

  /**
   * Merges the guest data into the open Google [dataset] of the linked account and arms the guest
   * erase; it is refused while another account holds the claim on the guest data. The session stays
   * open, so it asks for one backup of the moved rows instead of leaving them to the upload
   * throttle. Its change triggers enqueue those rows, which can bring a duplicate presupuesto or a
   * cuenta the dataset deleted: the repairs run before the transition ends.
   */
  fun mergeGuestInto(dataset: Dataset.Google): Deferred<Unit?> =
      transitions.runTransition(TransitionKind.AssociationMerge) {
        val account = linkedAccount()
        retained.requireNotErasing(dataset.subject)
        if (dataset.subject != account.subject || retained.claimedBesides(account.subject)) {
          throw DataError.RetainedDatasetConflict()
        }
        val session =
            (datasets.active.value as? ActiveDataset.Open)?.session?.takeIf {
              it.dataset == dataset
            } ?: throw DataError.InvalidInput("The Google dataset to merge into is not open")
        val google = storage.of(session.scope.get<TallybookDatabase>())
        val captured = storage.captureGuest().orThrow()
        google.local.mergeIn(captured.asSequence()).orThrow()
        storage.prepare(changeClock, google).orThrow()
        google.local.restampForSync(changeClock).orThrow()
        google.local.runRepairs(changeClock, SyncRepairs::run).orThrow()
        retained.markGuestPendingErase(dataset.subject).orThrow()
        // A request clears a pause, and a paused dataset may be waiting on the person.
        if (google.state.read()?.pause == null) {
          session.scope.getOrNull<CycleControl>()?.requestCycle()
        }
      }

  private suspend fun TransitionScope.moveInto(owner: Dataset.Google) {
    check((datasets.active.value as? ActiveDataset.Open)?.session?.dataset in GUEST_OR_NONE) {
      "Only the guest dataset moves"
    }
    var retainedOwner = false
    onFailure { if (!retainedOwner) storage.delete(owner) }
    datasets.close()
    checkpoints.reached(CLOSED)
    storage.withDatabase(owner) { destination ->
      destination.state.create(owner.subject, AssociationState.Building)
      checkpoints.reached(BUILDING)
      val counts =
          storage.withGuest(
              ifMissing = { throw DataError.InvalidInput("The guest dataset to move is missing") }
          ) { guest ->
            copyGuestInto(guest, destination, storage, changeClock)
          }
      checkpoints.reached(COPIED)
      destination.state.markAssociationReady(counts)
    }
    checkpoints.reached(READY)
    retained.retain(owner, guestPendingErase = true).orThrow()
    retainedOwner = true
    checkpoints.reached(RETAINED)
    datasets.openOrThrow(owner)
    checkpoints.reached(OPENED)
  }

  private suspend fun linkedAccount(): GoogleAccount =
      (effectiveLink(accountLinks.link, retained.signOutPending).first().orThrow()
              as? AccountLink.Google)
          ?.account ?: throw DataError.InvalidInput("No Google account is linked")

  /**
   * Resumes a run whose record was written but whose open failed, and opens the account's own
   * dataset when the phone already holds one: a second one must not be built. Records of other
   * accounts are no obstacle.
   */
  private suspend fun openRetained(account: GoogleAccount): Boolean {
    val record = retained.state.first().orThrow().recordOf(account.subject)
    if (record != null) {
      // Opening a file that is gone would create a new, empty dataset under the retained ID.
      if (!storage.exists(record.dataset))
          throw DataError.RetainedDatasetFileMissing(record.dataset)
      datasets.openOrThrow(record.dataset)
    }
    return record != null
  }

  private fun newDataset(account: GoogleAccount) = Dataset.Google(ids.next(), account.subject)

  private companion object {
    val GUEST_OR_NONE: Set<Dataset?> = setOf(Dataset.Guest, null)
  }
}

/** Typed refusal for an account whose erasure is unfinished; the open policy would refuse too. */
internal suspend fun RetainedDatasetRepository.requireNotErasing(subject: String) {
  if (state.first().orThrow().recordOf(subject)?.eraseLocked == true) {
    throw DataError.ErasePendingException()
  }
}

/** Whether an account other than [subject] holds the claim on the guest data. */
private suspend fun RetainedDatasetRepository.claimedBesides(subject: String): Boolean =
    state.first().orThrow().claimed?.let { it.dataset.subject != subject } == true

internal suspend fun ActiveDatasetController.openOrThrow(dataset: Dataset.Google) {
  open(dataset).fold(onSuccess = {}, onFailure = { throw OpenFailure(dataset, it) })
}

/** Whether the effective link is still [subject]'s Google account. */
private suspend fun isLinked(
    accountLinks: AccountLinkRepository,
    retained: RetainedDatasetRepository,
    subject: String,
): Boolean =
    ((effectiveLink(accountLinks.link, retained.signOutPending).first() as? DataOutcome.Success)
            ?.data as? AccountLink.Google)
        ?.account
        ?.subject == subject
