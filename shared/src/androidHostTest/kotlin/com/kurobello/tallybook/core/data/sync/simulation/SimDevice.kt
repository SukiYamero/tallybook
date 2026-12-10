package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.CategorySeedProvider
import com.kurobello.tallybook.core.data.CuentaSeedProvider
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.DeviceLocaleProvider
import com.kurobello.tallybook.core.data.IdGenerator
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.PreferencesFile
import com.kurobello.tallybook.core.data.PreferencesPathProvider
import com.kurobello.tallybook.core.data.TimeZoneProvider
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.AccountLinkRepositoryImpl
import com.kurobello.tallybook.core.data.auth.DriveAccessVerifier
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.auth.OwnerReauthentication
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.DatasetAssociation
import com.kurobello.tallybook.core.data.dataset.DatasetIdFactory
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GoogleAccountErasure
import com.kurobello.tallybook.core.data.dataset.PendingErasureResumer
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepositoryImpl
import com.kurobello.tallybook.core.data.dataset.RetainedRecord
import com.kurobello.tallybook.core.data.dataset.datasetScopeQualifier
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.data.platform.DeviceModel
import com.kurobello.tallybook.core.data.platform.NetworkMonitor
import com.kurobello.tallybook.core.data.sync.CompactionTuning
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.RecordingSyncTelemetry
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.choice.AndroidProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyName
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyStore
import com.kurobello.tallybook.core.data.voice.UnavailableVoiceDictation
import com.kurobello.tallybook.core.data.voice.VoiceDictation
import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import com.kurobello.tallybook.di.DispatcherQualifier
import com.kurobello.tallybook.di.ScopeQualifier
import com.kurobello.tallybook.di.appModulesFor
import java.io.File
import java.io.IOException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.datetime.TimeZone
import org.koin.core.KoinApplication
import org.koin.core.qualifier.named
import org.koin.dsl.koinApplication
import org.koin.dsl.module

/** Where in the sync protocol a scenario kills the device: the [nth] time [point] is reached. */
internal data class KillPlan(val point: SyncCheckpoint, val nth: Int) {
  override fun toString(): String = "$point#$nth"
}

/**
 * A device held at a checkpoint: the [nth] time it reaches [point], counted from the moment the
 * gate was armed, its sync waits here until [release]. Nothing is timed, so the held device stays
 * put for as long as the other devices run.
 */
internal class Gate internal constructor(val device: Int, val point: SyncCheckpoint, val nth: Int) {
  private val open = CompletableDeferred<Unit>()

  /** How many times the device reached [point] since the gate was armed. */
  var hits = 0
    internal set

  /** The device is waiting here right now. */
  var isHeld = false
    private set

  var isReleased = false
    private set

  /** Lets the device go on. A gate whose device died while held ignores it. */
  fun release() {
    isReleased = open.complete(Unit) || isReleased
  }

  internal suspend fun hold() {
    isHeld = true
    try {
      open.await()
    } finally {
      isHeld = false
    }
  }

  internal fun abandon() {
    isHeld = false
    open.completeExceptionally(CancellationException("the device died while held at $this"))
  }

  override fun toString(): String = "gate d$device $point#$nth"
}

/** How the simulated access verifier treats Drive. */
internal enum class AccessCheck {
  Skipped,
  CreatesAndDeletes,

  /**
   * The next check cannot confirm its cleanup and answers `CleanupPending`; later ones clean up.
   */
  StrandsOnce,
}

/** One booted app process: its Koin graph, its drivers and its file-backed stores. */
private class Process(val app: KoinApplication, val drivers: FileDatabaseDriverFactory) {
  val koin
    get() = app.koin

  fun close() {
    koin.get<CoroutineScope>(named(ScopeQualifier.APPLICATION)).cancel()
    koin.get<ActiveDatasetController>().active.value.let { active ->
      (active as? ActiveDataset.Open)?.session?.jobs?.cancel()
      (active as? ActiveDataset.Closing)?.session?.jobs?.cancel()
    }
    drivers.drivers.forEach { it.close() }
    koin.get<PreferencesDataStoreFactory>().close()
    app.close()
  }
}

