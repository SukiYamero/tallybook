package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereSink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.CompactionPlan
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.map
import com.kurobello.tallybook.core.network.google.withDriveBackoff
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.delay

/** One step of a cycle: a value to carry on with, or the status that ends the cycle. */
internal sealed interface Step<out T> {
  data class Ok<out T>(val value: T) : Step<T>

  data class Stop(val status: SyncStatus) : Step<Nothing>
}

internal val Proceed: Step<Unit> = Step.Ok(Unit)

/** Runs [next] on the value of an [Step.Ok]; a [Step.Stop] passes through. */
internal inline fun <T, R> Step<T>.andThen(next: (T) -> Step<R>): Step<R> =
    when (this) {
      is Step.Ok -> next(value)
      is Step.Stop -> this
    }

internal inline fun <T, R> Step<T>.map(transform: (T) -> R): Step<R> = andThen {
  Step.Ok(transform(it))
}

/**
 * What compaction and cleanup (task17) plug into the end of a [SyncCycle]. A returned
 * [SyncStatus.UpToDate] means the step finished and the cycle goes on; any other status ends the
 * cycle with it.
 */
internal interface CompactionHook {
  suspend fun cleanUp(grant: DriveAccessGrant): SyncStatus

  suspend fun compact(grant: DriveAccessGrant, plan: CompactionPlan): SyncStatus

  data object None : CompactionHook {
    override suspend fun cleanUp(grant: DriveAccessGrant): SyncStatus = Idle

    override suspend fun compact(grant: DriveAccessGrant, plan: CompactionPlan): SyncStatus = Idle

    private val Idle = SyncStatus.UpToDate(Instant.DISTANT_PAST)
  }
}

/**
 * Lets a corrupt-marker report out once per process. An [OwnerDrive] lives only as long as its
 * dataset session (and is rebuilt per call elsewhere), so the guard must be a process-wide
 * singleton, never a field of the drive.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class EraseMarkerReportGate {
  private val claimed = AtomicBoolean(false)

  /** `true` for the first caller of the process, `false` for every later one. */
  fun claim(): Boolean = claimed.compareAndSet(expectedValue = false, newValue = true)
}

/** The result of a call made with a verified grant. */
internal sealed interface Granted<out T> {
  data class NoToken(val error: GoogleAccessError) : Granted<Nothing>

  data class Value<out T>(val value: T) : Granted<T>
}

/**
 * Drive calls for one dataset owner: every call carries a grant proven to belong to [owner], a
 * `401` invalidates it and retries once, and rate limits and server errors back off with jitter
 * ([pause] is injectable so tests need no real time). [telemetry] only hears about corrupt erase
 * markers, once per process through [markerReports].
 */
