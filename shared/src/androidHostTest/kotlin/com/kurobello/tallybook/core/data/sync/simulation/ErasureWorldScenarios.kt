package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereNotice
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.LocalDataBed
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.createdMarkerIds
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncPause
import com.kurobello.tallybook.core.network.google.toDriveProperties
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first

/*
 * Fixtures of the multi-device erasure scenarios. The world is single-account: the devices share
 * one account and one Drive. They share the harness's vocabulary: A is device 0, B device 1, C
 * device 2; the fake device names are "Sim Phone", "Sim Tablet" and "Sim Laptop".
 */

private val HOLD_LIMIT = 10.minutes

/** Backs up until each device's second cycle: when a device learns that its backups are gone. */
private const val CYCLES_TO_LEARN = 2

/** A dataset ID that no device creates by itself, for planted files. */
internal const val THIRD_DATASET = "c0c0c0c0-0000"

/** An erased dataset a planted marker names. */
internal const val PLANTED_DATASET = "d0d0d0d0-0000"

/** A creates the dataset by moving two guest rows, B joins, C joins with three guest rows. */
internal suspend fun SimWorld.convergedTrio() {
  associateFirst(Association.Move, guestMovimientos = 2)
  join(1)
  join(2, guestMovimientos = 3)
  settleToIdle("the trio converges")
  devices.forEach { it.tuning.thresholds = QUIET_THRESHOLDS }
}

/** A creates the dataset by moving two guest rows and B joins it. */
internal suspend fun SimWorld.convergedPair() {
  associateFirst(Association.Move, guestMovimientos = 2)
  join(1)
  settleToIdle("the pair converges")
  devices.forEach { it.tuning.thresholds = QUIET_THRESHOLDS }
}

/**
 * The sync files (kind `base` or `change`) created from audit entry [seq] on, optionally by one
 * device.
 */
internal fun SimWorld.syncFilesSince(seq: Int, device: Int? = null): List<DriveEvent.Created> =
    drive.audit.drop(seq).filterIsInstance<DriveEvent.Created>().filter {
      it.isSyncFile && (device == null || it.device == device)
    }

/** Drive holds only erase markers, readable ones, together naming at least [named]. */
internal fun SimWorld.assertDriveHoldsOnlyMarkers(named: Set<DatasetId>) {
  drive.account(SIM_ACCOUNT.subject).assertDriveHoldsOnlyMarkers(named)
}

/** How many erase markers the account's Drive was ever given. */
internal fun SimWorld.markerCount(): Int = drive.account(SIM_ACCOUNT.subject).createdMarkerIds.size

internal suspend fun SimWorld.advanceUntil(
    what: String,
    limit: Duration = HOLD_LIMIT,
    condition: () -> Boolean,
) {
  var waited = Duration.ZERO
  while (!condition()) {
    check(waited < limit) { "Timed out waiting for: $what" }
    advance(1.seconds)
    waited += 1.seconds
  }
}

/**
 * [device] presses Back up now twice, which is how it learns that Drive holds none of its backups
 * (a base counts as missing only after two cycles that find none), and asserts it is paused so.
 */
internal suspend fun SimDevice.learnsItsBackupsAreMissing() {
  repeat(CYCLES_TO_LEARN) { backUpNow() }
  assertEquals(SyncPause.BackupsMissing, pauseCode(), "device $index after $CYCLES_TO_LEARN cycles")
}

/** "Volver a respaldar": the person's answer to the D3 choice. */
internal suspend fun SimDevice.backsUpAgain() {
  inSession<SyncCoordinator>().backUpAgain()
  settle()
}

/** A device staged a change and waits right before sending it: the gate and the cycle's job. */
internal class HeldPublish(val gate: Gate, val job: Job, val movimiento: String)

/**
 * [device] edits and starts its cycle, which stops after staging its change and before the create
 * request: the change is on no Drive yet and lands only when [HeldPublish.gate] is released.
 */
internal suspend fun Scene.holdPublish(device: SimDevice, minor: Long): HeldPublish {
  val gate = device.suspendAt(SyncCheckpoint.AfterStage, 1)
  val id = add(device, minor, day = 5)
  val job = world.launch(device) { backUpNow() }
  device.advanceUntilHeld(gate)
  return HeldPublish(gate, job, id)
}

/**
 * The change [device] created from audit entry [fromSeq] on: the one a held publish let through.
 */
internal fun SimWorld.createdBy(device: Int, fromSeq: Int): DriveEvent.Created =
    assertNotNull(
        syncFilesSince(fromSeq, device).firstOrNull { it.properties.kind == SyncFileKind.Change },
        "device $device created no change after #$fromSeq",
    )

/** Brings [devices] to the foreground and lets them run until they have reacted or settled. */
internal suspend fun SimWorld.foregroundAndWait(vararg devices: SimDevice) {
  devices.forEach { it.foreground() }
  advance(REACTION_WAIT)
}

private val REACTION_WAIT = 5.minutes

/**
 * Signs [this] out, adds [count] rows to the guest it lands on and signs in again: the guest then
 * holds the person's own rows and the account's claim on it is `None`. Returns the row IDs.
 */
internal suspend fun SimDevice.holdGuestRows(count: Int): Set<String> {
  signOut()
  val rows = List(count) { insertMovimiento(500L + it, it + 1) }.toSet()
  assertEquals(rows, openGuestMovimientos())
  linkAccount()
  settleUntil("the dataset opens again") { isGoogleOpen }
  foreground()
  settle()
  return rows
}

/**
 * Device [index] joins the dataset Drive holds with [guestMovimientos] rows of its own and loses
 * its connection before its first cycle can publish them: the account then holds a `Moved` claim
 * over a guest copy whose rows are in the dataset, which is what the lock protects. Returns the
 * guest row IDs.
 */
