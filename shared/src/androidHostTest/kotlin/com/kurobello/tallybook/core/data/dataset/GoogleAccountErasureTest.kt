package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_A
import com.kurobello.tallybook.core.data.dataset.ErasureCast.ACCOUNT_B
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_FORMER
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_ORPHAN
import com.kurobello.tallybook.core.data.dataset.ErasureCast.A_ROW
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_DATASET
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_FORMER
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_ORPHAN
import com.kurobello.tallybook.core.data.dataset.ErasureCast.B_ROW
import com.kurobello.tallybook.core.data.dataset.ErasureCast.GUEST_ROW
import com.kurobello.tallybook.core.data.dataset.ErasureCast.UNPROVABLE_ORPHAN
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.data.sync.ProductionDrive
import com.kurobello.tallybook.core.data.sync.createdMarkerIds
import com.kurobello.tallybook.core.data.sync.dataFileIds
import com.kurobello.tallybook.core.data.sync.isMarker
import com.kurobello.tallybook.core.data.sync.readableMarkers
import com.kurobello.tallybook.core.data.sync.simulation.DriveEvent
import com.kurobello.tallybook.core.data.sync.simulation.DriveFault
import com.kurobello.tallybook.core.data.sync.simulation.DriveOp
import com.kurobello.tallybook.core.data.sync.simulation.FakeDrive
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureEffect
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureMessage
import com.kurobello.tallybook.feature.erasure.viewmodel.effect
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val SUBJECT = ACCOUNT_A.subject

private fun idOf(raw: String) = checkNotNull(DatasetId.parse(raw))

private val ALL_STEPS: List<SyncCheckpoint> = ErasureSteps.All.map(ErasureSteps::checkpoint)