internal class OwnerDrive(
    val owner: Dataset.Google,
    private val tokens: VerifiedDriveTokens,
    val remote: SyncRemote,
    private val pause: suspend (Duration) -> Unit = { delay(it) },
    private val telemetry: SyncTelemetry = SyncTelemetry.None,
    private val markerReports: EraseMarkerReportGate = EraseMarkerReportGate(),
) {
  suspend fun grant(): GoogleAccessResult<DriveAccessGrant> = tokens.forOwner(owner)

  suspend fun <T> call(
      block: suspend SyncRemote.(DriveAccessGrant) -> GoogleApiResult<T>
  ): DriveCall<T> =
      tokens.withGrant(owner) { grant -> withDriveBackoff(pause = pause) { remote.block(grant) } }

  /**
   * The listing every consumer works on: the erase markers and every file of a dataset a marker
   * names are in [Listing.erasure], not in [Listing.files]. Only the erasure and the debug tools
   * read [listingRaw].
   */
  suspend fun listing(): DriveCall<Listing> =
      when (val raw = listingRaw()) {
        is DriveCall.NoToken -> raw
        is DriveCall.Completed ->
            DriveCall.Completed(
                raw.result.map { it.hidingErased().also(::reportUnreadableMarkers) }
            )
      }

  suspend fun listingRaw(): DriveCall<Listing> = call { list(it) }

  private fun reportUnreadableMarkers(listing: Listing) {
    val unreadable = listing.erasure.unreadableMarkers.size
    if (unreadable == 0 || !markerReports.claim()) return
    telemetry.event(
        SyncReport(
            SyncEventKey.ERASE_MARKER_UNREADABLE,
            reason = SyncReasonCode.MARKER_INVALID,
            counts = mapOf(SyncCountKey.MARKERS to unreadable),
        )
    )
  }

  /** For operations that take a grant but make their own requests, such as the upload verifier. */
  suspend fun <T> withFreshGrant(
      isUnauthorized: (T) -> Boolean,
      block: suspend (DriveAccessGrant) -> T,
  ): Granted<T> =
      when (val first = grant()) {
        is GoogleAccessResult.Failure -> Granted.NoToken(first.error)
        is GoogleAccessResult.Success -> {
          val result = block(first.value)
          if (isUnauthorized(result)) retry(first.value, block) else Granted.Value(result)
        }
      }

  private suspend fun <T> retry(
      rejected: DriveAccessGrant,
      block: suspend (DriveAccessGrant) -> T,
  ): Granted<T> {
    tokens.invalidate(rejected)
    return when (val fresh = grant()) {
      is GoogleAccessResult.Failure -> Granted.NoToken(fresh.error)
      is GoogleAccessResult.Success -> Granted.Value(block(fresh.value))
    }
  }
}

/**
 * What the pieces of one [SyncCycle] share: the sync tables, telemetry, checkpoints and time, and
 * the single place where a failure becomes a status (and, for Drive full, a persisted pause).
 * [step] is the last step the running cycle reached; a cycle runs alone, so one field is enough.
 *
 * [sessionIsCurrent] says whether the dataset session that started the cycle is still the open one;
 * it is checked right before a file is created. [erasedElsewhere] hears when an erase marker names
 * the open dataset.
 */
// Everything one cycle shares is passed in once, so each piece reads the same collaborators.
@Suppress("LongParameterList")
internal class CycleContext(
    val stateStore: SyncStateStore,
    val telemetry: SyncTelemetry = SyncTelemetry.None,
    val checkpoints: SyncCheckpoints = SyncCheckpoints.None,
    val clock: Clock = Clock.System,
    val sessionIsCurrent: () -> Boolean = { true },
    compaction: CompactionHook = CompactionHook.None,
    internal val erasedElsewhere: ErasedElsewhereSink = ErasedElsewhereSink.None,
) {
  private val sweeper = StraySweeper(telemetry)

  /** Set once when the cycle is assembled: the compactor is built over this context. */
  var compaction: CompactionHook = compaction

  var step: SyncStep = SyncStep.TOKEN

  suspend fun pause(reason: SyncPause, detail: String? = null) {
    stateStore.pause(reason, detail)
    telemetry.breadcrumb(SyncBreadcrumb.Pause(reason))
  }

  suspend fun stopFor(error: GoogleApiError): SyncStatus {
    if (error == GoogleApiError.StorageFull) {
      pause(SyncPause.DriveFull)
      telemetry.event(SyncReport(SyncEventKey.DRIVE_FULL, step = step))
    }
    return error.toStatus()
  }

  /** Called at the start of every cycle: the stray sweep's delete budget is per cycle. */
  fun startCycle() = sweeper.startCycle()

  /**
   * The one way a cycle reads the listing. A marker naming [drive]'s own dataset ends the cycle
   * before anything is decided from it: the clock check, the analysis (which could converge this
   * erased data into another dataset), apply, publish and compaction never see it. Either way the
   * strays of every marked dataset are swept. The erase itself is not done here: closing the
   * session joins the cycle, so the sink only records the request.
   */
  suspend fun listing(drive: OwnerDrive): Step<Listing> =
      settle(drive.listing()).andThen { listing ->
        val erasure = listing.erasure
        sweeper.sweep(drive, erasure)
        if (erasure.names(drive.owner.id)) {
          telemetry.breadcrumb(SyncBreadcrumb.ErasedElsewhere)
          erasedElsewhere.requested(
              drive.owner,
              erasure.erasedIds,
              erasure.deviceFor(drive.owner.id),
          )
          Step.Stop(SyncStatus.ErasedElsewhere)
        } else {
          Step.Ok(listing)
        }
      }

  /**
   * [listing] for a step that can do without it: any failure is `null` and the step is skipped, but
   * an erase marker still ends the cycle.
   */
  suspend fun listingOrNull(drive: OwnerDrive): Step<Listing?> =
      when (val listed = listing(drive)) {
        is Step.Ok -> listed
        is Step.Stop -> if (listed.status == SyncStatus.ErasedElsewhere) listed else Step.Ok(null)
      }

  suspend fun <T> settle(call: DriveCall<T>): Step<T> =
      when (call) {
        is DriveCall.NoToken -> Step.Stop(call.error.toStatus())
        is DriveCall.Completed ->
            when (val result = call.result) {
              is GoogleApiResult.Success -> Step.Ok(result.value)
              is GoogleApiResult.Failure -> Step.Stop(stopFor(result.error))
            }
      }
}