internal suspend fun SimWorld.joinKeepingClaim(index: Int, guestMovimientos: Int): Set<String> {
  val device = devices[index]
  device.boot()
  val rows = List(guestMovimientos) { device.insertMovimiento(500L + it, it + 1) }.toSet()
  device.linkAccount()
  val offer = assertIs<AssociationInspection.Join>(device.inspect())
  check(device.association().join(offer.datasetId).await() != null) { "The join failed" }
  device.settleUntil("the joined dataset opens") { device.isGoogleOpen }
  device.setNetwork(false)
  device.foreground()
  device.settle()
  assertEquals(GuestClaim.Moved, device.retainedRecord()?.guestClaim)
  return rows
}

/** The notice of an erase made on another device that waits for "Entendido", `null` when none. */
internal suspend fun SimDevice.erasedElsewhereNotice(): ErasedElsewhereNotice? =
    (koin.get<RetainedDatasetRepository>().erasedElsewhereNotice.first() as DataOutcome.Success)
        .data

/** "Entendido": the person acknowledges the notice. */
internal suspend fun SimDevice.acknowledgeNotice() {
  assertIs<DataOutcome.Success<*>>(
      koin.get<RetainedDatasetRepository>().acknowledgeErasedElsewhere()
  )
  settle()
}

/** How a person who signs in again after an erase ends up. */
internal sealed interface StartedOver {
  val dataset: DatasetId

  data class Created(override val dataset: DatasetId) : StartedOver

  data class Joined(override val dataset: DatasetId) : StartedOver
}

/**
 * The person signs in with the account on a phone that holds none of its data: the inspection
 * offers the dataset Drive holds, which is joined, or nothing, and a new dataset starts from the
 * seeds. The guest is left alone unless the join takes its rows.
 */
internal suspend fun SimDevice.startOver(): StartedOver {
  linkAccount()
  val started =
      when (val inspection = inspect()) {
        is AssociationInspection.Join -> {
          check(association().join(inspection.datasetId).await() != null) { "The join failed" }
          StartedOver.Joined(inspection.datasetId)
        }
        is AssociationInspection.SeedsOnly,
        is AssociationInspection.Offer -> {
          check(association().createFromSeeds().await() != null) { "The creation failed" }
          settleUntil("the new dataset opens") { isGoogleOpen }
          StartedOver.Created(session.dataset.id)
        }
        else -> error("Signing in again was offered $inspection")
      }
  settleUntil("the dataset opens") { isGoogleOpen }
  foreground()
  settle()
  return started
}

/**
 * [this] reacted to an erase made on the device that gave [deviceName]: nothing of the dataset is
 * left on it, no session or record, the welcome screen shows (over the guest that was there) and
 * the notice names the device.
 */
internal suspend fun SimDevice.assertReacted(
    dataset: Dataset.Google,
    deviceName: String?,
    guestHasData: Boolean = false,
) {
  val bed = LocalDataBed(dataDirectory)
  assertFalse(bed.exists(dataset), "device $index: the dataset file is left")
  assertTrue(bed.copiesOf(dataset.subject).isEmpty(), "device $index: a protected copy is left")
  assertNull(retainedRecord(), "device $index: the record is left")
  assertEquals(ErasedElsewhereNotice(deviceName), erasedElsewhereNotice(), "device $index")
  assertFalse(koin.get<ErasureGate>().isHeld(dataset.subject), "device $index: the gate is held")
  assertWelcome(guestHasData)
}

/** How many times the device reacted to another device's erase. */
internal fun SimDevice.reactions(): Int = erasureWindows.count { it.kind == ErasureKind.Reaction }

/** How many `ERASE_STRAY_REMOVED` reports the device made. */
internal fun SimDevice.strayReports(): Int =
    telemetry.events.count { it.key == SyncEventKey.ERASE_STRAY_REMOVED }

/** How many `ERASE_MARKER_UNREADABLE` reports the device made. */
internal fun SimDevice.unreadableMarkerReports(): Int =
    telemetry.events.count { it.key == SyncEventKey.ERASE_MARKER_UNREADABLE }

private val PLANTED_AT = Instant.fromEpochSeconds(1_800_000_000)

/** The properties of a well-formed erase marker naming [ids], as the production writer sends. */
internal fun markerProperties(ids: Set<DatasetId>): Map<String, String> =
    EraseMarkerData(ids, PLANTED_AT, "Planted").toDriveProperties()

/** A marker whose id count does not match: readable as a marker, never as a statement. */
internal fun corruptMarkerProperties(ids: Set<DatasetId>): Map<String, String> =
    markerProperties(ids) + ("idCount" to "0")

/** A marker of a format no installed app reads yet. */
internal fun newerMarkerProperties(ids: Set<DatasetId>): Map<String, String> =
    markerProperties(ids) + ("formatVersion" to "99")

/** A base of a format no installed app reads yet: listed, never decodable. */
internal fun newerFormatBase(dataset: String): Map<String, String> =
    mapOf(
        "tallybookKind" to "base",
        "datasetId" to dataset,
        "node" to "ffffffffffffffff",
        "formatVersion" to "99",
        "sha256" to "0".repeat(SHA256_HEX),
    )

/** A base whose checksum property is missing: listed, never readable. */
internal fun unreadableBase(dataset: String): Map<String, String> =
    mapOf(
        "tallybookKind" to "base",
        "datasetId" to dataset,
        "node" to "eeeeeeeeeeeeeeee",
        "formatVersion" to "1",
    )

private const val SHA256_HEX = 64
