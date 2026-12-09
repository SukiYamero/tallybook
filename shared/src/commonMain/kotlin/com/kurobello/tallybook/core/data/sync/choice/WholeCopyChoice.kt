package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.dataset.countsOf
import com.kurobello.tallybook.core.data.sync.LocalChangedSinceProtection
import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.WholeCopyReplacement
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CapturedContent
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncPause
import kotlin.time.Clock
import kotlin.time.Instant

private const val SOURCE_DEVICE_DIGITS = 4
private const val SOURCE_DEVICE_MASK = "····"

/** One side of the comparison: what a complete copy holds. [capturedAt] is for display only. */
data class CopyPreview(
    val capturedAt: Instant?,
    val sourceDevice: String?,
    val counts: AssociationCounts,
    val currencies: Set<Moneda>,
) {
  // The label identifies an installation, which no log should carry.
  override fun toString(): String = "CopyPreview(counts=$counts, currencies=${currencies.size})"
}

/**
 * The two copies. [drive] is `null` when no file of Drive's copy can be read. [blocking] is how
 * many files stop the dataset, and [account] is the linked email, for display only.
 */
data class ChoicePreview(
    val account: String,
    val thisPhone: CopyPreview,
    val drive: CopyPreview?,
    val blocking: Int,
) {
  // The email identifies a person and must not reach logs through the data-class default.
  override fun toString(): String =
      "ChoicePreview(thisPhone=$thisPhone, drive=$drive, blocking=$blocking)"
}

sealed interface ChoicePreviewResult {
  data class Loaded(val preview: ChoicePreview) : ChoicePreviewResult

  /** A file that should be readable is not, so the copy cannot be shown. */
  data object DriveUnreadable : ChoicePreviewResult

  data class Failed(val retryable: Boolean) : ChoicePreviewResult
}

/** What a choice came to; unless it is [Done], nothing changed. */
sealed interface ChoiceResult {
  data object Done : ChoiceResult

  /** This phone's copy could not be kept inside the app first, so nothing was replaced. */
  data object CannotProtect : ChoiceResult

  /** Drive has no readable copy to use, or one of its readable files could not be read. */
  data object DriveUnreadable : ChoiceResult

  data class Failed(val retryable: Boolean) : ChoiceResult
}

/**
 * Where a whole-copy choice runs. The production host is the app's transition machinery: the work
 * is a [com.kurobello.tallybook.core.data.dataset.TransitionKind.WholeCopyReplace] transition that
 * also holds the sync cycle's lock.
 */
internal interface ChoiceHost {
  /**
   * Runs [block] as the replacement transition, with no sync cycle running. `null` when the
   * transition failed, or when the dataset session is not the open one.
   */
  suspend fun <T> exclusively(block: suspend () -> T): T?

  /** Whether the session the block started in is still the open one. */
  fun isOpen(): Boolean

  /** A new shell: drafts and Undo of the replaced copy are gone. */
  suspend fun bumpEpoch(): DataOutcome<Unit>

  fun requestCycle()
}

/**
 * The exceptional choice between two complete copies of one dataset, offered while the dataset is
 * paused because a base cannot be read or a file belongs to another owner.
 *
 * Neither action writes to Drive or deletes anything there, and nothing is merged across the
 * unreadable boundary:
 * - [keepThisPhone] declines the blocking files and resumes: the local rows stay, and the next
 *   cycle merges the readable files as usual, publishing a first base if the unreadable one was the
 *   only base.
 * - [useDriveCopy] keeps this phone's copy inside the app, then replaces the local rows with the
 *   fold of every readable file of the dataset.
 *
 * Both run only while the pause holds, and refuse when a fresh listing no longer agrees with it.
 */
