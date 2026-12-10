package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.LocalDataBed
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.RetainedState
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest

private val PHONE_TIMEOUT = 3.minutes

/** The dataset of the files [SimPhone.seedDriveFile] leaves unless told otherwise. */
internal const val LEFTOVER_DATASET = "leftover-dataset"

/**
 * One phone and the fake Drive its accounts share: a single [SimDevice] over the production graph,
 * where [SIM_ACCOUNT_A] and [SIM_ACCOUNT_B] each have their own `appDataFolder`. The multi-device
 * [SimWorld] stays single-account; the cases of several accounts on one phone are played here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SimPhone(val seed: Long, scheduler: TestCoroutineScheduler, directory: File) {
  private val clock = SimClock(scheduler)
  val log = SimLog(clock::trueNow)
  val drive = FakeDrive(Random(seed * 31 + 7), clock::trueNow)
  val device = SimDevice(scheduler, File(directory, "phone").apply { mkdirs() }, drive, log, clock)
  val driveA: FakeDrive.Account = drive.account(SIM_ACCOUNT_A.subject)
  val driveB: FakeDrive.Account = drive.account(SIM_ACCOUNT_B.subject)

  private val failedJobs = mutableListOf<Throwable>()
  private val background =
      CoroutineScope(
          StandardTestDispatcher(scheduler) +
              SupervisorJob() +
              CoroutineExceptionHandler { _, error -> failedJobs += error }
      )

  /** Starts [block] without waiting for it, for work a gate may hold. */
  fun launch(block: suspend () -> Unit): Job = background.launch { block() }

  /** The file view of what the phone holds on disk, for the local oracles. */
  val files: LocalDataBed
    get() = LocalDataBed(device.dataDirectory)

  /** The retained store's records, in order. */
  suspend fun records(): RetainedState =
      (device.koin.get<RetainedDatasetRepository>().state.first() as DataOutcome.Success).data

  val artifacts: SimLocalArtifacts
    get() = device.koin.get<LocalArtifacts>() as SimLocalArtifacts

  /** Lets time pass until [condition] holds; fails with the phone's log after [limit]. */
  suspend fun advanceUntil(what: String, limit: Duration = 10.minutes, condition: () -> Boolean) {
    var waited = Duration.ZERO
    while (!condition()) {
      check(waited < limit) { "Timed out waiting for: $what" }
      device.advance(1.seconds)
      waited += 1.seconds
    }
  }

  /**
   * Account [account] takes the guest's [guestRows] rows (or starts from the seeds when there are
   * none) through the production association, and backs up until a base is verified and nothing is
   * waiting: the state of an account that has been used for a while.
   */
  suspend fun openAccount(account: GoogleAccount, guestRows: Int = 0, quiesce: Boolean = true) {
    if (!device.isBooted) device.boot()
    repeat(guestRows) { device.insertMovimiento(GUEST_MINOR * (it + 1), it + 1) }
    device.associate(guestRows > 0, account)
    if (quiesce) backUpUntilIdle()
  }

  /** Backs up until the base is verified, the outbox is empty and no listing lags. */
  suspend fun backUpUntilIdle() {
    repeat(QUIESCE_ROUNDS) {
      device.backUpNow()
      device.advance(10.seconds)
      if (device.isIdle() && !drive.listingLags()) return
    }
    fail("The phone never went idle: ${device.describeState()}\n${log.text()}")
  }

  /**
   * Account [account] holds the guest's rows as a claimed copy: the first cycle is held right after
   * its base was created, so the first verified backup, which releases the claim, never happens.
   * Returns the gate that holds it.
   */
  suspend fun openAccountWithClaimedGuest(account: GoogleAccount, guestRows: Int = 2): Gate {
    if (!device.isBooted) device.boot()
    val held = device.suspendAt(SyncCheckpoint.AfterCreate, 1)
    openAccount(account, guestRows, quiesce = false)
    device.advanceUntilHeld(held)
    return held
  }

  /** A file of this account's Drive that no device of the phone created, as a leftover is. */
  suspend fun seedDriveFile(
      account: GoogleAccount,
      id: String,
      kind: SyncFileKind,
      dataset: String = LEFTOVER_DATASET,
  ) {
    val grant = DriveAccessGrant("sim-token:${account.subject}:0", GoogleScopes.driveAccess)
    val remote: SyncRemote = device.view
    val created =
        remote.create(
            grant,
            id,
            SyncFileProperties(
                kind = kind,
                datasetId = checkNotNull(DatasetId.parse(dataset)),
                node = "other-node",
                formatVersion = 1,
                sha256 = "0".repeat(SHA256_HEX),
                contentHash = "content".takeIf { kind == SyncFileKind.Base },
                manifestSha256 = "manifest".takeIf { kind == SyncFileKind.Base },
                supersedes = emptyList(),
            ),
            byteArrayOf(1, 2, 3),
        )
    assertTrue(created is GoogleApiResult.Success)
  }

  fun checkNoFailures() {
    if (device.failures.failures.isNotEmpty()) {
      fail("The data layer reported ${device.failures.failures}\n${log.text()}")
    }
  }

  /** Fails if a job started by [launch] threw, or a gate was reached and never released. */
  fun checkFinished() {
    failedJobs.firstOrNull()?.let { throw AssertionError("A launched job failed: $it", it) }
    val held = device.heldGates()
    if (held.isNotEmpty()) fail("Reached and never released: $held")
  }

  fun close() {
    background.cancel()
    device.close()
  }

  /** The rows of the open dataset, by ID. */
  fun openRows(): Set<String> = device.liveMovimientos().keys

  val controller: ActiveDatasetController
    get() = device.koin.get()

  /** The dataset of the open session. */
  val openDataset: Dataset
    get() = device.session.dataset

  private companion object {
    const val GUEST_MINOR = 1_000L
    const val QUIESCE_ROUNDS = 14
    const val SHA256_HEX = 64
  }
}

/** Runs [body] on a fresh [SimPhone] over a temporary directory; a failure prints its log. */
internal fun <T> runPhone(seed: Long = 1, body: suspend SimPhone.() -> T): T {
  val directory = Files.createTempDirectory("tallybook-phone-$seed").toFile()
  var result: Result<T>? = null
  try {
    runTest(timeout = PHONE_TIMEOUT) {
      val phone = SimPhone(seed, testScheduler, directory)
      try {
        result = Result.success(phone.body().also { phone.checkFinished() })
      } catch (error: Throwable) {
        phone.log.add("FAILED: $error")
        System.err.println("phone seed=$seed failed; log:\n${phone.log.text()}")
        throw error
      } finally {
        phone.close()
      }
    }
  } finally {
    directory.deleteRecursively()
  }
  return checkNotNull(result) { "The phone never finished" }.getOrThrow()
}
