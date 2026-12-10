package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.IdGenerator
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.dataset.DatasetIdFactory
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.sync.CompactionTuning
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler

/** The account every single-account simulated device is linked to; its subject owns the dataset. */
internal val SIM_ACCOUNT_A = GoogleAccount("sim-subject", "sim@example.com", "Sim")

/** The second account of a phone that holds several; only the multi-account tests use it. */
internal val SIM_ACCOUNT_B = GoogleAccount("sim-subject-b", "sim-b@example.com", "Sim B")

internal val SIM_ACCOUNT = SIM_ACCOUNT_A

/** The node of the first simulated installation, fixed so a seed replays the same stamps. */
internal const val SIM_NODE = "5151515151515151"

/**
 * Who a simulated device is: its [index] (also its view of the drive), the `node` its installation
 * stamps with and the [idPrefix] that keeps the row IDs it generates apart from every other
 * device's. Device 0 keeps the single-device values.
 */
internal data class SimIdentity(val index: Int, val node: String, val idPrefix: String) {
  companion object {
    private val NODES = listOf(SIM_NODE, "6262626262626262", "7373737373737373")
    private val PREFIXES = listOf("id", "b", "c")

    const val MAX_DEVICES = 3

    fun of(index: Int): SimIdentity {
      require(index in 0 until MAX_DEVICES) { "A world has at most $MAX_DEVICES devices" }
      return SimIdentity(index, NODES[index], PREFIXES[index])
    }
  }
}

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
internal class SimIds(private val prefix: String = "id") : IdGenerator {
  private var next = 0

  override fun next(): String = "$prefix-${(++next).toString().padStart(4, '0')}"
}

internal class SimInstallation(private val node: String = SIM_NODE) : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success(node)
}

/**
 * The dataset IDs a device creates, in the order given: the device that holds the lower one wins a
 * race. Once they run out, or when none were given, the IDs are a fixed sequence of the device, so
 * a replay creates the same datasets. The placeholder owner the inspection asks for does not
 * consume one: it names nothing that exists.
 */
internal class SimDatasetIds(vararg ordered: String) : DatasetIdFactory {
  private val queue = ArrayDeque(ordered.map { checkNotNull(DatasetId.parse(it)) })
  private var generated = 0
  private var inspecting = false

  /** What is handed out once the prepared IDs run out. */
  var fallbackTag = "a"

  /** Every real ID handed out so far, in order. */
  val issued = mutableListOf<DatasetId>()

  /** The next dataset this device creates gets [id], ahead of the fixed sequence. */
  fun enqueue(id: String) {
    queue.addLast(checkNotNull(DatasetId.parse(id)))
  }

  override fun next(): DatasetId {
    if (inspecting) return PLACEHOLDER
    val id =
        queue.removeFirstOrNull()
            ?: checkNotNull(
                DatasetId.parse("$fallbackTag-dataset-${(++generated).toString().padStart(4, '0')}")
            )
    issued += id
    return id
  }

  /** Runs [block] with the factory answering the inspection's placeholder owner. */
  suspend fun <T> forInspection(block: suspend () -> T): T {
    inspecting = true
    try {
      return block()
    } finally {
      inspecting = false
    }
  }

  private companion object {
    val PLACEHOLDER = checkNotNull(DatasetId.parse("inspection-placeholder"))
  }
}

/** Records every failure the data layer reports: in a simulation there must be none. */
internal class SimFailures : DataFailureReporter {
  val failures = mutableListOf<String>()

  override fun onWrite(operation: DataOperation) = Unit

  override fun onFailure(operation: DataOperation, cause: Throwable) {
    failures += "$operation: ${cause::class.simpleName} ${cause.message}"
  }
}

/**
 * The Google accounts of one simulated phone, as the operating system holds them: which account's
 * credential the app gets now ([current]) and the tokens it issues. It belongs to the device, so a
 * process restart keeps it, as it keeps the files. A token is `sim-token:<subject>:<n>`: the fake
 * Drive routes a call to the folder of the subject the token names, and the fake UserInfo answers
 * it, so an account can only ever reach its own files.
 *
 * The phone starts with [SIM_ACCOUNT_A] as the current account, which is what every single-account
 * simulation relies on; [SimGoogleClient.authorizeDrive] makes the account the person authorizes
 * the current one and [SimGoogleClient.signOut] clears it.
 */