@Suppress("LongParameterList")
internal class WholeCopyChoice(
    private val email: suspend () -> String,
    private val reader: DriveCopyReader,
    private val stateStore: SyncStateStore,
    private val localStore: SyncLocalStore,
    private val protector: CopyProtector,
    private val host: ChoiceHost,
    private val changeClock: ChangeClock,
    private val storedMax: suspend () -> DataOutcome<ChangeStamp?>,
    private val reseed: suspend () -> DataOutcome<Unit>,
    private val clock: Clock,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) {

  /** Reads both copies; it never writes. */
  suspend fun preview(): ChoicePreviewResult {
    val local = localStore.captureBase()
    val read = reader.fold()
    return when {
      local is DataOutcome.Failure -> {
        failures.onFailure(DataOperation.SYNC_CHOICE, local.error)
        ChoicePreviewResult.Failed(retryable = true)
      }
      read is DriveRead.Failed -> ChoicePreviewResult.Failed(read.retryable)
      read is DriveRead.Unreadable -> ChoicePreviewResult.DriveUnreadable
      else ->
          ChoicePreviewResult.Loaded(
              previewOf(
                  email(),
                  (local as DataOutcome.Success).data,
                  (read as DriveRead.Read).value,
                  clock.now(),
              )
          )
    }
  }

  suspend fun keepThisPhone(): ChoiceResult = act {
    when (val read = reader.blocking()) {
      is DriveRead.Failed -> ChoiceResult.Failed(read.retryable)
      DriveRead.Unreadable -> ChoiceResult.Failed(retryable = true)
      is DriveRead.Read ->
          if (!pauseHolds() || !read.value.choiceRequired) {
            ChoiceResult.Failed(retryable = true)
          } else {
            stateStore.declineAndResume(read.value.fileIds)
            ChoiceResult.Done
          }
    }
  }

  suspend fun useDriveCopy(): ChoiceResult = act {
    when (val read = reader.fold()) {
      is DriveRead.Failed -> ChoiceResult.Failed(read.retryable)
      DriveRead.Unreadable -> ChoiceResult.DriveUnreadable
      is DriveRead.Read -> {
        val (blocking, copy) = read.value
        when {
          !pauseHolds() || !blocking.choiceRequired -> ChoiceResult.Failed(retryable = true)
          // Replacing this phone's rows with nothing is never what a person chose.
          copy.newest == null -> ChoiceResult.DriveUnreadable
          else -> replace(blocking, copy)
        }
      }
    }
  }

  private suspend fun replace(blocking: Blocking, copy: DriveCopy): ChoiceResult =
      when (val captured = localStore.captureBase()) {
        is DataOutcome.Failure -> failed(captured.error)
        is DataOutcome.Success -> protectThenCommit(captured.data, blocking, copy)
      }

  private suspend fun protectThenCommit(
      local: CapturedContent,
      blocking: Blocking,
      copy: DriveCopy,
  ): ChoiceResult =
      when {
        !protector.protect(local.aggregates) -> ChoiceResult.CannotProtect
        !host.isOpen() -> ChoiceResult.Failed(retryable = false)
        else -> commit(local, blocking, copy)
      }

  private suspend fun commit(
      local: CapturedContent,
      blocking: Blocking,
      copy: DriveCopy,
  ): ChoiceResult {
    val replacement =
        WholeCopyReplacement(
            aggregates = copy.aggregates,
            applied = copy.applied,
            manifests = copy.manifests,
            declined = blocking.fileIds,
            currentBases = copy.currentBases,
            protectedHash = CanonicalContent.hash(local.aggregates.asSequence()),
        )
    val replaced = localStore.replaceWithDriveCopy(replacement)
    if (replaced is DataOutcome.Failure) {
      // A row written after the copy was taken is not in it: nothing is replaced, and a retry
      // protects the newer rows.
      return if (replaced.error.cause is LocalChangedSinceProtection) {
        ChoiceResult.Failed(retryable = true)
      } else {
        failed(replaced.error)
      }
    }
    finishReplacement()
    return ChoiceResult.Done
  }

  /**
   * The rows are replaced and committed; what remains makes the open session consistent with them.
   * A failure here is reported, not undone: the next open runs the same steps.
   */
  private suspend fun finishReplacement() {
    listOf(changeClock.prepare(storedMax), reseed(), host.bumpEpoch()).forEach {
      if (it is DataOutcome.Failure) failures.onFailure(DataOperation.SYNC_CHOICE, it.error)
    }
  }

  /**
   * Runs [body] as the replacement transition under the cycle lock, and asks for a cycle afterwards
   * so the status leaves the choice behind.
   */
  private suspend fun act(body: suspend () -> ChoiceResult): ChoiceResult {
    val result = host.exclusively(body) ?: ChoiceResult.Failed(retryable = true)
    if (result == ChoiceResult.Done) host.requestCycle()
    return result
  }

  private suspend fun pauseHolds(): Boolean {
    val state = stateStore.read() ?: return false
    // A staged file would publish the rows this choice replaces; the next cycle settles it first.
    return state.pause == SyncPause.ChoiceRequired && state.staged == null
  }

  private fun failed(error: DataError): ChoiceResult {
    failures.onFailure(DataOperation.SYNC_CHOICE, error)
    return ChoiceResult.Failed(retryable = true)
  }
}

private fun previewOf(
    account: String,
    local: CapturedContent,
    read: Pair<Blocking, DriveCopy>,
    now: Instant,
): ChoicePreview {
  val (blocking, copy) = read
  return ChoicePreview(
      account = account,
      thisPhone =
          CopyPreview(
              capturedAt = now,
              sourceDevice = null,
              counts = countsOf(local.aggregates),
              currencies = currenciesOf(local.aggregates),
          ),
      drive =
          copy.newest?.let {
            CopyPreview(
                capturedAt = it.createdAt,
                sourceDevice = SOURCE_DEVICE_MASK + it.node.takeLast(SOURCE_DEVICE_DIGITS),
                counts = countsOf(copy.aggregates),
                currencies = currenciesOf(copy.aggregates),
            )
          },
      blocking = blocking.fileIds.size,
  )
}

private fun currenciesOf(aggregates: List<SyncAggregate>): Set<Moneda> =
    aggregates
        .map { it.root }
        .filterIsInstance<CuentaRow>()
        .filter { it.deletedAt == null }
        .mapNotNull { cuenta -> Moneda.entries.firstOrNull { it.name == cuenta.moneda } }
        .toSet()
