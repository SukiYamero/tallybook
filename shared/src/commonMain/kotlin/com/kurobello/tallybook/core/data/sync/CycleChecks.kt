package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncStep
import kotlin.time.Instant

/**
 * The checks that come before anything is decided from the listing: the dataset may publish, the
 * token belongs to its owner, an unsettled upload is settled, the listing is read, quarantined
 * files that Google's time has caught up with are released and the device clock agrees with
 * Google's.
 */
internal class CycleChecks(
    private val drive: OwnerDrive,
    private val clockGuard: ClockGuard,
    private val verifier: UploadVerifier,
    private val context: CycleContext,
) {
  /** The listing to analyze, or the status that ends the cycle. */
  suspend fun listing(mode: CycleMode): Step<Listing> =
      readyState()
          .andThen { token() }
          .andThen { reconcile() }
          .andThen { list() }
          .andThen { listing -> releaseFutureStamps(listing) }
          .andThen { listing -> checkClock(listing.serverTime, mode).map { listing } }

  /**
   * What a marker check needs and no more: the dataset may publish, the token is its owner's, the
   * listing names no erase of it. Nothing is settled, released or repaired.
   */
  suspend fun markers(): Step<Unit> = readyState().andThen { token() }.andThen { list() }.map {}

  /**
   * A dataset still being associated has nothing to publish, and one of another owner is not ours.
   */
  private suspend fun readyState(): Step<Unit> {
    val state = context.stateStore.read()
    return when {
      state == null || state.association != AssociationState.Ready -> Step.Stop(SyncStatus.Pending)
      state.ownerSubject != drive.owner.subject ->
          Step.Stop(SyncStatus.Failed("identity_mismatch", retryable = false))
      else -> Proceed
    }
  }

  private suspend fun token(): Step<Unit> =
      when (val granted = drive.grant()) {
        is GoogleAccessResult.Failure -> Step.Stop(granted.error.toStatus())
        is GoogleAccessResult.Success -> Proceed
      }

  private suspend fun reconcile(): Step<Unit> {
    context.step = SyncStep.RECONCILE
    val granted =
        drive.withFreshGrant(
            isUnauthorized = { it is ReconcileResult.Pending && it.error.isUnauthorized() }
        ) {
          verifier.reconcileStaged(it)
        }
    return when (granted) {
      is Granted.NoToken -> Step.Stop(granted.error.toStatus())
      is Granted.Value ->
          when (val result = granted.value) {
            is ReconcileResult.Pending -> Step.Stop(context.stopFor(result.error))
            is ReconcileResult.Acknowledged,
            ReconcileResult.Discarded -> Proceed
          }
    }
  }

  private suspend fun list(): Step<Listing> {
    context.step = SyncStep.LIST
    return context.listing(drive)
  }

  /**
   * Frees the files whose stamp Google's time has now passed, so they take part in this cycle's
   * analysis. It lives here, not in the apply: a lone quarantined change leaves nothing to apply,
   * and a quarantined base would otherwise stay excluded. Without a server time there is no bound.
   */
  private suspend fun releaseFutureStamps(listing: Listing): Step<Listing> {
    listing.serverTime?.let {
      context.stateStore.releaseFutureStamps(StampBound.limit(it).toEpochMilliseconds())
    }
    return Step.Ok(listing)
  }

  /** A missing server time proves nothing, so the cycle goes on without comparing. */
  private suspend fun checkClock(serverTime: Instant?, mode: CycleMode): Step<Unit> {
    val verdict = clockGuard.check(serverTime)
    return when {
      verdict == ClockCheck.DeviceClockOff -> {
        context.pause(SyncPause.CheckDate)
        Step.Stop(SyncStatus.CheckDate)
      }
      verdict == ClockCheck.Ok && serverTime != null && mode != CycleMode.CheckOnly ->
          repairStamps(serverTime)
      else -> Proceed
    }
  }

  private suspend fun repairStamps(serverTime: Instant): Step<Unit> =
      when (val repaired = clockGuard.repairFutureStamps(serverTime)) {
        is DataOutcome.Success -> Proceed
        is DataOutcome.Failure ->
            Step.Stop(
                if (repaired.error.cause is FutureStampViolation) {
                  SyncStatus.Failed("future_stamp", retryable = false)
                } else {
                  SyncStatus.Failed("local_storage", retryable = true)
                }
            )
      }
}
