package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.ErasureRefusal
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.createdMarkerIds
import com.kurobello.tallybook.core.data.sync.hidingErased
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_KIND
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * What the erase does on Drive: the marker is the first write and the plan's own, a frozen set is
 * never widened, a create that lands late is hidden and swept, a failed marker or delete leaves the
 * erase pending, Drive being full costs one change file and never a base, and a person who starts
 * fresh with the same account gets a new dataset the old marker never reaches.
 */
class ErasureDriveSimTest {
  private val a = SIM_ACCOUNT_A

  private val grant = DriveAccessGrant("sim-token:${a.subject}:0", GoogleScopes.driveAccess)

  @Test
  fun `the marker and the plan are persisted before any Drive write, then the marker goes first`() =
      runPhone(seed = 50) {
        openAccount(a, guestRows = 2)
        val d = device
        d.accessCheck = AccessCheck.CreatesAndDeletes
        seedDriveFile(a, "leftover-base", SyncFileKind.Base)
        seedDriveFile(a, "leftover-change", SyncFileKind.Change)
        val record = checkNotNull(d.retainedRecord(a))
        val held = d.suspendAt(ErasureSteps.checkpoint(ErasureSteps.Persisted), 1)
        var auditAtStart = -1
        val outcomes = mutableListOf<ErasureOutcome?>()
        val run = launch {
          outcomes += d.erase(afterReauthentication = { auditAtStart = driveA.audit.size })
        }

        d.advanceUntilHeld(held)
        val plan = checkNotNull(records().recordOf(a.subject)?.googleErasePending)
        assertEquals(setOf(record.dataset.id, LEFTOVER_ID), plan.frozenIds, "the P2 loser is named")
        assertEquals(auditAtStart, driveA.audit.size, "Drive was written before the plan")
        assertTrue(driveA.markerIds().isEmpty())
        held.release()
        advanceUntil("the erasure ends") { outcomes.isNotEmpty() }
        run.join()

        assertEquals(listOf<ErasureOutcome?>(ErasureOutcome.Erased), outcomes)
        driveA.assertMarkerFirst(auditAtStart, plan)
        assertErased(a, record, plan.frozenIds)
        checkNoFailures()
      }

  /**
   * A create sent before the session was cancelled and accepted by Drive only after the erase
   * finished: no listing of the run could have shown it, so this run cannot delete it. Every
   * listing hides it (its dataset is named by the marker) and the first listing of the next session
   * removes it.
   */
  @Test
  fun `a create accepted after the final listing is hidden, then swept by the next listing`() =
      runPhone(seed = 51) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        val held = d.view.holdNextCreate()
        d.insertMovimiento(7_000L, 4)
        advanceUntil("a create is on the wire") { held.isSent }
        val staged = assertNotNull(d.stateStore().current()?.staged?.fileId)

        assertEquals(ErasureOutcome.Erased, d.erase())

        assertFalse(driveA.hasFile(staged), "the held create had landed already")
        assertErased(a, record)
        held.release()
        assertTrue(driveA.hasFile(staged), "the late create never landed")
        val listing = (d.view.list(grant) as GoogleApiResult.Success).value.hidingErased()
        assertEquals(emptyList(), listing.files, "a stray of an erased dataset is listed")
        assertEquals(listOf(staged), listing.erasure.strays.map { it.fileId })
        assertEquals(1, listing.erasure.markers.size)

        d.associate(moves = false, account = a)
        backUpUntilIdle()

