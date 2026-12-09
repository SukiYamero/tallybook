package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.IdGenerator
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.sync.CompactionTuning
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler

/** The account every simulated device is linked to; its subject owns the dataset. */
internal val SIM_ACCOUNT = GoogleAccount("sim-subject", "sim@example.com", "Sim")

/** The node every simulated installation stamps with, fixed so a seed replays the same stamps. */
internal const val SIM_NODE = "5151515151515151"

/** Seconds after [SIM_START] are virtual: the test scheduler's time, never the wall clock's. */
internal val SIM_START: Instant = Instant.fromEpochMilliseconds(1_767_261_600_000)

/**
 * The device's clock: Google's time (the scheduler's virtual time) plus a [skew] a scenario can
 * change to make the clock wrong, jump forward or go back.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SimClock(private val scheduler: TestCoroutineScheduler) : Clock {
  var skew: Duration = Duration.ZERO

  fun trueNow(): Instant = SIM_START + scheduler.currentTime.milliseconds

  override fun now(): Instant = trueNow() + skew
}

/** The compaction thresholds a scenario lowers so compaction happens after a few uploads. */
internal class SimTuning : CompactionTuning {
  override var thresholds: CompactionThresholds =
      CompactionThresholds(changeCount = 3, minBytes = 1)
  override val forceHashMismatch: Boolean = false
}

internal class SimNetwork : NetworkMonitor {
  override val available = MutableStateFlow(true)
}

/** Ids that depend only on how many were asked for, so a replay creates the same rows. */
internal class SimIds : IdGenerator {
  private var next = 0

  override fun next(): String = "id-${(++next).toString().padStart(4, '0')}"
}

internal object SimInstallation : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(SIM_NODE)
}

/** Records every failure the data layer reports: in a simulation there must be none. */
internal class SimFailures : DataFailureReporter {
  val failures = mutableListOf<String>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    failures += "$operation: ${cause::class.simpleName} ${cause.message}"
  }
}

internal class SimGoogleClient : GoogleAccessClient {
  private var issued = 0

  override val isAvailable: Boolean = true

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> =
      GoogleAccessResult.Success(SIM_ACCOUNT)

  override suspend fun authorizeDrive(
      account: GoogleAccount
  ): GoogleAccessResult<DriveAccessGrant> = GoogleAccessResult.Success(grant())

  override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
      GoogleAccessResult.Success(grant())

  override suspend fun invalidate(grant: DriveAccessGrant) = Unit

  override suspend fun signOut(): GoogleAccessResult<Unit> = GoogleAccessResult.Success(Unit)

  private fun grant() = DriveAccessGrant("sim-token-${++issued}", GoogleScopes.driveAccess)
}

/** Timestamped lines of what a scenario did; printed when a seed fails. */
internal class SimLog(private val now: () -> Instant) {
  private val lines = mutableListOf<String>()

  fun add(text: String) {
    lines += "[${now() - SIM_START}] $text"
  }

  fun text(): String = lines.joinToString("\n")
}
