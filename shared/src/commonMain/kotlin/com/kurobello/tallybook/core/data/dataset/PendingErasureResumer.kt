package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * How long the network must stay down while an erase is pending before the wait counts: the
 * platform can report a short "unavailable" while it switches networks or registers a callback.
 */
internal val OFFLINE_SETTLE: Duration = 2.seconds

private val SILENT_REFUSALS = setOf(ErasureRefusal.NoRetained, ErasureRefusal.ErasedElsewhere)

// A fixed message: a report must carry neither an ID nor a name.
private class PendingErasureFailedException :
    IllegalStateException("The pending Google erase could not be finished")

/** What decides whether a pending erase runs now. */
private data class Conditions(
    val pending: Boolean,
    val online: Boolean,
    val foreground: Boolean,
    val firstRunActive: Boolean,
) {
  val canResume: Boolean
    get() = pending && online && foreground && !firstRunActive
}

// A resume that already ran stays spent until the network or the foreground changes.
private fun Conditions.opensNewAttempt(before: Conditions?): Boolean =
    before == null || !pending || before.online != online || before.foreground != foreground

/**
 * Finishes by itself the Google erasure that the linked account's record carries a plan for: no
 * sheet, no tap and no re-authentication, only the verified silent token. It runs when the marked
 * account is the linked one, the network is up and the app is in the foreground (closing a session,
 * which an erase may need, completes only then), and it waits for the next of those otherwise. A
 * marked account that is not linked waits for its own sign-in; other accounts are unaffected. The
 * person's own run that ends incomplete while the network is up is resumed right away, once.
 *
 * Whether the person is watching decides how it ends. Opened with the network up it is the
 * [TransitionKind.EraseGoogleAccount] transition: the host draws its working text and the erase
 * ends on the welcome screen. After it waited offline the person has been using the guest, so it
 * finishes in the background without a blocking screen and leaves the open guest session as it is:
 * the link becomes a guest link, and the notice of the completed erase waits for the account's next
 * sign-in. A failure that is not the network is signalled on [failures] only for the first kind,
 * for a snackbar that offers [retry]; the silent kind ends the silence instead, so its next
 * attempt, at the next foreground with the network, is the first kind and says so if it fails
 * again. The wait counts only once the network stayed down for [OFFLINE_SETTLE]: the platform
 * reports a short "unavailable" when an app is reopened or switches networks.
 */
