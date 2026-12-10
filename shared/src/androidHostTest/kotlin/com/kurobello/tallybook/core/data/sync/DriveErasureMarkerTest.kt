package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.sync.simulation.DriveEvent
import com.kurobello.tallybook.core.data.sync.simulation.DriveFault
import com.kurobello.tallybook.core.data.sync.simulation.DriveOp
import com.kurobello.tallybook.core.data.sync.simulation.FakeDrive
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncStep
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

private const val BACKOFF_ATTEMPTS = 4
private const val LISTING_LAG = 50
private val SERVER_TIME = Instant.parse("2026-12-08T10:00:00Z")

private suspend fun OwnerDrive.hiddenListing(): Listing {
  val call = listing()
  check(call is DriveCall.Completed)
  val result = call.result
  check(result is GoogleApiResult.Success)
  return result.value
}

private fun FakeDrive.assertNoMarkerDeleted(why: String = "") {
  val markers = createdMarkerIds.toSet()
  assertTrue(deletedIds.none { it in markers }, "a marker was deleted. $why")
}

private fun FakeDrive.markerCreatedBeforeDeletes(): Boolean {
  val created = audit.indexOfFirst { it is DriveEvent.Created && it.id == MARKER_ID }
  val deleted = audit.indexOfFirst { it is DriveEvent.Deleted }
  return created >= 0 && (deleted < 0 || created < deleted)
}

class DriveErasureMarkerTest {
  private val drive = newErasureDrive()
  private val rig = ErasureRig(drive)

  private suspend fun seedAccount() {
    drive.seedBase("b-old")
    drive.seedBase("b-new", supersedes = listOf("b-old"))
    listOf("c1", "c2", "c3").forEach { drive.seedChange(it) }
    drive.seedBase("p2-base", DATASET_B)
    drive.seedChange("p2-change", DATASET_B)
    drive.seedAccessCheck("k1")
  }

  @Test
  fun `the marker is created and read back before the first delete and names exactly the plan`() =
      runTest {
        seedAccount()

        val result = rig.erase()

        assertEquals(DriveErasureResult.Erased(deleted = 7, accessChecks = 1, markers = 1), result)
        val lookups =
            drive.calls.withIndex().filter { it.value == "metadata:$MARKER_ID" }.map { it.index }
        val created = drive.calls.indexOf("create:$MARKER_ID:raw")
        val firstDelete = drive.calls.indexOfFirst { it.startsWith("delete:") }
        assertEquals(2, lookups.size, "the probe and the read-back")
        assertTrue(lookups[0] < created && created < lookups[1] && lookups[1] < firstDelete)
        assertTrue(drive.markerCreatedBeforeDeletes())
        val marker = drive.readableMarkers().single()
        assertEquals(ERASE_PLAN.frozenIds, marker.datasetIds)
        assertEquals("Pixel 8", marker.device)
        assertEquals(SERVER_TIME, marker.erasedAt, "Google's clock wins over the device's")
        assertEquals(setOf(MARKER_ID), drive.files.keys)
        drive.assertNoMarkerDeleted()
        assertEquals(
            listOf(ErasureSteps.DriveMarker, ErasureSteps.FirstDelete, ErasureSteps.DriveClean)
                .map(ErasureSteps::checkpoint),
            rig.reached,
        )
      }

  @Test
  fun `the device clock stamps the marker when the listing carries no server time`() = runTest {
    drive.sendsDate = false
    drive.seedChange("c1")

    rig.erase()

    assertEquals(ERASE_STAMP.erasedAt, drive.readableMarkers().single().erasedAt)
  }

