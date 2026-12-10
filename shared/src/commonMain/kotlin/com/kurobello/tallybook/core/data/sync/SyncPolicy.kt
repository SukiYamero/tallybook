package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncState
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Quiet time after the last table change before the outbox is read. */
internal val CHANGE_DEBOUNCE = 5.seconds

/** At most one upload per window from change triggers. */
internal val CHANGE_WINDOW = 5.minutes

/** An upload this recent absorbs the ON_STOP flush of a few more edits into one later file. */
internal val FLUSH_HOLD = 60.seconds

/** A successful listing older than this is stale for a connectivity trigger. */
internal val LISTING_FRESH = 5.minutes

/** Consecutive identical non-retryable failures that are worth an event. */
internal const val REPEATED_FAILURE_STREAK = 3

/** The sync tables of a dataset, read in one snapshot. */
internal class SyncSnapshot(val state: SyncState, val outbox: Int) {
  /** Something is not backed up: an unpublished edit or no base of the dataset yet. */
  val dirty: Boolean
    get() = !state.hasBase || outbox > 0

  val paused: Boolean
    get() = state.pause != null
}

/** A file the person declined stays out; every other quarantined file is fetched again. */
internal suspend fun SyncStateStore.retryQuarantined() {
  val retry = readTransaction { quarantined() }.filterValues { it != QuarantineReason.Declined }
  if (retry.isNotEmpty()) clearQuarantine(retry.keys)
}

/** The time left until [window] has passed since [since], `null` when it already has. */
internal fun Instant.remainingOf(window: Duration, now: Instant): Duration? =
    (this + window - now).takeIf { it.isPositive() && now >= this }

/**
 * The status a pause shows: the one a restart reports and the one a cycle that set it ends with.
 */
internal fun SyncPause.toStatus(): SyncStatus =
    when (this) {
      SyncPause.UpdateRequired -> SyncStatus.UpdateRequired
      SyncPause.ChoiceRequired -> SyncStatus.ChoiceRequired
      SyncPause.BackupsMissing -> SyncStatus.BackupsMissing
      SyncPause.TooLarge -> SyncStatus.TooLarge
      SyncPause.CouldNotVerify -> SyncStatus.CouldNotVerify
      SyncPause.CheckDate -> SyncStatus.CheckDate
      SyncPause.DriveFull -> SyncStatus.DriveFull
    }

/** The status a session starts with, before any cycle of this process has run. */
internal fun SyncSnapshot.initialStatus(now: Instant): SyncStatus =
    state.pause?.toStatus()
        ?: when {
          dirty -> SyncStatus.Pending
          state.convergenceBlock?.isHeld == true -> SyncStatus.ConvergenceBlocked
          else -> SyncStatus.UpToDate(state.lastPublishAt ?: now)
        }

/**
 * Whether a cycle that ended with this status got as far as a successful listing, which is what the
 * connectivity trigger's freshness rule measures.
 */
internal fun SyncStatus.listed(): Boolean =
    when (this) {
      is SyncStatus.UpToDate,
      is SyncStatus.SomeFilesUnreadable,
      SyncStatus.Pending,
      SyncStatus.UpdateRequired,
      SyncStatus.ChoiceRequired,
      SyncStatus.BackupsMissing,
      SyncStatus.TooLarge,
      SyncStatus.CouldNotVerify,
      SyncStatus.CheckDate,
      SyncStatus.Converging,
      SyncStatus.ConvergenceBlocked,
      SyncStatus.ErasedElsewhere -> true
      SyncStatus.BackingUp,
      SyncStatus.ConsentRequired,
      SyncStatus.Offline,
      is SyncStatus.Failed,
      SyncStatus.DriveFull -> false
    }

/** Whether a cycle ended by running through, not on a pause or a failure. */
internal fun SyncStatus.ranToEnd(): Boolean =
    this is SyncStatus.UpToDate ||
        this is SyncStatus.SomeFilesUnreadable ||
        this == SyncStatus.Pending

/** Of two cycle modes, the one that does more. */
internal fun CycleMode.orStronger(other: CycleMode?): CycleMode =
    if (other == null || rank() >= other.rank()) this else other

internal suspend fun SyncStateStore.snapshot(): SyncSnapshot? = readTransaction {
  current()?.let { SyncSnapshot(it, outboxSize()) }
}

/**
 * What one coordinator remembers about this process: [status], what the platform last said about
 * connectivity, how the last cycle ended and when a listing last succeeded. None of it is
 * persisted: a new process knows nothing and treats its first listing as overdue. Used from the
 * coordinator's loop only, apart from reading [status].
 */
internal class SyncMemory(private val clock: Clock) {
  val status: StateFlow<SyncStatus>
    field = MutableStateFlow<SyncStatus>(SyncStatus.Pending)

  /** `null` until the platform has reported once; then the last reported value. */
  var online: Boolean? = null

  private var lastResult: SyncStatus? = null
  private var lastListingAt: Instant? = null

  fun show(initial: SyncStatus) {
    status.value = initial
  }

  /**
   * An edit made an up-to-date dataset out of date; a pause or a running cycle stays shown.
   * [persistedPause] is the dataset's own: an update-required status with none comes from a held
   * convergence, which keeps publishing, so it is shown as out of date like the blocked one.
   */
  fun markPending(persistedPause: SyncPause?) {
    val outOfDate =
        when (status.value) {
          is SyncStatus.UpToDate,
          SyncStatus.ConvergenceBlocked -> true
          SyncStatus.UpdateRequired -> persistedPause == null
          else -> false
        }
    if (outOfDate) status.value = SyncStatus.Pending
  }

  fun markOffline() = record(SyncStatus.Offline)

  fun record(result: SyncStatus) {
    status.value = result
    lastResult = result
    if (result.listed()) lastListingAt = clock.now()
  }

  /** A markers-only look keeps the pause shown and only tells whether the listing worked. */
  fun recordListing(result: SyncStatus, pause: SyncStatus?) {
    pause?.let { status.value = it }
    if (result.listed()) lastListingAt = clock.now()
  }

  fun endedUnreachable(): Boolean =
      lastResult == SyncStatus.Offline || lastResult == SyncStatus.DriveFull

  fun listingIsStale(): Boolean = lastListingAt?.let { clock.now() - it > LISTING_FRESH } ?: true
}

private val modesByStrength =
    listOf(CycleMode.MarkersOnly, CycleMode.CheckOnly, CycleMode.PublishOnly, CycleMode.Full)

private fun CycleMode.rank(): Int = modesByStrength.indexOf(this)