@Suppress("LongParameterList")
class PendingErasureResumer
internal constructor(
    private val erasure: GoogleAccountErasure,
    private val transitions: DatasetTransitions,
    private val retained: RetainedDatasetRepository,
    private val accountLinks: AccountLinkRepository,
    private val network: NetworkMonitor,
    private val foreground: AppForeground,
    private val scope: CoroutineScope,
    private val reporter: DataFailureReporter = DataFailureReporter.None,
    private val clock: Clock = Clock.System,
) {
  private val started = MutableStateFlow(false)
  private val failed = Channel<Unit>(Channel.CONFLATED)

  // Every read and write of the state below happens under it: the collector and a [retry] run on
  // different threads, and a lost write of [waitedOffline] flips a silent completion into a visible
  // one or the reverse. The whole decision and its resume are one critical section, so the next
  // one decides with what the previous resume learned.
  private val serial = Mutex()

  private var waitedOffline = false
  private var offlineSince: Instant? = null

  // Whether a resume started since pending, the network or the foreground last changed: the end of
  // the person's own run reevaluates the conditions, and a failed resume must not retry by itself.
  private var attempted = false
  private var previous: Conditions? = null

  /**
   * One signal per failure the person should hear about; the marker stays, [retry] runs it again.
   */
  val failures: Flow<Unit> = failed.receiveAsFlow()

  /** Idempotent: the Activity composes it on every start over a live process. */
  fun start() {
    if (started.compareAndSet(expect = false, update = true)) scope.launch { observe() }
  }

  /**
   * The person's tap on the failure: runs the erase again with the one interactive
   * re-authentication fallback, in the foreground transition so the working text shows meanwhile.
   * It does nothing when the linked account has no erase pending any more: it completed after the
   * failure was announced, and a retry would only announce a failure of work that is done.
   */
  fun retry() {
    scope.launch {
      serial.withLock { if (pendingForLinked().first()) resume(interactiveFallback = true) }
    }
  }

  private suspend fun observe() {
    combine(
            pendingForLinked(),
            network.available,
            foreground.isForeground,
            firstRunActive(),
            ::Conditions,
        )
        .distinctUntilChanged()
        .collect { conditions -> serial.withLock { onConditions(conditions) } }
  }

  private suspend fun onConditions(conditions: Conditions) {
    val before = previous
    previous = conditions
    if (conditions.opensNewAttempt(before)) attempted = false
    noteNetwork(conditions)
    if (conditions.canResume && !attempted) {
      attempted = true
      if (waitedOffline) resumeSilently() else resume(interactiveFallback = false)
    }
  }

  // The network is only observed down while the account is pending, and the wait counts once it
  // ends having lasted [OFFLINE_SETTLE]: a shorter report is the platform switching networks, and
  // the person is still looking at the app that was just reopened.
  private fun noteNetwork(conditions: Conditions) {
    when {
      !conditions.pending -> {
        waitedOffline = false
        offlineSince = null
      }
      !conditions.online -> if (offlineSince == null) offlineSince = clock.now()
      else -> {
        val since = offlineSince
        offlineSince = null
        if (since != null && clock.now() - since >= OFFLINE_SETTLE) waitedOffline = true
      }
    }
  }

  // The person's own run holds the marker it just wrote before it finishes; resuming then would
  // race it, and its caller reports its outcome. Its end is what lets the resume start.
  private fun firstRunActive(): Flow<Boolean> =
      transitions.state.map {
        (it as? TransitionState.Working)?.kind == TransitionKind.EraseGoogleAccount
      }

  private fun pendingForLinked(): Flow<Boolean> =
      combine(retained.state, accountLinks.link) { state, link ->
            val subject = ((link as? DataOutcome.Success)?.data as? AccountLink.Google)?.account
            val record = subject?.let {
              (state as? DataOutcome.Success)?.data?.recordOf(it.subject)
            }
            record?.googleErasePending != null
          }
          .distinctUntilChanged()

  private suspend fun resume(interactiveFallback: Boolean) {
    val outcome =
        transitions
            .runTransition(TransitionKind.EraseGoogleAccount) {
              erasure.resume(::reportProgress, ErasureLanding.WelcomeScreen, interactiveFallback)
            }
            .await()
    when (outcome) {
      null -> failed.trySend(Unit)
      is ErasureOutcome.Incomplete -> settle(outcome.reason, signal = true)
      // A wrong account in the interactive fallback is the person's own tap, so it is answered. The
      // two refusals with no message have nothing to say: the snackbar would be empty.
      is ErasureOutcome.Refused ->
          if (interactiveFallback && outcome.reason !in SILENT_REFUSALS) failed.trySend(Unit)
      ErasureOutcome.Erased -> Unit
    }
  }

  // The transition is not published, so nothing draws and no failure screen can follow; the lock is
  // still held, so no session opens or closes meanwhile.
  @Suppress("TooGenericExceptionCaught")
  private suspend fun resumeSilently() {
    try {
      val outcome = transitions.exclusively { erasure.resume({}, ErasureLanding.StayOnGuest) }
      when (outcome) {
        is ErasureOutcome.Incomplete -> settle(outcome.reason, signal = false)
        is ErasureOutcome.Refused -> waitedOffline = outcome.reason == ErasureRefusal.Offline
        ErasureOutcome.Erased -> Unit
      }
    } catch (error: CancellationException) {
      throw error
    } catch (_: Exception) {
      waitedOffline = false
      reporter.onFailure(DataOperation.GOOGLE_ERASE_RESUME, PendingErasureFailedException())
    }
  }

  // A connection that dropped mid-run is not a failure: the network coming back resumes it, and
  // that run is silent because the person kept using the guest meanwhile. Any other reason ends
  // the silence: the next attempt is the visible one, whose failure offers the retry.
  private fun settle(reason: DriveErasureReason, signal: Boolean) {
    waitedOffline = reason == DriveErasureReason.Offline
    if (!waitedOffline && signal) failed.trySend(Unit)
  }
}