  @Test
  fun `bases go first, then protection bases, changes, files naming no dataset, then the rest`() =
      runTest {
        drive.seedChange("c1")
        drive.seedRaw("rest-future", "future-kind", datasetOf(DATASET_A))
        drive.seedUnknownKind("x1")
        drive.seedBase("b-old")
        drive.seedUnreadable("u1")
        drive.seedBase("b-new", supersedes = listOf("b-old"))
        drive.seedRaw("rest-base", "base", datasetOf(DATASET_B))
        drive.seedAccessCheck("k1")
        drive.seedBase("b-other", DATASET_B)
        drive.view(0).createLag = LISTING_LAG
        drive.seedChange("staged-1")

        val result = rig.erase(extraIds = setOf("staged-1"))

        assertEquals(DriveErasureResult.Erased(deleted = 8, accessChecks = 1, markers = 1), result)
        assertEquals(
            listOf(
                "b-new",
                "b-other",
                "b-old",
                "c1",
                "x1",
                "u1",
                "k1",
                "rest-future",
                "rest-base",
                "staged-1",
            ),
            drive.deletedIds,
        )
      }

  @Test
  fun `a rerun on a finished erase is a no-op that finds its own marker by ID`() = runTest {
    seedAccount()
    rig.erase()
    val auditBefore = drive.audit.size

    val rerun = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 0, markers = 1), rerun)
    assertEquals(auditBefore, drive.audit.size, "the rerun created or deleted something")
    assertEquals(listOf(MARKER_ID), drive.createdMarkerIds)
  }

  @Test
  fun `a kill after the create was accepted and before the read-back resumes without a duplicate`() =
      runTest {
        seedAccount()
        drive.onCall(DriveOp.Metadata, nth = 2) { throw CancellationException("process death") }

        assertFailsWith<CancellationException> { rig.erase() }

        assertTrue(drive.hasFile(MARKER_ID))
        assertTrue(drive.deletedIds.isEmpty())

        val resumed = rig.erase()

        assertEquals(DriveErasureResult.Erased(deleted = 7, accessChecks = 1, markers = 1), resumed)
        assertEquals(listOf(MARKER_ID), drive.createdMarkerIds)
        assertEquals(setOf(MARKER_ID), drive.files.keys)
      }

  @Test
  fun `a resume whose marker names fewer datasets than the plan stops before any delete`() =
      runTest {
        drive.seedChange("c1")
        drive.seedChange("b-file", DATASET_B)
        rig.erase(plan = ErasePlan(setOf(DATASET_A), MARKER_ID))

        val result = rig.erase(plan = ERASE_PLAN)

        assertEquals(
            DriveErasureResult.Incomplete(DriveErasureReason.MarkerMissing, 0, 0, markers = 0),
            result,
        )
        assertEquals(listOf("c1"), drive.deletedIds)
        assertEquals(setOf("b-file", MARKER_ID), drive.files.keys)
      }

  @Test
  fun `listing lag hiding an older marker may add a second one and both stay`() = runTest {
    drive.seedChange("c1")
    drive.view(0).createLag = LISTING_LAG
    drive.view(0).createRaw("older-marker", olderMarker(), byteArrayOf(1))
    drive.view(0).createLag = 0

    val result = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 1, markers = 1), result)
    assertEquals(setOf("older-marker", MARKER_ID), drive.files.keys)
    drive.assertNoMarkerDeleted()
  }

  private fun olderMarker() =
      mapOf(
          "tallybookKind" to "erase-marker",
          "format" to "tallybook.sync",
          "formatVersion" to "1",
          "erasedAt" to "1700000000000",
          "idCount" to "1",
          "i0" to DATASET_A.value,
      )

  @Test
  fun `a dataset created after the plan is never deleted by the run or by its resume`() = runTest {
    drive.seedChange("c1")
    drive.seedChange("new-change", DATASET_NEW)
    drive.seedBase("new-base", DATASET_NEW)
    rig.onGap = { drive.seedChange("new-late", DATASET_NEW) }

    val first = rig.erase()
    val resumed = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 1, markers = 1), first)
    assertEquals(DriveErasureResult.Erased(deleted = 0, markers = 1), resumed)
    assertEquals(
        setOf("new-change", "new-base", "new-late", MARKER_ID),
        drive.files.keys,
    )
    assertEquals(listOf("c1"), drive.deletedIds)
    assertEquals(ERASE_PLAN.frozenIds, drive.readableMarkers().single().datasetIds)
  }

  @Test
  fun `unreadable files follow their dataset and a marker of any format is never deleted`() =
      runTest {
        drive.seedChange("c1")
        drive.seedUnreadable("unreadable-new", datasetOf(DATASET_NEW))
        drive.seedRaw("unreadable-base", "base", datasetOf(DATASET_A))
        drive.seedFutureMarker("marker-v2")
        drive.seedRaw(
            "marker-corrupt",
            "erase-marker",
            "formatVersion" to "1",
            "idCount" to "9",
            datasetOf(DATASET_A),
        )

        val first = rig.erase()
        val resumed = rig.erase()

        assertEquals(DriveErasureResult.Erased(deleted = 2, markers = 1), first)
        assertEquals(DriveErasureResult.Erased(deleted = 0, markers = 1), resumed)
        assertEquals(
            setOf("unreadable-new", "marker-v2", "marker-corrupt", MARKER_ID),
            drive.files.keys,
        )
        drive.assertNoMarkerDeleted()
      }

  @Test
  fun `a file of a planned dataset found mid-verification is deleted by the next round`() =
      runTest {
        drive.seedChange("c1")
        var created = false
        rig.onGap = {
          if (!created) drive.seedChange("late-upload", DATASET_B)
          created = true
        }

        val result = rig.erase()

        assertEquals(DriveErasureResult.Erased(deleted = 2, markers = 1), result)
        assertEquals(setOf(MARKER_ID), drive.files.keys)
        assertEquals(2, rig.gaps.size)
      }

  @Test
  fun `a file accepted after the final empty listing survives the run and is hidden by every listing`() =
      runTest {
        drive.seedChange("c1")
        rig.atCheckpoint = {
          if (it == ErasureSteps.checkpoint(ErasureSteps.DriveClean)) drive.seedChange("suspended")
        }

        val result = rig.erase()

        assertEquals(DriveErasureResult.Erased(deleted = 1, markers = 1), result)
        assertEquals(setOf("suspended", MARKER_ID), drive.files.keys)
        val listing = rig.ownerDrive.hiddenListing()
        assertEquals(emptyList(), listing.files)
        assertEquals(listOf("suspended"), listing.erasure.strays.map { it.fileId })
      }

  @Test
  fun `a full drive frees one own change, never a base, and retries the marker once`() = runTest {
    drive.seedChange("other-dataset", DATASET_NEW)
    drive.seedBase("b1")
    drive.seedChange("c1")
    drive.seedChange("c2")
    drive.failNext(DriveOp.Create, DriveFault.Fail(GoogleApiError.StorageFull))

    val result = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 3, markers = 1), result)
    val beforeMarker = drive.audit.takeWhile { !(it is DriveEvent.Created && it.id == MARKER_ID) }
    assertEquals(listOf("c1"), beforeMarker.filterIsInstance<DriveEvent.Deleted>().map { it.id })
    assertEquals(listOf("c1", "b1", "c2"), drive.deletedIds)
    assertEquals(setOf("other-dataset", MARKER_ID), drive.files.keys)
    assertEquals(2, drive.calls.count { it == "create:$MARKER_ID:raw" })
  }

  @Test
  fun `a full drive with no change to free deletes nothing before the marker`() = runTest {
    drive.seedBase("b1")
    drive.failNext(DriveOp.Create, DriveFault.Fail(GoogleApiError.StorageFull))

    val result = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 1, markers = 1), result)
    assertTrue(drive.markerCreatedBeforeDeletes())
  }

  @Test
  fun `a second full answer is drive full with the marker absent and the base untouched`() =
      runTest {
        drive.seedBase("b1")
        drive.seedChange("c1")
        drive.seedChange("c2")
        repeat(2) { drive.failNext(DriveOp.Create, DriveFault.Fail(GoogleApiError.StorageFull)) }

        val result = rig.erase()

        assertEquals(
            DriveErasureResult.Incomplete(DriveErasureReason.DriveFull, 1, 0, markers = 0),
            result,
        )
        assertEquals(listOf("c1"), drive.deletedIds)
        assertEquals(setOf("b1", "c2"), drive.files.keys)
        assertEquals(emptyList(), drive.createdMarkerIds)
        val event = rig.telemetry.events.single()
        assertEquals(SyncEventKey.ERASE_INCOMPLETE, event.key)
        assertEquals(SyncReasonCode.DRIVE_FULL, event.reason)
      }

  @Test
  fun `the one change freed for room is reported before it is deleted`() = runTest {
    drive.seedChange("c1")
    drive.seedChange("c2")
    drive.failNext(DriveOp.Create, DriveFault.Fail(GoogleApiError.StorageFull))
    val deletedWhenReported = mutableListOf<Int>()

    val result =
        rig.erase(
            onRoomFreed = {
              deletedWhenReported += drive.deletedIds.size
              true
            }
        )

    assertEquals(DriveErasureResult.Erased(deleted = 2, markers = 1), result)
    assertEquals(listOf(0), deletedWhenReported)
  }

  @Test
  fun `a plan whose room is already freed deletes nothing more on a full drive`() = runTest {
    drive.seedBase("b1")
    drive.seedChange("c1")
    drive.seedChange("c2")
    drive.failNext(DriveOp.Create, DriveFault.Fail(GoogleApiError.StorageFull))

    val result = rig.erase(plan = ERASE_PLAN.copy(roomFreed = true))

    assertEquals(
        DriveErasureResult.Incomplete(DriveErasureReason.DriveFull, 0, 0, markers = 0),
        result,
    )
    assertEquals(emptyList(), drive.deletedIds)
    assertEquals(emptyList(), drive.createdMarkerIds)
  }

  @Test
  fun `a freed change that cannot be recorded is not deleted`() = runTest {
    drive.seedChange("c1")
    drive.failNext(DriveOp.Create, DriveFault.Fail(GoogleApiError.StorageFull))

    val result = rig.erase(onRoomFreed = { false })

    assertEquals(
        DriveErasureResult.Incomplete(DriveErasureReason.Unknown, 0, 0, markers = 0),
        result,
    )
    assertEquals(emptyList(), drive.deletedIds)
  }

  @Test
  fun `a marker names only the plan's new ids and the datasets an old marker named still go`() =
      runTest {
        drive.seedMarker("old-marker", setOf(DATASET_OLD))
        drive.seedChange("old-stray", DATASET_OLD)
        drive.seedChange("c1")
        drive.seedChange("later", DATASET_NEW)
        val plan = ErasePlan(setOf(DATASET_A), MARKER_ID, namedBefore = setOf(DATASET_OLD))

        val result = rig.erase(plan = plan)

        assertEquals(DriveErasureResult.Erased(deleted = 2, markers = 2), result)
        val markers = drive.readableMarkers().associate { it.fileId to it.datasetIds }
        assertEquals(
            mapOf("old-marker" to setOf(DATASET_OLD), MARKER_ID to setOf(DATASET_A)),
            markers,
        )
        assertEquals(setOf("old-stray", "c1"), drive.deletedIds.toSet())
        assertTrue("later" in drive.files, "a dataset the plan never froze is untouched")
      }

  @Test
  fun `a failing marker create is incomplete with nothing deleted and one clean event`() = runTest {
    val failures =
        mapOf(
            List(2) { DriveFault.Fail(GoogleApiError.Unauthorized) } to
                DriveErasureReason.ConsentRequired,
            listOf(DriveFault.Fail(GoogleApiError.PermissionDenied)) to
                DriveErasureReason.PermissionDenied,
            listOf(DriveFault.Fail(GoogleApiError.Network)) to DriveErasureReason.Offline,
            List(BACKOFF_ATTEMPTS) { DriveFault.Fail(GoogleApiError.Transient) } to
                DriveErasureReason.Unknown,
        )
    failures.forEach { (faults, expected) ->
      val local = newErasureDrive()
      val localRig = ErasureRig(local)
      local.seedBase("b1")
      local.seedChange("c1")
      faults.forEach { local.failNext(DriveOp.Create, it) }

      val result = localRig.erase()

      assertEquals(DriveErasureResult.Incomplete(expected, 0, 0, markers = 0), result, "$expected")
      assertTrue(local.deletedIds.isEmpty(), "$expected")
      assertEquals(setOf("b1", "c1"), local.files.keys, "$expected")
      val event = localRig.telemetry.events.single()
      assertEquals(SyncEventKey.ERASE_INCOMPLETE, event.key)
      assertEquals(SyncStep.ERASE_LIST, event.step)
      assertEquals(0, event.counts[SyncCountKey.DELETED])
      assertFalse(localRig.reached.contains(ErasureSteps.checkpoint(ErasureSteps.DriveMarker)))
      assertEquals(
          DriveErasureResult.Erased(deleted = 2, markers = 1),
          localRig.erase(),
          "$expected",
      )
    }
  }

  @Test
  fun `a read-back that does not parse is incomplete with nothing deleted`() = runTest {
    seedAccount()
    drive.onCall(DriveOp.Metadata, nth = 2) {
      drive.lose(MARKER_ID)
      drive
          .view(0)
          .createRaw(
              MARKER_ID,
              mapOf("tallybookKind" to "erase-marker", "formatVersion" to "1", "erasedAt" to "bad"),
              byteArrayOf(1),
          )
    }

    val result = rig.erase()

    assertEquals(
        DriveErasureResult.Incomplete(DriveErasureReason.MarkerMissing, 0, 0, markers = 0),
        result,
    )
    assertTrue(drive.deletedIds.isEmpty())
    assertEquals(SyncReasonCode.MARKER_MISSING, rig.telemetry.events.single().reason)
  }

  @Test
  fun `a marker removed mid-run is written again once under a new ID`() = runTest {
    drive.seedChange("c1")
    var removed = false
    rig.onGap = {
      if (!removed) drive.lose(MARKER_ID)
      removed = true
    }

    val result = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 1, markers = 1), result)
    assertEquals(listOf(MARKER_ID, "f-0001"), drive.createdMarkerIds)
    assertEquals(setOf("f-0001"), drive.files.keys)
    assertEquals(ERASE_PLAN.frozenIds, drive.readableMarkers().single().datasetIds)
    drive.assertNoMarkerDeleted()
  }

  @Test
  fun `a marker removed again is incomplete instead of written a third time`() = runTest {
    drive.seedChange("c1")
    rig.onGap = { drive.files.keys.filter { it in drive.createdMarkerIds }.forEach(drive::lose) }

    val result = rig.erase()

    assertEquals(
        DriveErasureResult.Incomplete(DriveErasureReason.MarkerMissing, 1, 0, markers = 1),
        result,
    )
    assertEquals(2, drive.createdMarkerIds.size)
    assertFalse(rig.reached.contains(ErasureSteps.checkpoint(ErasureSteps.DriveClean)))
  }

  @Test
  fun `no event, result or plan carries an ID, a name or the device`() = runTest {
    drive.seedChange("driveFileId1AbC")
    drive.failNext(DriveOp.Create, DriveFault.Fail(GoogleApiError.PermissionDenied))

    val result = rig.erase()

    val text = rig.telemetry.text() + result + ERASE_PLAN + ERASE_STAMP
    listOf(
            MARKER_ID,
            "driveFileId1AbC",
            DATASET_A.value,
            DATASET_B.value,
            "Pixel 8",
            ERASE_OWNER.subject,
        )
        .forEach { assertFalse(it in text, "$it leaked into $text") }
  }
}