@OptIn(ExperimentalCoroutinesApi::class)
class GoogleAccountErasureTest {
  private lateinit var directory: File
  private val beds = mutableListOf<ErasureBed>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("account-erasure").toFile()
  }

  @AfterTest
  fun tearDown() {
    beds.forEach(ErasureBed::close)
    directory.deleteRecursively()
  }

  private fun TestScope.bed(
      state: RetainedState,
      drive: FakeDrive = newFakeDrive(),
      start: Boolean = true,
      files: Boolean = true,
  ): ErasureBed =
      ErasureBed(this, directory, state, drive).also { bed ->
        beds += bed
        if (files) {
          state.records.forEach {
            bed.seed(it.dataset, if (it.dataset == A_DATASET) A_ROW else B_ROW)
          }
        }
        if (start) bed.start()
      }

  /** Account A's database, its leftover, an orphan of its own and what an erasure must delete. */
  private suspend fun seedAccountA(bed: ErasureBed) {
    bed.seed(A_DATASET, A_ROW)
    bed.files.writeDatabase(A_FORMER)
    bed.files.writeDatabase(A_ORPHAN)
    bed.files.saveCopy(A_DATASET, Instant.parse("2026-03-04T05:06:07Z"))
    bed.files.saveCopy(A_FORMER, Instant.parse("2026-03-05T05:06:07Z"))
  }

  /** Account B's database, leftover, copies, an orphan proven B's and one nobody can prove. */
  private suspend fun seedAccountB(bed: ErasureBed) {
    bed.seed(B_DATASET, B_ROW)
    bed.files.writeDatabase(B_FORMER)
    bed.files.writeDatabase(B_ORPHAN)
    bed.files.writeDatabase(UNPROVABLE_ORPHAN, association = null)
    bed.files.saveCopy(B_DATASET, Instant.parse("2026-03-04T05:06:07Z"))
    bed.files.saveCopy(B_FORMER, Instant.parse("2026-03-05T05:06:07Z"))
  }

  private fun ErasureBed.guestlessIds() =
      files.idsOnDisk().filter { it != Dataset.Guest.id }.toSet()

  private fun ErasureBed.accountBSnapshot() =
      files.snapshot(ACCOUNT_B.subject, listOf(B_DATASET, B_FORMER))

  private suspend fun FakeDrive.seedAccountFiles() {
    seedFile("base-1", SyncFileKind.Base)
    seedFile("change-1", SyncFileKind.Change)
    seedFile("change-2", SyncFileKind.Change)
    seedFile("base-b", SyncFileKind.Base, dataset = "dataset-b")
  }

  // ---- the full erasure --------------------------------------------------------------------

  @Test
  fun `the account's data goes from Drive and the phone in order, then the person is signed out`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(retainedOf(recordA(former = A_FORMER), recordB()), drive)
        seedAccountA(bed)
        seedAccountB(bed)
        bed.seed(Dataset.Guest, GUEST_ROW)
        assertEquals(A_DATASET, bed.fixture.openDataset())
        var openAtFirstDelete: Dataset? = null
        var markedAtFirstDelete: Boolean? = null
        var planAtPersisted: ErasePlan? = null
        var driveEventsAtPersisted = -1
        bed.atCheckpoint = {
          if (it == ErasureSteps.checkpoint(ErasureSteps.Persisted)) {
            planAtPersisted = bed.recordOf(ACCOUNT_A)?.googleErasePending
            driveEventsAtPersisted = drive.audit.size
          }
        }
        drive.onCall(DriveOp.Delete, 1) {
          openAtFirstDelete = bed.fixture.openDataset()
          markedAtFirstDelete = bed.recordOf(ACCOUNT_A)?.googleErasePending != null
        }

        assertEquals(ErasureOutcome.Erased, bed.erase())

        assertEquals(true, bed.retained.gateHeldAtMark, "the gate was not held before the marker")
        assertEquals(Dataset.Guest, openAtFirstDelete, "the owner's session was open at the delete")
        assertEquals(true, markedAtFirstDelete, "the marker was not persisted at the delete")
        assertEquals(ALL_STEPS, bed.reached)
        assertTrue(drive.dataFileIds.isEmpty(), "Tallybook files are left: ${drive.dataFileIds}")
        assertEquals(
            4,
            drive.audit.count { it is DriveEvent.Created && !it.isMarker },
            "the erasure created a file other than its marker",
        )
        val plan = checkNotNull(planAtPersisted) { "no plan was on the record at Persisted" }
        val ids = setOf(A_DATASET.id, A_FORMER.id) + listOf("dataset-a", "dataset-b").map(::idOf)
        assertEquals(ids, plan.frozenIds)
        assertEquals(4, driveEventsAtPersisted, "the precondition changed Drive")
        assertEquals(listOf(plan.markerFileId), drive.createdMarkerIds)
        val marker = drive.readableMarkers().single()
        assertEquals("Test phone", marker.device)
        assertEquals(plan.frozenIds, marker.datasetIds)
        val markerCreate = drive.audit.indexOfFirst { it is DriveEvent.Created && it.isMarker }
        val firstDelete = drive.audit.indexOfFirst { it is DriveEvent.Deleted }
        assertTrue(markerCreate in 0 until firstDelete, "the marker came after a delete")
        assertFalse(bed.files.exists(A_DATASET))
        assertFalse(bed.files.exists(A_FORMER))
        assertFalse(bed.files.exists(A_ORPHAN))
        assertTrue(bed.files.copiesOf(SUBJECT).isEmpty())
        assertEquals(1, bed.artifacts.clears)
        assertNull(bed.recordOf(ACCOUNT_A))
        assertNull(bed.fixture.retained.signOutOwed)
        assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
        assertEquals(1, bed.fixture.links.signOutCalls)
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertEquals(listOf(GUEST_ROW), bed.rowsOf(Dataset.Guest))
        assertFalse(bed.gate.isHeld(SUBJECT))
        assertIs<TransitionState.Idle>(bed.transitions.state.value)
      }

  @Test
  fun `a Drive file without a Tallybook kind survives and only the marker is created`() = runTest {
    val production = ProductionDrive()
    production.addBase("b1", "dataset-a", supersedes = listOf("p1"))
    production.addBase("p1", "dataset-a")
    production.addChange("c1", "dataset-a")
    production.addMoneta("monetaFile1")
    val bed =
        ErasureBed(
                this,
                directory,
                retainedOf(recordA()),
                production.remote(),
                production.engine,
            )
            .also { beds += it }
    bed.seed(A_DATASET, A_ROW)
    bed.start()

    assertEquals(ErasureOutcome.Erased, bed.erase())

    assertEquals(setOf("monetaFile1", "generated-1"), production.files.keys)
    assertEquals(1, production.requests.count { it.startsWith("POST") }, "only the erase marker")
  }

  @Test
  fun `another account is untouched, its dataset still opens and the guest survives`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(retainedOf(recordA(former = A_FORMER), recordB()), drive)
    seedAccountA(bed)
    seedAccountB(bed)
    bed.seed(Dataset.Guest, GUEST_ROW)
    val bFiles = bed.accountBSnapshot()
    val bRecord = bed.recordOf(ACCOUNT_B)

    assertEquals(ErasureOutcome.Erased, bed.erase())

    assertEquals(bFiles, bed.accountBSnapshot())
    assertEquals(bRecord, bed.recordOf(ACCOUNT_B))
    assertTrue(bed.files.exists(B_ORPHAN) && bed.files.exists(UNPROVABLE_ORPHAN))
    assertEquals(listOf(GUEST_ROW), bed.rowsOf(Dataset.Guest))
    assertIs<DataOutcome.Success<*>>(bed.fixture.controller.open(B_DATASET))
    assertEquals(B_DATASET, bed.fixture.openDataset())
    assertEquals(listOf(B_ROW), bed.rowsOf(B_DATASET))
  }

  @Test
  fun `a staged file ID is deleted although no listing shows the file`() = runTest {
    val drive = newFakeDrive()
    drive.createLag = 50
    drive.seedFile("staged-file", SyncFileKind.Change)
    drive.createLag = 0
    val bed = bed(retainedOf(recordA()), drive)
    bed.seed(A_DATASET, A_ROW)
    bed.stage(A_DATASET, "staged-file")

    assertEquals(ErasureOutcome.Erased, bed.erase())

    assertFalse(drive.hasFile("staged-file"))
    assertTrue(drive.audit.filterIsInstance<DriveEvent.Deleted>().any { it.id == "staged-file" })
  }

  // ---- preconditions -----------------------------------------------------------------------

  @Test
  fun `a refused precondition changes nothing, holds no gate and writes no marker`() = runTest {
    val cases =
        mapOf<String, (ErasureBed, FakeDrive) -> ErasureRefusal>(
            "guest link" to
                { bed, _ ->
                  bed.fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
                  ErasureRefusal.NotSignedInAsOwner
                },
            "undecided link" to
                { bed, _ ->
                  bed.fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
                  ErasureRefusal.NotSignedInAsOwner
                },
            "unreadable store" to
                { bed, _ ->
                  bed.fixture.retained.failReads(DataError.Local(IOException("store")))
                  ErasureRefusal.LocalStorage
                },
            "an account without a record" to
                { bed, _ ->
                  bed.fixture.links.state.value =
                      linkOf(GoogleAccount("subject-C", "c@example.com", "C"))
                  ErasureRefusal.NoRetained
                },
            "unauthorized twice" to
                { _, drive ->
                  repeat(2) {
                    drive.failNext(DriveOp.List, DriveFault.Fail(GoogleApiError.Unauthorized))
                  }
                  ErasureRefusal.DriveUnavailable(GoogleAccessError.Unauthorized)
                },
            "permission denied" to
                { _, drive ->
                  drive.failNext(DriveOp.List, DriveFault.Fail(GoogleApiError.PermissionDenied))
                  ErasureRefusal.DriveUnavailable(GoogleAccessError.PermissionDenied)
                },
            "network error" to
                { _, drive ->
                  drive.failNext(DriveOp.List, DriveFault.Fail(GoogleApiError.Network))
                  ErasureRefusal.Offline
                },
        )
    val driveCases = setOf("unauthorized twice", "permission denied", "network error")
    cases.forEach { (name, arrange) ->
      val drive = newFakeDrive().also { it.seedAccountFiles() }
      val bed = bed(retainedOf(recordA(), recordB()), drive)
      bed.seed(B_DATASET, B_ROW)
      val filesBefore = bed.guestlessIds()
      val recordsBefore = bed.records
      val expected = arrange(bed, drive)
      runCurrent()
      val linkBefore = bed.fixture.links.state.value

      assertEquals(ErasureOutcome.Refused(expected), bed.erase(), name)

      assertEquals(0, bed.retained.markCalls, name)
      assertFalse(bed.gate.isHeld(SUBJECT), name)
      assertTrue(bed.reached.isEmpty(), name)
      if (name != "unreadable store") assertEquals(recordsBefore, bed.records, name)
      assertEquals(linkBefore, bed.fixture.links.state.value, name)
      assertEquals(filesBefore, bed.guestlessIds(), name)
      assertEquals(4, drive.files.size, name)
      assertTrue(drive.audit.none { it is DriveEvent.Deleted }, name)
      assertIs<TransitionState.Idle>(bed.transitions.state.value, name)
      assertNull(bed.fixture.retained.signOutOwed, name)
      if (name in driveCases) assertEquals(A_DATASET, bed.fixture.openDataset(), name)
    }
  }

  @Test
  fun `more datasets than one marker names refuse before anything changes`() = runTest {
    val drive = newFakeDrive()
    (1..61).forEach {
      drive.seedFile("file-$it", SyncFileKind.Base, dataset = "set-%04d".format(it))
    }
    val bed = bed(retainedOf(recordA(), recordB()), drive)
    val filesBefore = bed.guestlessIds()
    val recordsBefore = bed.records

    assertEquals(ErasureOutcome.Refused(ErasureRefusal.TooManyDatasets), bed.erase())

    assertEquals(0, bed.retained.markCalls)
    assertFalse(bed.gate.isHeld(SUBJECT))
    assertTrue(bed.reached.isEmpty())
    assertEquals(recordsBefore, bed.records)
    assertEquals(filesBefore, bed.guestlessIds())
    assertEquals(61, drive.files.size)
    assertTrue(drive.audit.none { it is DriveEvent.Deleted })
    assertEquals(A_DATASET, bed.fixture.openDataset())
    assertIs<TransitionState.Idle>(bed.transitions.state.value)
  }

  // ---- the preflight -----------------------------------------------------------------------

  @Test
  fun `the preflight names the account whatever the guest copy and protected copies are`() =
      runTest {
        val drive = newFakeDrive()
        val bed = bed(retainedOf(recordA(claim = GuestClaim.Moved), recordB()), drive)
        bed.seed(A_DATASET, A_ROW)
        bed.seed(B_DATASET, B_ROW)
        bed.files.saveCopy(A_DATASET)

        assertEquals(ErasePreflight.Ready(A_DATASET), bed.erasure.preflight())

        bed.fixture.retained.set(retainedOf(recordA(), recordB()))
        assertEquals(ErasePreflight.Ready(A_DATASET), bed.erasure.preflight())
        assertTrue(drive.calls.isEmpty(), "the preflight called Drive: ${drive.calls}")
      }

  @Test
  fun `the preflight tells whether the erase marker is already persisted`() = runTest {
    val bed = bed(retainedOf(recordA(marked = TEST_ERASE_PLAN)), newFakeDrive())

    assertEquals(ErasePreflight.Ready(A_DATASET, marked = true), bed.erasure.preflight())

    bed.fixture.retained.set(retainedOf(recordA()))

    assertEquals(ErasePreflight.Ready(A_DATASET, marked = false), bed.erasure.preflight())
  }

  @Test
  fun `the preflight answers the other cases without reading the guest copy`() = runTest {
    // No dataset file: startup opens the guest with an error, and the dataset cannot be read.
    val bed = bed(retainedOf(recordA(claim = GuestClaim.Moved)), files = false)

    assertEquals(ErasePreflight.Ready(A_DATASET), bed.erasure.preflight())

    bed.fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
    assertEquals(ErasePreflight.NotSignedInAsOwner, bed.erasure.preflight())
    bed.fixture.links.state.value = linkOf(ACCOUNT_B)
    assertEquals(ErasePreflight.NoRetained, bed.erasure.preflight())
    bed.fixture.retained.failReads(DataError.Local(IOException("store")))
    assertEquals(ErasePreflight.LocalStorage, bed.erasure.preflight())
  }

  @Test
  fun `the preflight of a record that carries the erased-elsewhere intent is not ready`() =
      runTest {
        val bed = bed(retainedOf(recordA(), recordB()), start = false)
        bed.fixture.retained.markErasedElsewhere(SUBJECT, setOf(A_DATASET.id), "Pixel 8")

        assertEquals(ErasePreflight.ErasedElsewhere, bed.erasure.preflight())
      }

  // ---- a reaction that holds the account -----------------------------------------------------

  @Test
  fun `an erase that races a reaction leaves its hold and intent and ends in no storage refusal`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(retainedOf(recordA(), recordB()), drive, start = false)
        seedAccountA(bed)
        bed.start()
        val reactionHold = bed.gate.hold(SUBJECT)
        bed.fixture.retained.markErasedElsewhere(SUBJECT, setOf(A_DATASET.id), "Pixel 8")
        val filesBefore = bed.guestlessIds()

        val outcome = bed.erase()

        assertEquals(ErasureOutcome.Refused(ErasureRefusal.ErasedElsewhere), outcome)
        assertTrue(bed.gate.isHeld(SUBJECT), "the erase released the reaction's hold")
        assertEquals(ErasedElsewhereIntent("Pixel 8"), bed.recordOf(ACCOUNT_A)?.erasedElsewhere)
        assertNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
        assertEquals(filesBefore, bed.guestlessIds())
        assertTrue(drive.audit.none { it is DriveEvent.Deleted })

        bed.gate.release(reactionHold)

        assertFalse(bed.gate.isHeld(SUBJECT))
      }

  @Test
  fun `a profile erase that races a real reaction leaves it to finish and release its own hold`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(retainedOf(recordA(), recordB()), drive)
        seedAccountA(bed)
        val finisher =
            ErasedElsewhereFinisher(
                bed.retained,
                bed.fixture.links,
                bed.fixture.controller,
                {
                  RetainedDatasetEraser(
                      bed.fixture.controller,
                      bed.retained,
                      bed.storage,
                      bed.artifacts,
                      bed.files.protectedCopies,
                      bed.gate,
                  )
                },
                OwedSignOut(bed.retained, bed.fixture.links),
                bed.gate,
            )
        val reaction =
            ErasedElsewhereReaction(
                bed.retained,
                bed.gate,
                finisher,
                bed.transitions,
                backgroundScope,
            )

        reaction.requested(A_DATASET, setOf(A_DATASET.id), "Pixel 8")
        val outcome = bed.erase()
        runCurrent()

        assertEquals(ErasureOutcome.Refused(ErasureRefusal.ErasedElsewhere), outcome)
        assertTrue(bed.gate.isHeld(SUBJECT), "the erase lifted the reaction's hold")
        assertEquals(ErasedElsewhereIntent("Pixel 8"), bed.recordOf(ACCOUNT_A)?.erasedElsewhere)

        assertTrue(finisher.finish(SUBJECT))

        assertNull(bed.recordOf(ACCOUNT_A))
        assertFalse(bed.files.exists(A_DATASET))
        assertFalse(bed.gate.isHeld(SUBJECT))
        assertTrue(drive.audit.none { it is DriveEvent.Deleted })
      }

  @Test
  fun `a resume of a persisted plan proceeds over a leftover hold and lifts it with its own`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(retainedOf(recordA(marked = ERASURE_PLAN_A), recordB()), drive)
        seedAccountA(bed)
        bed.gate.hold(SUBJECT)
        bed.gate.hold(SUBJECT)
        drive.onCall(DriveOp.Delete, 2) {
          drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }

        val first = bed.erase()

        assertIs<ErasureOutcome.Incomplete>(first)
        assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
        assertFalse(bed.gate.isHeld(SUBJECT), "the resume left the holds of an earlier run")

        bed.gate.hold(SUBJECT)

        assertEquals(ErasureOutcome.Erased, bed.erase())
        assertNull(bed.recordOf(ACCOUNT_A))
        assertFalse(bed.gate.isHeld(SUBJECT))
      }

  @Test
  fun `an erase that finds the account held without the intent refuses with a message and changes nothing`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(retainedOf(recordA(), recordB()), drive)
        seedAccountA(bed)
        bed.gate.hold(SUBJECT)
        val recordsBefore = bed.records
        val filesBefore = bed.guestlessIds()

        val outcome = bed.erase()

        assertEquals(ErasureOutcome.Refused(ErasureRefusal.LocalStorage), outcome)
        assertEquals(
            ErasureEffect.Refused(ErasureMessage.CouldNotStart),
            outcome?.effect(),
        )
        assertTrue(bed.gate.isHeld(SUBJECT), "the erase released a hold that was not its own")
        assertEquals(recordsBefore, bed.records)
        assertNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
        assertEquals(filesBefore, bed.guestlessIds())
        assertTrue(drive.audit.none { it is DriveEvent.Deleted })
        assertEquals(A_DATASET, bed.fixture.openDataset())
      }

  // ---- partial failure ---------------------------------------------------------------------

  @Test
  fun `a failed delete keeps the marker, releases the gate and finishes on the next run`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(retainedOf(recordA(former = A_FORMER), recordB()), drive)
        seedAccountA(bed)
        seedAccountB(bed)
        val bFiles = bed.accountBSnapshot()
        drive.onCall(DriveOp.Delete, 2) {
          drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }

        val first = bed.erase()

        assertEquals(ErasureOutcome.Incomplete(DriveErasureReason.PermissionDenied), first)
        assertEquals(true, bed.recordOf(ACCOUNT_A)?.googleErasePending != null)
        assertFalse(bed.gate.isHeld(SUBJECT), "an incomplete erasure never holds the gate")
        assertEquals(1, bed.telemetry.events.count { it.key == SyncEventKey.ERASE_INCOMPLETE })
        assertEquals(Dataset.Guest, bed.fixture.openDataset())
        assertTrue(bed.files.exists(A_DATASET))
        assertEquals(
            DataOutcome.Success(AccountLink.Google(ACCOUNT_A)),
            bed.fixture.links.state.value,
        )
        assertIs<TransitionState.Idle>(bed.transitions.state.value)
        assertErasePending(bed.fixture.controller.open(A_DATASET))
        assertIs<DataOutcome.Success<*>>(bed.fixture.controller.open(B_DATASET))

        assertEquals(ErasureOutcome.Erased, bed.erase())

        assertTrue(drive.dataFileIds.isEmpty())
        assertNull(bed.recordOf(ACCOUNT_A))
        assertEquals(bFiles, bed.accountBSnapshot())
        assertEquals(bed.records, listOf(recordB()))
        assertEquals(1, bed.telemetry.events.count { it.key == SyncEventKey.ERASE_INCOMPLETE })
        assertFalse(bed.gate.isHeld(SUBJECT))
      }

  // ---- the gate's scope --------------------------------------------------------------------

  @Test
  fun `a failing marker write is a refusal that changes nothing, and the next tap completes`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(retainedOf(recordA()), drive)
        bed.seed(A_DATASET, A_ROW)
        bed.retained.failMarks = true

        assertEquals(ErasureOutcome.Refused(ErasureRefusal.LocalStorage), bed.erase())

        assertEquals(true, bed.retained.gateHeldAtMark)
        assertFalse(bed.gate.isHeld(SUBJECT))
        assertIs<TransitionState.Idle>(bed.transitions.state.value)
        assertEquals(A_DATASET, bed.fixture.openDataset())
        assertEquals(false, bed.recordOf(ACCOUNT_A)?.googleErasePending != null)
        assertEquals(
            DataOutcome.Success(AccountLink.Google(ACCOUNT_A)),
            bed.fixture.links.state.value,
        )
        assertEquals(4, drive.files.size)
        assertTrue(bed.reached.isEmpty())

        bed.retained.failMarks = false

        assertEquals(ErasureOutcome.Erased, bed.erase())
        assertTrue(drive.dataFileIds.isEmpty())
        assertNull(bed.recordOf(ACCOUNT_A))
        assertFalse(bed.gate.isHeld(SUBJECT))
      }

  @Test
  fun `a failure after the plan is persisted shows no failure screen and running it again resumes`() =
      runTest {
        val drive = newFakeDrive().also { it.seedAccountFiles() }
        val bed = bed(retainedOf(recordA()), drive)
        bed.seed(A_DATASET, A_ROW)
        var thrown = false
        bed.atCheckpoint = {
          if (it == ErasureSteps.checkpoint(ErasureSteps.Persisted) && !thrown) {
            thrown = true
            throw IOException("after the plan")
          }
        }

        assertNull(bed.erase())

        assertIs<TransitionState.Idle>(
            bed.transitions.state.value,
            "the erase has no failure screen",
        )
        assertNotNull(bed.recordOf(ACCOUNT_A)?.googleErasePending)
        // The plan is persisted but the session is still open: only the gate stops its coordinator.
        assertTrue(bed.gate.isHeld(SUBJECT))
        assertEquals(4, drive.files.size)

        assertEquals(ErasureOutcome.Erased, bed.erase())

        assertTrue(drive.dataFileIds.isEmpty())
        assertEquals(1, drive.createdMarkerIds.size)
        assertNull(bed.recordOf(ACCOUNT_A))
        assertFalse(bed.gate.isHeld(SUBJECT))
      }

  @Test
  fun `a cancellation before the marker releases the gate and marks nothing`() = runTest {
    val bed = bed(retainedOf(recordA()))
    bed.retained.beforeMark = { awaitCancellation() }

    val running = bed.erasure.erase()
    bed.settleUntil("the marker was asked for") { bed.retained.markCalls == 1 }
    assertTrue(bed.gate.isHeld(SUBJECT))
    running.cancel()
    runCurrent()

    assertFalse(bed.gate.isHeld(SUBJECT))
    assertEquals(false, bed.recordOf(ACCOUNT_A)?.googleErasePending != null)
    assertEquals(A_DATASET, bed.fixture.openDataset())
    assertIs<TransitionState.Idle>(bed.transitions.state.value)
  }

  // ---- resuming ----------------------------------------------------------------------------

  @Test
  fun `a resume whose dataset file is already gone completes`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed =
        bed(
            retainedOf(recordA(marked = ERASURE_PLAN_A), recordB()),
            drive,
            start = false,
            files = false,
        )
    seedAccountB(bed)
    bed.start()
    assertEquals(StartupSelection.ErasePending(A_DATASET), bed.selection)
    val bFiles = bed.accountBSnapshot()

    assertEquals(ErasureOutcome.Erased, bed.erase())

    assertTrue(drive.dataFileIds.isEmpty())
    assertNull(bed.recordOf(ACCOUNT_A))
    assertEquals(bFiles, bed.accountBSnapshot())
    assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
  }

  @Test
  fun `with the record cleared only the owed sign-out remains`() = runTest {
    val bed = bed(RetainedState.Empty)
    bed.fixture.retained.signOutOwed = SUBJECT

    assertEquals(ErasureOutcome.Erased, bed.erase())

    assertNull(bed.fixture.retained.signOutOwed)
    assertEquals(1, bed.fixture.links.signOutCalls)
    assertEquals(DataOutcome.Success(AccountLink.Undecided), bed.fixture.links.state.value)
  }

  @Test
  fun `a sign-out owed to another account is refused and nobody is signed out`() = runTest {
    val bed = bed(RetainedState.Empty)
    bed.fixture.retained.signOutOwed = ACCOUNT_B.subject

    assertEquals(ErasureOutcome.Refused(ErasureRefusal.NoRetained), bed.erase())

    assertEquals(0, bed.fixture.links.signOutCalls)
    assertEquals(DataOutcome.Success(TEST_GOOGLE_LINK), bed.fixture.links.state.value)
  }

  @Test
  fun `a failing sign-out leaves the owed flag for the next start`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(retainedOf(recordA()), drive)
    bed.fixture.links.signOutResult = { DataOutcome.Failure(DataError.Local(IOException("link"))) }

    assertEquals(ErasureOutcome.Erased, bed.erase())

    assertEquals(SUBJECT, bed.fixture.retained.signOutOwed)
    assertEquals(ALL_STEPS.dropLast(1), bed.reached)
    assertNull(bed.recordOf(ACCOUNT_A))
  }

  // ---- the flagged guest copy --------------------------------------------------------------

  @Test
  fun `a moved guest copy goes at its own step before Drive is written, readable or not`() =
      runTest {
        listOf(false, true).forEach { corrupt ->
          val tag = if (corrupt) "unreadable" else "readable"
          val drive = newFakeDrive()
          val bed = bed(retainedOf(recordA(claim = GuestClaim.Moved)), drive, start = false)
          bed.seed(A_DATASET, A_ROW)
          bed.seed(Dataset.Guest, GUEST_ROW)
          if (corrupt) bed.files.databaseFile(Dataset.Guest).writeBytes(ByteArray(4096) { 7 })
          bed.start()
          var epochBefore: Long? = null
          var epochAtStep: Long? = null
          var claimAtStep: GuestClaim? = null
          var guestRowsAtStep: List<Any>? = null
          var driveEventsAtStep = -1
          bed.atCheckpoint = {
            if (it == ErasureSteps.checkpoint(ErasureSteps.SessionClosed)) epochBefore = bed.epoch
            if (it == ErasureSteps.checkpoint(ErasureSteps.GuestCopyErased)) {
              epochAtStep = bed.epoch
              claimAtStep = bed.recordOf(ACCOUNT_A)?.guestClaim
              guestRowsAtStep = bed.rowsOf(Dataset.Guest)
              driveEventsAtStep = drive.audit.size
            }
          }

          assertEquals(ErasureOutcome.Erased, bed.erase(), tag)

          assertNotEquals(epochBefore, epochAtStep, "$tag: the guest was not a new epoch")
          assertEquals(GuestClaim.None, claimAtStep, "$tag: the claim outlived the copy")
          assertEquals(emptyList(), guestRowsAtStep, "$tag: the copy was still there at its step")
          assertEquals(0, driveEventsAtStep, "$tag: Drive was written before the copy went")
          assertEquals(Dataset.Guest, bed.fixture.openDataset(), tag)
          assertEquals(epochAtStep, bed.epoch, tag)
          assertEquals(emptyList(), bed.rowsOf(Dataset.Guest), tag)
          assertNull(bed.recordOf(ACCOUNT_A), tag)
          bed.close()
          beds -= bed
          directory.listFiles()?.forEach { it.deleteRecursively() }
        }
      }

  @Test
  fun `without a claim the guest file and session are untouched`() = runTest {
    val bed = bed(retainedOf(recordA(claim = GuestClaim.None)), newFakeDrive(), start = false)
    bed.seed(A_DATASET, A_ROW)
    bed.seed(Dataset.Guest, GUEST_ROW)
    bed.start()
    var epochAtClose: Long? = null
    var bytesAtClose: List<Byte>? = null
    bed.atCheckpoint = {
      if (it == ErasureSteps.checkpoint(ErasureSteps.SessionClosed)) {
        epochAtClose = bed.epoch
        bytesAtClose = bed.files.databaseFile(Dataset.Guest).readBytes().toList()
      }
    }

    assertEquals(ErasureOutcome.Erased, bed.erase())

    assertEquals(epochAtClose, bed.epoch, "the guest session was reopened")
    assertEquals(bytesAtClose, bed.files.databaseFile(Dataset.Guest).readBytes().toList())
    assertEquals(listOf(GUEST_ROW), bed.rowsOf(Dataset.Guest))
  }

  @Test
  fun `a claim held by another account leaves the guest and that record untouched`() = runTest {
    val bed =
        bed(retainedOf(recordA(), recordB(claim = GuestClaim.Moved)), newFakeDrive(), start = false)
    bed.seed(A_DATASET, A_ROW)
    bed.seed(B_DATASET, B_ROW)
    bed.seed(Dataset.Guest, GUEST_ROW)
    bed.start()

    assertEquals(ErasureOutcome.Erased, bed.erase())

    assertEquals(listOf(GUEST_ROW), bed.rowsOf(Dataset.Guest))
    assertEquals(recordB(claim = GuestClaim.Moved), bed.recordOf(ACCOUNT_B))
  }

  // ---- privacy -----------------------------------------------------------------------------

  @Test
  fun `no report, outcome or preflight carries an identifier`() = runTest {
    val drive = newFakeDrive().also { it.seedAccountFiles() }
    val bed = bed(retainedOf(recordA(former = A_FORMER)), drive)
    bed.seed(A_DATASET, A_ROW)
    val preflight = bed.erasure.preflight()
    drive.onCall(DriveOp.Delete, 2) {
      drive.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
    }

    val outcome = bed.erase()

    val shown =
        listOf(
                preflight.toString(),
                outcome.toString(),
                ErasureOutcome.Refused(ErasureRefusal.DriveUnavailable(GoogleAccessError.Network))
                    .toString(),
                bed.telemetry.text(),
            )
            .joinToString("\n")
    listOf(
            ACCOUNT_A.subject,
            ACCOUNT_A.email,
            A_DATASET.id.value,
            "base-1",
            "change-1",
            "seed",
        )
        .forEach { assertFalse(it in shown, "$it appears in: $shown") }
    assertTrue(bed.telemetry.events.isNotEmpty())
    assertEquals(setOf(SyncEventKey.ERASE_INCOMPLETE), bed.telemetry.events.map { it.key }.toSet())
  }

  private fun assertErasePending(outcome: DataOutcome<*>) {
    val failure = assertIs<DataOutcome.Failure>(outcome)
    assertIs<DataError.ErasePendingException>(failure.error)
  }
}