internal class SimAccounts(initial: GoogleAccount? = SIM_ACCOUNT_A) {
  var current: GoogleAccount? = initial
    private set

  private var issued = 0

  /** Every `signOut` of the platform client so far: recovery's sign-out needs no Drive call. */
  var signOuts = 0
    private set

  /** How many times the person was asked to pick an account: the interactive part of a sign-in. */
  var pickerOpens = 0
    private set

  /** How many times the person was asked to authorize Drive. */
  var authorizations = 0
    private set

  /**
   * The silent token is refused until the person authorizes Drive again, as when the consent was
   * revoked in Google's settings.
   */
  var consentRevoked = false

  /** The account the picker answers instead of the current one, as when the wrong one is tapped. */
  var pickerChoice: GoogleAccount? = null

  internal fun picker() {
    pickerOpens++
  }

  internal fun authorized() {
    authorizations++
    consentRevoked = false
  }

  fun client(): GoogleAccessClient = SimGoogleClient(this)

  internal fun choose(account: GoogleAccount) {
    current = account
  }

  internal fun clear() {
    current = null
    signOuts++
  }

  internal fun grantFor(account: GoogleAccount) =
      DriveAccessGrant("$TOKEN_PREFIX${account.subject}:${++issued}", GoogleScopes.driveAccess)

  /** A UserInfo endpoint that answers the subject the bearer token names. */
  fun userInfoEngine(testDispatcher: CoroutineDispatcher): MockEngine =
      MockEngine(
          MockEngineConfig().apply {
            dispatcher = testDispatcher
            addHandler { request ->
              val subject =
                  request.headers[HttpHeaders.Authorization]
                      ?.removePrefix("Bearer ")
                      ?.let(::subjectOf)
              if (subject == null) {
                respond("", HttpStatusCode.Unauthorized)
              } else {
                respond(
                    """{"sub":"$subject"}""",
                    HttpStatusCode.OK,
                    headersOf(HttpHeaders.ContentType, "application/json"),
                )
              }
            }
          }
      )

  companion object {
    private const val TOKEN_PREFIX = "sim-token:"

    /** The account a token was issued to; `null` for one that names none (a unit test's own). */
    fun subjectOf(token: String): String? =
        token
            .takeIf { it.startsWith(TOKEN_PREFIX) }
            ?.removePrefix(TOKEN_PREFIX)
            ?.substringBeforeLast(':')
  }
}

internal class SimGoogleClient(private val accounts: SimAccounts) : GoogleAccessClient {
  override val isAvailable: Boolean = true

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> {
    accounts.picker()
    return (accounts.pickerChoice ?: accounts.current)?.let { GoogleAccessResult.Success(it) }
        ?: GoogleAccessResult.Failure(GoogleAccessError.Cancelled)
  }

  override suspend fun authorizeDrive(
      account: GoogleAccount
  ): GoogleAccessResult<DriveAccessGrant> {
    accounts.choose(account)
    accounts.authorized()
    return GoogleAccessResult.Success(accounts.grantFor(account))
  }

  override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
      accounts.current
          ?.takeUnless { accounts.consentRevoked }
          ?.let { GoogleAccessResult.Success(accounts.grantFor(it)) }
          ?: GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)

  override suspend fun invalidate(grant: DriveAccessGrant) = Unit

  override suspend fun signOut(): GoogleAccessResult<Unit> {
    accounts.clear()
    return GoogleAccessResult.Success(Unit)
  }
}

/**
 * Timestamped lines of what a scenario did; printed when a seed fails. A [tagged] log writes to the
 * same lines, marking each with its device.
 */
internal class SimLog
private constructor(
    private val now: () -> Instant,
    private val lines: MutableList<String>,
    private val tag: String,
) {
  constructor(now: () -> Instant) : this(now, mutableListOf(), "")

  fun add(text: String) {
    lines += "[${now() - SIM_START}] $tag$text"
  }

  fun tagged(device: Int): SimLog = SimLog(now, lines, "d$device ")

  fun text(): String = lines.joinToString("\n")
}