/**
 * A device: files on disk, a virtual clock and the production app graph booted over them with Koin,
 * as `KoinInit` does, with only the platform edges replaced (Drive, Google, connectivity,
 * dispatchers, clock, ids, checkpoints, compaction thresholds).
 *
 * A kill is a snapshot, not a shutdown. The whole data directory is copied at the kill instant,
 * before anything is closed or flushed, and the next [boot] starts over that copy; whatever the
 * dying process still writes while it is torn down goes to the abandoned directory. [drive] and the
 * device's by-hand fakes outlive the process. The device reaches the drive through its own view, so
 * its calls, lag and faults are its own.
 *
 * @param directory where this device keeps one data directory per incarnation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SimDevice(
    private val scheduler: TestCoroutineScheduler,
    private val directory: File,
    val drive: FakeDrive,
    val log: SimLog,
    val clock: SimClock,
    val identity: SimIdentity = SimIdentity.of(0),
    val datasetIds: SimDatasetIds = SimDatasetIds(),
    val accounts: SimAccounts = SimAccounts(),
) {
  val tuning = SimTuning()

  /** Failures armed on the device's stores. */
  val faults = SimStoreFaults()

  /**
   * What the Drive access check does. The default creates nothing, as every simulation before the
   * erasure matrix assumed; [AccessCheck.CreatesAndDeletes] makes the verifier of linking and of
   * the reauthentication leave and clean up its temporary `access-check` file in the account's own
   * folder, and [AccessCheck.StrandsOnce] leaves it behind once, unconfirmed.
   */
  var accessCheck = AccessCheck.Skipped
  private var accessChecks = 0
  val network = SimNetwork()

  /** The name the device's erase marker carries: a fake, never the name of a real device. */
  val deviceModel = SimDeviceModel(SIM_DEVICE_NAME)

  /**
   * Whether a booted process starts [PendingErasureResumer], as the app does. A test that must
   * observe the pending state of an unfinished erase before anything resumes it turns this off and
   * calls [startResumer] itself.
   */
  var autoResume = true

  /**
   * Whether the network goes down at the instant a planned kill fires, so the next process boots
   * with no connection: a phone that lost power and signal together.
   */
  var offlineAtDeath = false
  val failures = SimFailures()
  val telemetry = RecordingSyncTelemetry()

  val index: Int
    get() = identity.index

  /** This device's connection to the drive. */
  val view: FakeDrive.View = drive.view(identity.index)

  /**
   * The account erasures this device ran and the reactions it made to another device's, oldest
   * first; only the last one may still be open.
   */
  val erasureWindows = mutableListOf<ErasureWindow>()

  private val openErasure: ErasureWindow?
    get() = erasureWindows.lastOrNull()?.takeIf { it.isOpen }

  /** The device erased the account's data on its own or reacted to another device's erase. */
  val leftAccount: Boolean
    get() = erasureWindows.isNotEmpty()

  init {
    datasetIds.fallbackTag = ('a' + identity.index).toString()
    faults.onLocked = { kind ->
      val open = openErasure
      if (open == null && kind == ErasureKind.Reaction) {
        erasureWindows +=
            ErasureWindow(index, drive.audit.size, kind, view.calls.size).also {
              it.markedAt = it.startSeq
            }
      } else if (open != null && open.markedAt == null) {
        open.markedAt = drive.audit.size
      }
    }
  }

  private val dispatcher: CoroutineDispatcher = StandardTestDispatcher(scheduler)
  val ids = SimIds(identity.idPrefix)
  private val checkpointCounts = mutableMapOf<SyncCheckpoint, Int>()
  private var process: Process? = null
  private var incarnation = 0

  /** The data directory the running (or next) process uses. */
  private var files: File = File(directory, "data-0")

  /** The copy taken at the kill instant, waiting for the next boot. */
  private var snapshot: File? = null

  var killPlan: KillPlan? = null
    private set

  /** Set by the checkpoint hook when the plan fired; [advance] restarts the device on seeing it. */
  var killed = false
    private set

  var boots = 0
    private set

  private val gates = mutableListOf<Gate>()

  /** The checkpoints where a planned kill fired. */
  val kills = mutableListOf<SyncCheckpoint>()

  val isBooted: Boolean
    get() = process != null

  val koin
    get() = checkNotNull(process) { "The device is not booted" }.koin

  val session: DatasetSession
    get() =
        checkNotNull(
            (koin.get<ActiveDatasetController>().active.value as? ActiveDataset.Open)?.session
        )

  val isGoogleOpen: Boolean
    get() {
      val open = koin.get<ActiveDatasetController>().active.value as? ActiveDataset.Open
      return open?.session?.dataset is Dataset.Google
    }

  inline fun <reified T : Any> inSession(): T = session.scope.get()

  fun arm(plan: KillPlan) {
    killPlan = plan
    checkpointCounts.clear()
    log.add("arm kill $plan")
  }

  fun disarm() {
    killPlan = null
  }

  /**
   * Holds the device the [nth] time it reaches [point] from now on, whatever process runs it: the
   * count survives a restart. It may be armed together with a kill plan; at the same hit the gate
   * holds first, so the kill falls once the gate is released.
   */
  fun suspendAt(point: SyncCheckpoint, nth: Int): Gate {
    require(nth >= 1) { "nth counts from 1" }
    return Gate(index, point, nth).also {
      gates += it
      log.add("arm $it")
    }
  }

  /** The gates that were reached and have not been released: a scenario forgot to let go. */
  fun heldGates(): List<Gate> = gates.filter { it.isHeld }

  private suspend fun holdAtGates(point: SyncCheckpoint) {
    val reached = gates.filter { it.point == point && !it.isReleased }
    val fired = reached.filter { ++it.hits == it.nth }
    val bootAtHit = boots
    for (gate in fired) {
      log.add("HELD at $gate")
      gate.hold()
      if (boots != bootAtHit || process == null) {
        throw CancellationException("$gate was released after the device died")
      }
      log.add("released $gate")
    }
  }

  private var failPlan: SyncCheckpoint? = null

  /**
   * The next time the device reaches [point] the work there fails with an ordinary error, once: a
   * failure the code handles, as opposed to the process death of a [KillPlan].
   */
  fun failAt(point: SyncCheckpoint) {
    failPlan = point
    log.add("arm failure at $point")
  }

  private val checkpoints = SyncCheckpoints { point ->
    holdAtGates(point)
    if (point == ErasureSteps.checkpoint(ErasureSteps.RecordCleared)) {
      openErasure?.let { it.clearedAt = drive.audit.size }
    }
    val plan = killPlan
    if (plan != null && plan.point == point) {
      val seen = (checkpointCounts[point] ?: 0) + 1
      checkpointCounts[point] = seen
      if (seen == plan.nth) {
        killPlan = null
        kills += point
        dieNow("$plan")
      }
    }
    if (failPlan == point) {
      failPlan = null
      log.add("FAIL at $point")
      throw IOException("injected failure at $point")
    }
  }

  /**
   * The process dies at this instant: the files are copied as they are, the databases stop
   * answering and the open session's jobs are cancelled. The exception unwinds the work that was
   * running, the way a death leaves none of it to finish.
   */
  private fun dieNow(where: String): Nothing {
    killed = true
    log.add("KILL at $where")
    if (offlineAtDeath) setNetwork(false)
    snapshot = snapshotFiles()
    process?.drivers?.die()
    (koin.get<ActiveDatasetController>().active.value as? ActiveDataset.Open)
        ?.session
        ?.jobs
        ?.cancel()
    throw CancellationException("simulated process death at $where")
  }

  /**
   * The process dies right before the [nth] call of [op] to Drive takes effect, counted from now,
   * as if the phone lost power with the request not yet sent.
   */
  fun killBeforeDriveCall(op: DriveOp, nth: Int) {
    view.onCall(op, nth) { dieNow("Drive $op #$nth") }
  }

  /** Boots a process over the files and waits until startup selection has opened a dataset. */
  suspend fun boot() {
    check(process == null) { "Already booted" }
    boots++
    killed = false
    files.mkdirs()
    val drivers = FileDatabaseDriverFactory(files)
    val app = koinApplication {
      allowOverride(true)
      modules(appModulesFor(false).map { it.isolatedCopy() } + simModule(drivers, files))
    }
    process = Process(app, drivers)
    view.deleteProbe = ::deleteEvidence
    koin.get<AppForeground>().set(true)
    koin.get<DatasetTransitions>().start()
    if (autoResume) startResumer()
    settleUntil("a dataset opens") {
      koin.get<ActiveDatasetController>().active.value is ActiveDataset.Open
    }
    log.add("boot #$boots opened ${session.dataset.javaClass.simpleName}")
  }

  /** The app's own finisher of an unfinished erase; idempotent, as the Activity composes it. */
  fun startResumer() = resumer.start()

  val resumer: PendingErasureResumer
    get() = koin.get()

  /**
   * The process dies where it stands: what is on disk at this instant is what the next boot finds.
   * The old process is then torn down over the abandoned directory.
   */
  fun kill() {
    if (process == null) return
    val survivors = snapshot ?: snapshotFiles()
    process?.drivers?.die()
    gates.filter { it.isHeld }.forEach(Gate::abandon)
    process?.close()
    process = null
    snapshot = null
    files = survivors
  }

  /** Ends the test: tears the process down without taking a snapshot nobody will boot from. */
  fun close() {
    gates.filter { it.isHeld }.forEach(Gate::abandon)
    process?.close()
    process = null
  }

  /**
   * A copy of the data directory as the disk holds it now: every database with its sidecars, every
   * DataStore file and any directory, journal and temp file included, as a SIGKILL leaves them.
   */
  private fun snapshotFiles(): File =
      File(directory, "data-${++incarnation}").also { files.copyRecursively(it) }

  /** The app starts again over the same files and comes to the foreground. */
  suspend fun restart() {
    kill()
    boot()
    session.onForeground()
  }

  suspend fun restartIfKilled() {
    if (killed) restart()
  }

  /**
   * Lets [duration] of virtual time pass, running everything due. A kill that fires meanwhile
   * restarts the device at once and the rest of the time passes on the new process.
   */
  suspend fun advance(duration: Duration) {
    var remaining = duration
    while (remaining > Duration.ZERO) {
      val slice = if (killPlan != null) minOf(remaining, 1.seconds) else remaining
      scheduler.advanceTimeBy(slice.inWholeMilliseconds)
      scheduler.runCurrent()
      remaining -= slice
      restartIfKilled()
    }
  }

  /** Lets time pass, one second at a time, until [gate] holds the device; fails after [limit]. */
  suspend fun advanceUntilHeld(gate: Gate, limit: Duration = 10.minutes) {
    var waited = Duration.ZERO
    while (!gate.isHeld) {
      check(waited < limit) { "$gate was not reached within $limit" }
      advance(1.seconds)
      waited += 1.seconds
    }
  }

  /** Runs what is due at the current instant, restarting after a kill. */
  suspend fun settle() = advance(1.milliseconds)

  suspend fun settleUntil(what: String, condition: () -> Boolean) {
    repeat(MAX_SETTLE_ROUNDS) {
      if (condition()) return
      scheduler.runCurrent()
      if (condition()) return
      scheduler.advanceTimeBy(1)
    }
    error("Timed out waiting for: $what")
  }

  suspend fun backUpNow() {
    val status =
        try {
          inSession<SyncCoordinator>().backUpNow()
        } catch (error: CancellationException) {
          if (!killed) throw error
          null
        }
    log.add("backUpNow -> $status")
    settle()
  }

  fun foreground() = session.onForeground()

  fun background() = session.onBackground()

  fun setNetwork(available: Boolean) {
    network.available.value = available
    view.down = !available
  }

  /** The Google account the phone's credential state holds now. */
  val currentAccount: GoogleAccount?
    get() = accounts.current

  suspend fun linkAccount(account: GoogleAccount = SIM_ACCOUNT) {
    val result = koin.get<AccountLinkRepository>().connectDrive(account)
    check(result is GoogleAccessResult.Success) { "connectDrive failed: $result" }
    log.add("linked ${account.email}")
    settle()
  }

  /** Signs out as the person does: the link is cleared and the welcome screen shows. */
  suspend fun signOut() {
    koin.get<DatasetTransitions>().signOut().join()
    log.add("signOut")
    settle()
  }

  fun association(): DatasetAssociation = koin.get()

  /** The folder the running (or next) process keeps its databases, stores and copies in. */
  val dataDirectory: File
    get() = files

  /**
   * The Google erasure as the person runs it: the preflight, then (when [reauthenticated]) the
   * owner's fresh authentication, then the erasure itself. [afterReauthentication] runs between the
   * two, for arming what must count only the erasure's own Drive calls. `null` when a planned kill
   * ended the process in the middle of it; the device has restarted by then, as after any kill.
   */
  suspend fun erase(
      reauthenticated: Boolean = true,
      afterReauthentication: () -> Unit = {},
  ): ErasureOutcome? {
    val erasure = koin.get<GoogleAccountErasure>()
    val preflight = erasure.preflight()
    check(preflight is ErasePreflight.Ready) { "The erasure was not offered: $preflight" }
    if (reauthenticated) {
      val confirmed = OwnerReauthentication(koin.get(), koin.get()).confirm(preflight.owner)
      check(confirmed is GoogleAccessResult.Success) { "The reauthentication failed: $confirmed" }
    }
    afterReauthentication()
    val window =
        openErasure
            ?: ErasureWindow(index, drive.audit.size, ErasureKind.Erase, view.calls.size).also {
              erasureWindows += it
            }
    val outcome =
        try {
          erasure.erase().await()
        } catch (error: CancellationException) {
          if (!killed) throw error
          null
        }
    if (window.markedAt == null) erasureWindows.remove(window)
    log.add("erase -> $outcome")
    settle()
    return outcome
  }

  /** The retained record of [account], `null` while the phone holds none for it. */
  suspend fun retainedRecord(account: GoogleAccount = SIM_ACCOUNT): RetainedRecord? =
      (koin.get<RetainedDatasetRepository>().state.first() as? DataOutcome.Success)
          ?.data
          ?.recordOf(account.subject)

  /** The dataset the retained record of [account] names, `null` while it has none. */
  suspend fun retainedDataset(account: GoogleAccount = SIM_ACCOUNT): Dataset.Google? =
      retainedRecord(account)?.dataset

  /** What linking offers, asked as the app does; the placeholder owner uses up no dataset ID. */
  suspend fun inspect(): AssociationInspection = datasetIds.forInspection {
    association().inspect()
  }

  /**
   * Links the account and moves the guest data into a new Google dataset (or creates one from the
   * seeds), then opens it and comes to the foreground, as onboarding does.
   */
  suspend fun associate(moves: Boolean, account: GoogleAccount = SIM_ACCOUNT) {
    linkAccount(account)
    val association = association()
    val result = if (moves) association.move().await() else association.createFromSeeds().await()
    check(result != null) { "The association failed" }
    settleUntil("the Google dataset opens") { isGoogleOpen }
    foreground()
    log.add("associated by ${if (moves) "move" else "seeds"}")
    settle()
  }

  /**
   * Nothing is paused, staged, owed to a cleanup or waiting in the outbox, and a base is verified
   * (unless [requireBase] is off, for a device that joined and has not compacted).
   */
  fun isIdle(requireBase: Boolean = true): Boolean {
    val store = inSession<SyncStateStore>()
    val state = store.current() ?: return false
    return state.pause == null &&
        state.staged == null &&
        (!requireBase || state.verifiedBaseFileId != null) &&
        store.cleanupIds().isEmpty() &&
        store.outboxSize() == 0 &&
        inSession<SyncCoordinator>().status.value.let {
          it is SyncStatus.UpToDate || it is SyncStatus.SomeFilesUnreadable
        }
  }

  fun pauseNow(): String? =
      if (isGoogleOpen)
          inSession<SyncStateStore>().current()?.let { st ->
            st.pause?.let { "$it ${st.pauseDetail.orEmpty()}".trim() }
          }
      else null

  fun describeState(): String {
    val store = inSession<SyncStateStore>()
    return "state=${store.current()} outbox=${store.outboxSize()} cleanup=${store.cleanupIds()} " +
        "status=${inSession<SyncCoordinator>().status.value} files=${drive.files.keys}"
  }

  private fun deleteEvidence(): DeleteEvidence {
    if (openErasure?.kind == ErasureKind.Erase) {
      return DeleteEvidence(index, null, null, emptySet(), erasing = true)
    }
    val store = inSession<SyncStateStore>()
    val state = store.current()
    val verified = state?.verifiedBaseFileId
    return DeleteEvidence(
        device = index,
        stagedId = state?.staged?.fileId,
        verifiedBase = verified,
        manifest = verified?.let(store::baseManifest).orEmpty(),
    )
  }

  fun stateStore(): SyncStateStore = inSession()

  private fun simModule(drivers: FileDatabaseDriverFactory, files: File) = module {
    single<DatabaseDriverFactory> { drivers }
    single<PreferencesPathProvider> {
      object : PreferencesPathProvider {
        override fun path(file: PreferencesFile) = "$files/${file.fileName}"
      }
    }
    single<DeviceLocaleProvider> {
      object : DeviceLocaleProvider {
        override fun currentLanguageTag() = "es-CO"
      }
    }
    single<VoiceDictation> { UnavailableVoiceDictation }
    single { CategorySeedProvider { "Category" } }
    single { CuentaSeedProvider(get()) { "Cash" } }
    single<GoogleAccessClient> { accounts.client() }
    single<DriveAccessVerifier> {
      DriveAccessVerifier { account, grant -> verifyAccess(account, grant) }
    }
    single { GoogleApiTransport(createGoogleHttpClient(accounts.userInfoEngine(dispatcher))) }
    single<AccountLinkRepository> {
      FaultyAccountLinks(
          AccountLinkRepositoryImpl(
              deviceDataStore = get(named(PreferencesFile.DEVICE)),
              client = get(),
              verifier = get(),
              failures = get(),
          ),
          faults,
      )
    }
    single<RetainedDatasetRepository> {
      FaultyRetainedStore(
          RetainedDatasetRepositoryImpl(
              deviceDataStore = get(named(PreferencesFile.DEVICE)),
              failures = get(),
          ),
          faults,
      )
    }
    single<SyncRemote> { view }
    single<NetworkMonitor> { network }
    single<DeviceModel> { deviceModel }
    single<kotlin.time.Clock> { clock }
    single<TimeZoneProvider> { TimeZoneProvider { TimeZone.UTC } }
    single<IdGenerator> { ids }
    single<DatasetIdFactory> { datasetIds }
    single<InstallationIdRepository> { SimInstallation(identity.node) }
    single<CoroutineDispatcher>(named(DispatcherQualifier.IO)) { dispatcher }
    single<CoroutineDispatcher>(named(DispatcherQualifier.DEFAULT)) { dispatcher }
    single<CoroutineDispatcher>(named(DispatcherQualifier.MAIN)) { dispatcher }
    single<SyncCheckpoints> { checkpoints }
    single<ProtectedCopyStore> {
      AndroidProtectedCopyStore(files.resolve(ProtectedCopyName.DIRECTORY), dispatcher)
    }
    single<LocalArtifacts> { SimLocalArtifacts(files.resolve("exports"), dispatcher) }
    single<CompactionTuning> { tuning }
    single<SyncTelemetry> { telemetry }
    single<DataFailureReporter> { failures }
    scope(datasetScopeQualifier) {
      scoped {
        OwnerDrive(
            owner = get<Dataset>() as Dataset.Google,
            tokens = get(),
            remote = get(),
            pause = { wait -> delay(backoffBase(wait)) },
            telemetry = get(),
        )
      }
    }
  }

  /**
   * The production verifier writes a temporary file to the account's `appDataFolder` and deletes
   * it; this one does the same through the fake Drive when [accessCheck] asks for it, so the
   * erasure's oracles meet a real `access-check` file that is not a sync file.
   */
  private suspend fun verifyAccess(
      account: GoogleAccount,
      grant: DriveAccessGrant,
  ): GoogleAccessResult<Unit> {
    if (accessCheck == AccessCheck.Skipped) return GoogleAccessResult.Success(Unit)
    val id = "check-${++accessChecks}"
    val folder = drive.account(account.subject)
    val raw = mapOf("tallybookKind" to ACCESS_CHECK_KIND)
    if (view.createRaw(id, raw, byteArrayOf(1), folder) !is GoogleApiResult.Success) {
      return GoogleAccessResult.Failure(GoogleAccessError.Network)
    }
    if (accessCheck == AccessCheck.StrandsOnce) {
      accessCheck = AccessCheck.CreatesAndDeletes
      return GoogleAccessResult.Failure(GoogleAccessError.CleanupPending)
    }
    return if (view.delete(grant, id) is GoogleApiResult.Success) {
      GoogleAccessResult.Success(Unit)
    } else {
      GoogleAccessResult.Failure(GoogleAccessError.CleanupPending)
    }
  }

  private companion object {
    const val MAX_SETTLE_ROUNDS = 5_000

    /**
     * The backoff waits are 1, 2 and 4 seconds plus random jitter the production code does not let
     * a test seed, so the jitter is cut: a replay then waits exactly as the first run did.
     */
    fun backoffBase(wait: Duration): Duration =
        listOf(1.seconds, 2.seconds, 4.seconds).last { it <= wait.coerceAtLeast(1.seconds) }
  }
}

/** The device name every simulated erase marker carries. */
internal const val SIM_DEVICE_NAME = "Sim Phone"

/** A device name a test sets; `null` is a device with no usable name. */
internal class SimDeviceModel(var name: String? = null) : DeviceModel {
  override fun name(): String? = name
}
