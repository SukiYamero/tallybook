package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.random.Random
import kotlin.test.fail
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runTest

private const val WORLD_QUIESCE_ROUNDS = 14
private val WORLD_TIMEOUT = 2.minutes

/**
 * Two or three devices that share one fake Drive and one virtual clock, all linked to
 * [SIM_ACCOUNT]. Each device is a [SimDevice] over its own directory with its own identity (node,
 * row-ID prefix, clock skew, network, faults, kill plan) and its own view of the drive, so lag and
 * faults are independent.
 *
 * Accounts are single: every device belongs to the same one. [datasetIds] hands device `i` the
 * dataset IDs it will create, in order; the device that holds the lower one wins a race.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SimWorld(
    val seed: Long,
    private val scheduler: TestCoroutineScheduler,
    directory: File,
    deviceCount: Int,
    datasetIds: List<List<String>> = emptyList(),
) {
  private val worldClock = SimClock(scheduler)
  val log = SimLog(worldClock::trueNow)
  val drive = FakeDrive(Random(seed * 31 + 7), worldClock::trueNow)
  val devices: List<SimDevice>

  init {
    require(deviceCount in 2..SimIdentity.MAX_DEVICES) { "A world has two or three devices" }
    devices =
        List(deviceCount) { index ->
          SimDevice(
              scheduler,
              File(directory, "device-$index").apply { mkdirs() },
              drive,
              log.tagged(index),
              SimClock(scheduler),
              SimIdentity.of(index),
              SimDatasetIds(*datasetIds.getOrElse(index) { emptyList() }.toTypedArray()),
          )
        }
  }

  init {
    devices.forEach { it.deviceModel.name = SIM_DEVICE_NAMES[it.index] }
  }

  private val failedJobs = mutableListOf<Throwable>()
  private val background =
      CoroutineScope(
          StandardTestDispatcher(scheduler) +
              SupervisorJob() +
              CoroutineExceptionHandler { _, error -> failedJobs += error }
      )

  operator fun get(index: Int): SimDevice = devices[index]

  /**
   * Runs [block] on [device] while the others stand still, then restarts any device a kill plan
   * fired on meanwhile. The block advances the shared scheduler through the device's own `settle`
   * and `backUpNow`, which is how a gated device's peers move while it is held.
   */
  suspend fun <T> run(device: SimDevice, block: suspend SimDevice.() -> T): T {
    device.log.add("run")
    val result = device.block()
    devices.forEach { it.restartIfKilled() }
    return result
  }

  /**
   * Starts [block] on [device] without waiting for it, for work that a gate may hold: the caller
   * moves time, runs other devices and releases the gate. A job that fails fails the world at its
   * end; one that never finishes is cancelled when the world closes.
   */
  fun launch(device: SimDevice, block: suspend SimDevice.() -> Unit): Job = background.launch {
    device.block()
  }

  /** Device 0 takes the account through the onboarding path, which `associate` mirrors. */
  suspend fun associateFirst(association: Association, guestMovimientos: Int = 0) {
    val first = devices.first()
    first.boot()
    repeat(guestMovimientos) { first.insertMovimiento(GUEST_MINOR * (it + 1), it + 1) }
    first.associate(association == Association.Move && guestMovimientos > 0)
    settleToIdle("the first association")
  }

  /**
   * Device [index] enters an account whose Drive already holds a dataset, by the production join:
   * link, inspect (it must offer the join), join. Its guest data moves in. Returns the dataset it
   * joined.
   */
  suspend fun join(index: Int, guestMovimientos: Int = 0): DatasetId {
    val device = devices[index]
    device.boot()
    repeat(guestMovimientos) { device.insertMovimiento(GUEST_MINOR * (it + 1), it + 1) }
    device.linkAccount()
    val inspection = device.inspect()
    val offer =
        inspection as? AssociationInspection.Join ?: fail("Device $index was offered $inspection")
    val result = device.association().join(offer.datasetId).await()
    check(result != null) { "The join of device $index failed" }
    device.settleUntil("the joined dataset opens") { device.isGoogleOpen }
    device.foreground()
    device.log.add("joined")
    device.settle()
    return offer.datasetId
  }

  /**
   * The two-copies race: devices 0 and 1 both inspect an empty Drive, then both create their own
   * dataset, each from the guest rows it holds, before either one has uploaded anything. Neither is
   * in the foreground afterwards: the caller brings them to it.
   */
  suspend fun associateBoth(guestMovimientos: Int = 1) {
    val racers = devices.take(2)
    racers.forEach { device ->
      device.boot()
      repeat(guestMovimientos) { device.insertMovimiento(GUEST_MINOR * (it + 1), it + 1) }
      device.linkAccount()
    }
    racers.forEach { device ->
      val inspection = device.inspect()
      check(
          inspection is AssociationInspection.Offer || inspection is AssociationInspection.SeedsOnly
      ) {
        "Device ${device.index} saw $inspection on an empty Drive"
      }
    }
    val moves = guestMovimientos > 0
    val runs = racers.map {
      if (moves) it.association().move() else it.association().createFromSeeds()
    }
    runs.forEach { check(it.await() != null) { "An association of the race failed" } }
    racers.forEach { device ->
      device.settleUntil("the dataset of device ${device.index} opens") { device.isGoogleOpen }
      device.log.add("created ${device.session.dataset.id}")
    }
  }

  /** Lets [duration] of virtual time pass for everyone; a killed device restarts at once. */
  suspend fun advance(duration: Duration) {
    var remaining = duration
    while (remaining > Duration.ZERO) {
      val slice =
          if (devices.any { it.killPlan != null }) minOf(remaining, 1.seconds) else remaining
      scheduler.advanceTimeBy(slice.inWholeMilliseconds)
      scheduler.runCurrent()
      remaining -= slice
      devices.forEach { it.restartIfKilled() }
    }
  }

  suspend fun settle() = advance(1.milliseconds)

  /** A device a kill plan fired on while another device ran is started again. */
  suspend fun restartKilled() = devices.forEach { it.restartIfKilled() }

  /** Every booted device with a Google dataset open comes to the foreground. */
  fun foregroundAll() = openDevices().forEach { it.foreground() }

  /**
   * The world turns normal (online, no faults, no lag, right clocks) and every device backs up
   * until a round changes nothing in Drive or in anyone's bookkeeping, twice in a row. [afterStep]
   * runs after each device's backup and after each round's wait, for a caller that must see rows
   * between a restamp and the merge that overwrites it.
   */
  suspend fun settleToIdle(what: String, afterStep: () -> Unit = {}) {
    drive.clearFaults()
    drive.createLag = 0
    drive.deleteLag = 0
    devices.forEach {
      it.view.createLag = 0
      it.view.deleteLag = 0
      it.clock.skew = Duration.ZERO
      if (it.isBooted) it.setNetwork(true)
    }
    var calm = 0
    repeat(WORLD_QUIESCE_ROUNDS) { round ->
      val before = drive.audit.size
      openDevices().forEach { device ->
        restartKilled()
        device.backUpNow()
        afterStep()
      }
      advance(10.seconds)
      afterStep()
      val idle = isIdle() && drive.audit.size == before && !drive.listingLags(indices())
      log.add("world quiesce round $round idle=$idle")
      calm = if (idle) calm + 1 else 0
      if (calm == 2) return
    }
    fail(
        "The world never went idle during $what:\n" +
            devices
                .filter { it.isBooted && it.isGoogleOpen }
                .joinToString("\n") { "device ${it.index}: ${it.describeState()}" }
    )
  }

  fun isIdle(): Boolean =
      devices
          .filter { it.isBooted }
          .all { isExempt(it) || (it.isGoogleOpen && it.isIdle(requireBase = false)) }

  /**
   * A device that stands outside the shared checks because it holds no Google dataset after it
   * erased its account or reacted to another device's erase: it waits to be signed in again, and
   * takes part again, in the new dataset epoch, as soon as a step does.
   */
  fun isExempt(device: SimDevice): Boolean =
      device.isBooted &&
          ((device.leftAccount && !device.isGoogleOpen) || device.index in pausedByDesign)

  /** Some device erased the account or reacted to another device's erase in this world. */
  val erased: Boolean
    get() = devices.any { it.leftAccount }

  /**
   * Devices a scenario leaves in a pause on purpose (the D3 choice after backups vanished without a
   * marker). They stand outside the shared checks, like a device that left the account.
   */
  val pausedByDesign = mutableSetOf<Int>()

  /** Drive holds a base: a dataset that devices can share. */
  fun driveHoldsBase(): Boolean = drive.propertiesById.values.any { it.kind == SyncFileKind.Base }

  /** The booted devices with a Google dataset open that no erasure took out of the checks. */
  fun participants(): List<SimDevice> = devices.filter {
    it.isBooted && it.isGoogleOpen && !isExempt(it)
  }

  /** The canonical hash of each participating device's own rows, outbox empty. */
  suspend fun localHashes(): List<String> =
      participants().map { device ->
        val hash = device.inSession<SyncLocalStore>().localHash()
        val value = (hash as? DataOutcome.Success)?.data ?: fail("Device ${device.index}: $hash")
        if (value.outboxSize != 0) {
          fail("Device ${device.index} still has ${value.outboxSize} unpublished rows")
        }
        value.hash
      }

  /** The canonical hash of the merge of every file Drive holds now. */
  fun driveHash(): String = CanonicalContent.hash(DriveReader(drive).mergedContent().asSequence())

  /** What device [index] holds in its open dataset. */
  fun aggregates(index: Int): List<SyncAggregate> =
      devices[index].inSession<TallybookDatabase>().selectAllAggregates()

  /** The dataset of every booted device's open session, by device. */
  fun datasetIdsOpen(): Map<Int, DatasetId> =
      devices
          .filter { it.isBooted && it.isGoogleOpen }
          .associate { it.index to it.session.dataset.id }

  /** Every Drive event, in order, with a digest of the stored bytes: what a replay must repeat. */
  fun driveHistory(): String =
      drive.audit.joinToString("\n") { event ->
        when (event) {
          is DriveEvent.Created ->
              "#${event.seq} d${event.device} + ${event.id} ${event.properties.kind} " +
                  "${event.properties.datasetId} ${event.properties.node} @${event.serverTime} " +
                  "sha=${digest(event.storedBytes)}"
          is DriveEvent.Deleted -> "#${event.seq} d${event.device} - ${event.id}"
        }
      }

  fun checkNoFailures() {
    devices.forEach {
      if (it.failures.failures.isNotEmpty()) {
        fail("Device ${it.index}: the data layer reported ${it.failures.failures}")
      }
    }
  }

  /** Fails if a job started by [launch] threw, or a gate was reached and never released. */
  fun checkFinished() {
    failedJobs.firstOrNull()?.let { throw AssertionError("A launched job failed: $it", it) }
    val held = devices.flatMap { it.heldGates() }
    if (held.isNotEmpty()) fail("Reached and never released: $held")
  }

  /** Drops every process: the Koin definitions are shared between apps until their app closes. */
  fun close() {
    background.cancel()
    devices.forEach(SimDevice::close)
  }

  private fun openDevices(): List<SimDevice> = devices.filter { it.isBooted && it.isGoogleOpen }

  /** A device that no longer lists (it erased its account) never works its stale listings off. */
  private fun indices(): List<Int> = openDevices().map { it.index }

  private fun digest(bytes: ByteArray): String =
      MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

  private companion object {
    const val GUEST_MINOR = 1_000L
    val SIM_DEVICE_NAMES = listOf(SIM_DEVICE_NAME, "Sim Tablet", "Sim Laptop")
  }
}

/**
 * Runs [body] in a fresh [SimWorld] over a temporary directory, cleans up after it and returns what
 * it returned. A failure prints the world's log with its seed.
 */
internal fun <T> runWorld(
    deviceCount: Int,
    datasetIds: List<List<String>> = emptyList(),
    seed: Long = 1,
    body: suspend SimWorld.() -> T,
): T {
  val directory = Files.createTempDirectory("tallybook-world-$seed").toFile()
  var result: Result<T>? = null
  try {
    runTest(timeout = WORLD_TIMEOUT) {
      val world = SimWorld(seed, testScheduler, directory, deviceCount, datasetIds)
      try {
        result = Result.success(world.body().also { world.checkFinished() })
      } catch (error: Throwable) {
        world.log.add("FAILED: $error")
        System.err.println("world seed=$seed failed; log:\n${world.log.text()}")
        throw error
      } finally {
        world.close()
      }
    }
  } finally {
    directory.deleteRecursively()
  }
  return checkNotNull(result) { "The world never finished" }.getOrThrow()
}