        assertFalse(driveA.hasFile(staged), "the next listing did not sweep the stray")
        assertEquals(1, d.telemetry.events.count { it.key == SyncEventKey.ERASE_STRAY_REMOVED })
        assertEquals(1, driveA.markerIds().size, "the marker is never swept")
        checkNoFailures()
      }

  @Test
  fun `a failed marker create leaves the erasure pending with nothing deleted`() =
      listOf(
              FailedMarker("two 401s", DriveErasureReason.ConsentRequired) { d ->
                repeat(2) {
                  d.view.failNext(DriveOp.Create, DriveFault.Fail(GoogleApiError.Unauthorized))
                }
              },
              FailedMarker("a 403", DriveErasureReason.PermissionDenied) { d ->
                d.view.failNext(DriveOp.Create, DriveFault.Fail(GoogleApiError.PermissionDenied))
              },
              FailedMarker("the phone going offline", DriveErasureReason.Offline) { d ->
                d.view.onCall(DriveOp.Create, 1) { d.setNetwork(false) }
              },
          )
          .forEach { case -> runPhone(seed = 52) { failMarkerThenResume(case) } }

  private class FailedMarker(
      val name: String,
      val reason: DriveErasureReason,
      val fail: (SimDevice) -> Unit,
  )

  private suspend fun SimPhone.failMarkerThenResume(case: FailedMarker) {
    device.autoResume = false
    openAccount(a, guestRows = 2)
    val d = device
    seedDriveFile(a, "leftover-change", SyncFileKind.Change)
    val record = checkNotNull(d.retainedRecord(a))
    val auditBefore = driveA.audit.size

    val outcome = d.erase(afterReauthentication = { case.fail(d) })

    assertEquals(ErasureOutcome.Incomplete(case.reason), outcome, case.name)
    assertEquals(emptyList(), driveA.audit.drop(auditBefore), "${case.name}: Drive changed")
    assertTrue(driveA.markerIds().isEmpty(), case.name)
    assertNotNull(records().recordOf(a.subject)?.googleErasePending, case.name)
    d.assertGateReleased(a.subject)
    d.restart()
    d.assertErasePending(record)
    d.setNetwork(true)

    d.startResumer()
    d.advance(10.minutes)

    assertErased(a, record, plannedIds(record) + LEFTOVER_ID)
    assertEquals(1, driveA.createdMarkerIds.size, case.name)
    checkNoFailures()
  }

  @Test
  fun `a full Drive costs one change file at the marker create and never a base`() =
      runPhone(seed = 53) {
        openAccount(a, guestRows = 2)
        val d = device
        seedDriveFile(a, "leftover-base", SyncFileKind.Base)
        seedDriveFile(a, "leftover-change", SyncFileKind.Change)
        val record = checkNotNull(d.retainedRecord(a))
        val auditBefore = driveA.audit.size
        // The one delete that makes room frees the space the second create needs.
        d.view.onCall(DriveOp.Delete, 1) { drive.full = false }
        drive.full = true

        assertEquals(ErasureOutcome.Erased, d.erase())

        val history = driveA.audit.drop(auditBefore)
        val firstDelete = history.indexOfFirst { it is DriveEvent.Deleted }
        val marker = history.indexOfFirst {
          it is DriveEvent.Created && it.tallybookKind == ERASE_MARKER_KIND
        }
        assertTrue(
            firstDelete in 0 until marker,
            "the room was not made before the marker: $history",
        )
        val room = history[firstDelete] as DriveEvent.Deleted
        assertEquals(
            SyncFileKind.Change.wireName,
            createdKindOf(room.id),
            "a base was deleted for room",
        )
        val before = history.take(marker).filterIsInstance<DriveEvent.Deleted>()
        assertEquals(1, before.size, "more than one file was deleted before the marker")
        assertErased(a, record, plannedIds(record) + LEFTOVER_ID)
        checkNoFailures()
      }

  @Test
  fun `a Drive that is still full leaves the erasure pending after one change file`() =
      runPhone(seed = 54) {
        device.autoResume = false
        openAccount(a, guestRows = 2)
        val d = device
        seedDriveFile(a, "leftover-change", SyncFileKind.Change)
        val record = checkNotNull(d.retainedRecord(a))
        val auditBefore = driveA.audit.size
        drive.full = true

        val outcome = d.erase()

        assertEquals(ErasureOutcome.Incomplete(DriveErasureReason.DriveFull), outcome)
        val deleted = driveA.audit.drop(auditBefore).filterIsInstance<DriveEvent.Deleted>()
        assertEquals(1, deleted.size, "more than one file was deleted for room")
        assertEquals(SyncFileKind.Change.wireName, createdKindOf(deleted.single().id))
        assertTrue(driveA.markerIds().isEmpty())
        assertNotNull(records().recordOf(a.subject)?.googleErasePending)
        d.restart()
        d.assertErasePending(record)
        drive.full = false

        d.startResumer()
        d.advance(10.minutes)

        assertErased(a, record, plannedIds(record) + LEFTOVER_ID)
        checkNoFailures()
      }

  @Test
  fun `a resume on a Drive that is still full frees no second change file`() =
      runPhone(seed = 58) {
        device.autoResume = false
        openAccount(a, guestRows = 2)
        val d = device
        seedDriveFile(a, "leftover-change-1", SyncFileKind.Change)
        seedDriveFile(a, "leftover-change-2", SyncFileKind.Change)
        val record = checkNotNull(d.retainedRecord(a))
        drive.full = true

        assertEquals(ErasureOutcome.Incomplete(DriveErasureReason.DriveFull), d.erase())

        val auditAfterFirst = driveA.audit.size
        assertEquals(1, driveA.audit.filterIsInstance<DriveEvent.Deleted>().size)
        assertTrue(checkNotNull(records().recordOf(a.subject)?.googleErasePending).roomFreed)
        d.restart()
        d.startResumer()
        d.advance(10.minutes)

        val afterResume = driveA.audit.drop(auditAfterFirst)
        assertEquals(emptyList(), afterResume.filterIsInstance<DriveEvent.Deleted>())
        assertNotNull(records().recordOf(a.subject)?.googleErasePending)
        drive.full = false
        d.restart()
        d.startResumer()
        d.advance(10.minutes)

        assertErased(a, record, plannedIds(record) + LEFTOVER_ID)
        checkNoFailures()
      }

  /**
   * Every erase leaves a marker that is never deleted, so the ids they name must not count against
   * the cap of the next erase, and the next marker must not name them again.
   */
  @Test
  fun `an account that erased seventy times erases again and names only its new ids`() =
      runPhone(seed = 59) {
        openAccount(a, guestRows = 2)
        val d = device
        val remote: SyncRemote = d.view
        repeat(PRIOR_ERASES) { index ->
          val named = setOf(datasetId("erased-dataset-$index"))
          remote.createEraseMarker(grant, "old-marker-$index", EraseMarkerData(named, PRIOR, null))
        }
        seedDriveFile(a, "old-stray", SyncFileKind.Change, dataset = "erased-dataset-3")
        val record = checkNotNull(d.retainedRecord(a))

        assertEquals(ErasureOutcome.Erased, d.erase())

        val markers = driveA.markers().filterIsInstance<SyncFile.EraseMarker>()
        assertEquals(PRIOR_ERASES + 1, markers.size)
        val fresh = markers.single { !it.fileId.startsWith("old-marker-") }
        assertEquals(plannedIds(record), fresh.datasetIds)
        assertFalse(driveA.hasFile("old-stray"), "a file of an earlier erase's dataset was left")
        assertEquals(PRIOR_ERASES + 1, driveA.markerIds().size)
        checkNoFailures()
      }

  @Test
  fun `a Drive with 61 datasets refuses before any change`() =
      runPhone(seed = 55) {
        openAccount(a, guestRows = 2)
        val d = device
        repeat(OTHER_DATASETS) { index ->
          val suffix = index.toString().padStart(2, '0')
          seedDriveFile(a, "other-$suffix", SyncFileKind.Change, dataset = "other-dataset-$suffix")
        }
        val record = checkNotNull(d.retainedRecord(a))
        val auditBefore = driveA.audit.size
        val filesBefore = driveA.files.keys

        val outcome = d.erase()

        assertEquals(ErasureOutcome.Refused(ErasureRefusal.TooManyDatasets), outcome)
        assertEquals(auditBefore, driveA.audit.size, "Drive changed")
        assertEquals(filesBefore, driveA.files.keys)
        assertNull(records().recordOf(a.subject)?.googleErasePending, "a marker was persisted")
        d.assertGateReleased(a.subject)
        assertTrue(d.isGoogleOpen, "the session was closed")
        assertEquals(record, records().recordOf(a.subject))
        d.insertMovimiento(5_500L, 6)
        d.advance(10.minutes)
        d.backUpNow()
        assertTrue(driveA.syncFilesCreatedSince(auditBefore).isNotEmpty(), "the backup stopped")
        checkNoFailures()
      }

  /**
   * The first removal of the marker is repaired by writing it once more under a new ID; the second
   * (here in the read-back of the new one) ends the erase as incomplete with the marker missing.
   */
  @Test
  fun `a marker removed during the erasure is rewritten once and a second removal stops it`() =
      runPhone(seed = 56) {
        device.autoResume = false
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        d.view.onCall(DriveOp.Delete, 1) {
          driveA.markerIds().forEach(drive::lose)
          // After the clean listing the erase probes the old marker (1), writes a new one and reads
          // it back (2).
          d.view.onCall(DriveOp.Metadata, 2) { driveA.markerIds().forEach(drive::lose) }
        }

        val outcome = d.erase()

        assertEquals(ErasureOutcome.Incomplete(DriveErasureReason.MarkerMissing), outcome)
        assertEquals(2, driveA.createdMarkerIds.size, "the marker was not rewritten exactly once")
        assertTrue(driveA.markerIds().isEmpty())
        assertNotNull(records().recordOf(a.subject)?.googleErasePending)
        assertTrue(files.exists(record.dataset), "the phone was erased without a marker on Drive")
      }

  @Test
  fun `a marker removed once during the erasure is rewritten and the erase completes`() =
      runPhone(seed = 57) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        d.view.onCall(DriveOp.Delete, 1) { driveA.markerIds().forEach(drive::lose) }

        assertEquals(ErasureOutcome.Erased, d.erase())

        assertEquals(2, driveA.createdMarkerIds.size, "the marker was not rewritten exactly once")
        assertEquals(1, driveA.markerIds().size)
        assertErased(a, record)
        checkNoFailures()
      }

  @Test
  fun `a fresh start after the erasure gets a new dataset that the old marker never reaches`() =
      listOf("a-dataset-0000", "a-dataset-0009").forEach { newId ->
        runPhone(seed = 58) {
          openAccount(a, guestRows = 2)
          val d = device
          val record = checkNotNull(d.retainedRecord(a))
          assertEquals(ErasureOutcome.Erased, d.erase())
          assertErased(a, record)
          val marker = driveA.markerIds().single()
          d.datasetIds.enqueue(newId)
          val auditBefore = driveA.audit.size

          d.associate(moves = false, account = a)
          d.insertMovimiento(4_000L, 4)
          backUpUntilIdle()

          val fresh = checkNotNull(d.retainedDataset(a))
          assertEquals(newId, fresh.id.value)
          assertNotEquals(record.dataset.id, fresh.id)
          assertEquals(listOf(marker), driveA.markerIds(), "the marker was touched")
          val created = driveA.syncFilesCreatedSince(auditBefore)
          assertTrue(created.isNotEmpty(), "the new dataset never published")
          assertTrue(created.all { it.properties.datasetId == fresh.id })
          assertTrue(d.inSession<SyncCoordinator>().status.value is SyncStatus.UpToDate)
          assertTrue(d.telemetry.crumbs.none { it is SyncBreadcrumb.ErasedElsewhere })
          assertEquals(0, d.telemetry.events.count { it.key == SyncEventKey.ERASE_STRAY_REMOVED })
          checkNoFailures()
        }
      }

  /** A marker that names nothing readable never erases and never pauses the backup. */
  @Test
  fun `a corrupt marker beside a fresh start is reported and the backup goes on`() =
      runPhone(seed = 59) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        assertEquals(ErasureOutcome.Erased, d.erase())
        assertErased(a, record)
        val corrupt =
            d.view.createRaw(
                "corrupt-marker",
                mapOf(
                    "tallybookKind" to ERASE_MARKER_KIND,
                    "formatVersion" to "1",
                    "idCount" to "9",
                ),
                byteArrayOf(1),
            )
        assertIs<GoogleApiResult.Success<*>>(corrupt)

        d.associate(moves = false, account = a)
        d.insertMovimiento(4_000L, 4)
        backUpUntilIdle()

        val reports = d.telemetry.events.filter { it.key == SyncEventKey.ERASE_MARKER_UNREADABLE }
        assertEquals(1, reports.size, "the corrupt marker must be reported once per process")
        assertEquals(1, reports.single().counts[SyncCountKey.MARKERS])
        assertEquals(null, d.pauseNow())
        val shown = d.telemetry.text()
        listOf(a.subject, a.email, SIM_DEVICE_NAME, "corrupt-marker", record.dataset.id.value)
            .forEach { assertFalse(it in shown, "$it appears in: $shown") }

        d.restart()
        d.insertMovimiento(5_000L, 5)
        backUpUntilIdle()
        val afterRestart =
            d.telemetry.events.filter { it.key == SyncEventKey.ERASE_MARKER_UNREADABLE }
        assertEquals(2, afterRestart.size, "a fresh process must report the marker again")
        checkNoFailures()
      }

  /**
   * A dataset another device created after the plan was frozen is neither deleted by the run nor by
   * its resume, and the marker never names it.
   */
  @Test
  fun `a dataset created after the plan is never deleted by the run or by its resume`() =
      listOf(true, false).forEach { killed ->
        runPhone(seed = 60) {
          device.autoResume = false
          openAccount(a, guestRows = 2)
          val d = device
          val record = checkNotNull(d.retainedRecord(a))
          val later = "later-dataset"
          if (killed) {
            assertNull(
                d.erase(
                    afterReauthentication = { ErasureKill.AtStep(ErasureSteps.Persisted).arm(d) }
                )
            )
            seedDriveFile(a, "later-base", SyncFileKind.Base, dataset = later)
            d.assertErasePending(record)
            d.startResumer()
            d.advance(10.minutes)
          } else {
            d.view.onCall(DriveOp.Delete, 1) {
              seedDriveFile(a, "later-base", SyncFileKind.Base, dataset = later)
            }
            assertEquals(ErasureOutcome.Erased, d.erase())
          }

          assertEquals(setOf("later-base"), driveA.files(excludingMarkers = true).keys, "$killed")
          assertAccountGone(a, record, plannedIds(record), allowedFiles = setOf("later-base"))
          val named = (driveA.markers().single() as SyncFile.EraseMarker).datasetIds
          assertFalse(datasetId(later) in named, "$killed: the marker names the later dataset")
          assertEquals(1, driveA.createdMarkerIds.size)
          checkNoFailures()
        }
      }

  private fun SimPhone.createdKindOf(id: String): String =
      driveA.audit.filterIsInstance<DriveEvent.Created>().first { it.id == id }.tallybookKind

  private companion object {
    const val OTHER_DATASETS = 60
    const val PRIOR_ERASES = 70
    val PRIOR = Instant.fromEpochSeconds(1_800_000_000)
  }
}