internal fun GoogleApiError.isUnauthorized(): Boolean = this == GoogleApiError.Unauthorized

internal fun GoogleApiError.toStatus(): SyncStatus =
    when (this) {
      GoogleApiError.Unauthorized -> SyncStatus.ConsentRequired
      GoogleApiError.StorageFull -> SyncStatus.DriveFull
      GoogleApiError.Network -> SyncStatus.Offline
      GoogleApiError.PermissionDenied -> SyncStatus.Failed("permission_denied", retryable = false)
      GoogleApiError.Configuration -> SyncStatus.Failed("configuration", retryable = false)
      GoogleApiError.RateLimited -> SyncStatus.Failed("rate_limited", retryable = true)
      GoogleApiError.Transient -> SyncStatus.Failed("transient", retryable = true)
      GoogleApiError.NotFound -> SyncStatus.Failed("not_found", retryable = true)
      GoogleApiError.Conflict -> SyncStatus.Failed("conflict", retryable = true)
      GoogleApiError.InvalidResponse -> SyncStatus.Failed("invalid_response", retryable = true)
    }

internal fun GoogleAccessError.toStatus(): SyncStatus =
    when (this) {
      GoogleAccessError.ConsentRequired,
      GoogleAccessError.Unauthorized -> SyncStatus.ConsentRequired
      GoogleAccessError.Network -> SyncStatus.Offline
      GoogleAccessError.IdentityMismatch ->
          SyncStatus.Failed("identity_mismatch", retryable = false)
      GoogleAccessError.ConfigurationMissing ->
          SyncStatus.Failed("configuration", retryable = false)
      GoogleAccessError.Unavailable -> SyncStatus.Failed("unavailable", retryable = false)
      GoogleAccessError.PermissionDenied ->
          SyncStatus.Failed("permission_denied", retryable = false)
      GoogleAccessError.InvalidResponse -> SyncStatus.Failed("invalid_response", retryable = true)
      GoogleAccessError.RateLimited -> SyncStatus.Failed("rate_limited", retryable = true)
      GoogleAccessError.RemoteFailure -> SyncStatus.Failed("transient", retryable = true)
      GoogleAccessError.LocalStorage -> SyncStatus.Failed("local_storage", retryable = true)
      GoogleAccessError.Cancelled,
      GoogleAccessError.Busy,
      GoogleAccessError.MigrationPending,
      GoogleAccessError.MigrationPendingOffline,
      GoogleAccessError.CleanupPending -> SyncStatus.Failed("busy", retryable = true)
    }
