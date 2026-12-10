package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.ErasureRefusal
import com.kurobello.tallybook.core.data.dataset.GoogleAccountErasure
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.data.sync.isMarker
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.awaitCancellation

/**
 * What an erasure that is held, interrupted by a failure, or refused does to the account's still
 * running backup: nothing may upload for the account once the person confirmed, and nothing that
 * fails before the marker may stop the backup from working.
 */
class ErasureInterruptionTest {
  private val a = SIM_ACCOUNT_A
  private val b = SIM_ACCOUNT_B

  @Test
  fun `background, foreground and connectivity between the marker and the close publish nothing`() =
      runPhone(seed = 2) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        repeat(DIRTY_ROWS) { d.insertMovimiento(2_000L + it, it + 1) }
        val dirty = d.liveMovimientos().keys
        assertTrue(d.stateStore().outboxSize() > 0, "the rows were published already")
        val held = d.suspendAt(ErasureSteps.checkpoint(ErasureSteps.Persisted), 1)
        var auditAtStart = -1
        val outcomes = mutableListOf<ErasureOutcome?>()
        val run = launch {
          outcomes += d.erase(afterReauthentication = { auditAtStart = driveA.audit.size })
        }

        d.advanceUntilHeld(held)
        assertTrue(d.koin.get<ErasureGate>().isHeld(a.subject))
        assertTrue(d.isGoogleOpen)
        d.background()
        d.foreground()
        d.koin.get<AppForeground>().set(false)
        d.koin.get<AppForeground>().set(true)
        d.setNetwork(false)
        d.setNetwork(true)
        d.advance(10.minutes)

        assertTrue(driveA.createdSince(auditAtStart).isEmpty(), "a create while the gate held")
        assertEquals(dirty, d.liveMovimientos().keys, "the dirty rows left the phone")
        assertTrue(d.stateStore().outboxSize() > 0, "the dirty rows were taken from the outbox")
        held.release()
        advanceUntil("the erasure ends") { outcomes.isNotEmpty() }
        run.join()

        assertEquals(listOf<ErasureOutcome?>(ErasureOutcome.Erased), outcomes)
        assertTrue(
            driveA.createdSince(auditAtStart).all { it.isMarker },
            "a create after the release other than the erase marker",
        )
        assertEquals(0, driveB.audit.size)
        driveA.assertDriveHoldsOnlyMarkers(plannedIds(record))
        checkNoFailures()
      }

  @Test
  fun `a create that was in flight when the session closed is deleted by its staged ID`() =
      runPhone(seed = 3) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        val held = d.view.holdNextCreate()
        d.insertMovimiento(7_000L, 4)
        advanceUntil("a create is on the wire") { held.isSent }
        val staged = assertNotNull(d.stateStore().current()?.staged?.fileId)
        assertFalse(driveA.hasFile(staged), "the create had already landed")
        // Once it lands, listings keep hiding it for the next two lists of the erasure.
        d.view.createLag = 2
        d.view.onCall(DriveOp.Delete, 1) { held.release() }
        val auditAtStart = driveA.audit.size

        val outcome = d.erase()

        assertEquals(ErasureOutcome.Erased, outcome)
        val history = driveA.audit.drop(auditAtStart)
        val landed = history.indexOfFirst { it is DriveEvent.Created && it.id == staged }
        val deleted = history.indexOfFirst { it is DriveEvent.Deleted && it.id == staged }
        assertTrue(landed >= 0, "the held create never landed")
        assertTrue(deleted > landed, "the staged file was not deleted after it landed: $history")
        driveA.assertDriveHoldsOnlyMarkers(plannedIds(record))
        assertEquals(0, driveB.audit.size)
        checkNoFailures()
      }

  @Test
  fun `a failed delete leaves the erasure pending, uploads nothing and a retry finishes it`() =
      listOf(
              FailedDelete("a server error beyond the backoff", DriveErasureReason.Unknown) { d ->
                repeat(BACKOFF_ATTEMPTS) {
                  d.view.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.Transient))
                }
              },
              FailedDelete("the phone going offline", DriveErasureReason.Offline) { d ->
                d.setNetwork(false)
              },
              FailedDelete("a permission error", DriveErasureReason.PermissionDenied) { d ->
                d.view.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
              },
          )
          .forEach { case -> runPhone(seed = 4) { failDeleteThenRetry(case) } }

  private class FailedDelete(
      val name: String,
      val reason: DriveErasureReason,
      val fail: (SimDevice) -> Unit,
  )

  private suspend fun SimPhone.failDeleteThenRetry(case: FailedDelete) {
    device.autoResume = false
    openAccount(a, guestRows = 2)
    val d = device
    d.accessCheck = AccessCheck.CreatesAndDeletes
    seedDriveFile(a, "leftover-1", SyncFileKind.Change)
    seedDriveFile(a, "leftover-2", SyncFileKind.Change)
    val record = checkNotNull(d.retainedRecord(a))
    val auditBefore = driveA.audit.size

    val first =
        d.erase(afterReauthentication = { d.view.onCall(DriveOp.Delete, 2) { case.fail(d) } })

    assertEquals(ErasureOutcome.Incomplete(case.reason), first, case.name)
    assertNotNull(records().recordOf(a.subject)?.googleErasePending, case.name)
    d.assertGateReleased(a.subject)
    assertFalse(d.isGoogleOpen, case.name)
    assertEquals(AccountLink.Google(a), d.linkNow(), case.name)

    d.restart()
    d.assertErasePending(record)
    val callsAtRestart = d.view.calls.size
    d.foreground()
    d.background()
    d.advance(10.minutes)
    if (case.reason == DriveErasureReason.Offline) {
      assertEquals(callsAtRestart, d.view.calls.size, "${case.name}: a request with no network")
      d.setNetwork(true)
    }
    d.assertErasePending(record)

    // The erase goes on by itself once the app is up and the network is back.
    d.startResumer()
    d.advance(10.minutes)

    val created = driveA.createdSince(auditBefore).filterNot { it.isMarker }
    assertTrue(created.isNotEmpty(), "the reauthentication wrote no access-check file")
    assertTrue(
        created.all { it.tallybookKind == ACCESS_CHECK && !it.isSyncFile },
        "${case.name}: the only create allowed is the access check: ${created.map { it.id }}",
    )
    assertErased(a, record)
    checkNoFailures()
  }

  @Test
  fun `a refused marker write keeps the linked session publishing and the next tap completes`() =
      runPhone(seed = 9) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        val filesBefore = driveA.files.keys
        d.faults.failMarkWrites = true

        assertEquals(ErasureOutcome.Refused(ErasureRefusal.LocalStorage), d.erase())

        d.assertGateReleased(a.subject)
        assertTrue(d.isGoogleOpen, "the refusal closed the linked session")
        assertEquals(false, records().recordOf(a.subject)?.googleErasePending != null)
        assertEquals(AccountLink.Google(a), d.linkNow())
        assertEquals(filesBefore, driveA.files.keys)
        val auditBefore = driveA.audit.size
        d.insertMovimiento(5_500L, 6)
        d.advance(10.minutes)
        d.backUpNow()
        assertTrue(
            driveA.syncFilesCreatedSince(auditBefore).isNotEmpty(),
            "the linked session stopped publishing after the refusal",
        )

        d.faults.failMarkWrites = false

        assertEquals(ErasureOutcome.Erased, d.erase())
        assertErased(a, record)
        checkNoFailures()
      }

  /**
   * The marker's own write changes the retained store, which makes the shell reselect: its switch
   * closes the owner's session and replaces the erasure's retry state with the pending one before
   * anyone can tap it (a stale retry does nothing). The way on is the app's own resumer.
   */
  @Test
  fun `a failure after the marker leaves the erasure pending and the resumer finishes it`() =
      runPhone(seed = 10) {
        device.autoResume = false
        openAccount(a, guestRows = 2)
        val d = device
        d.accessCheck = AccessCheck.CreatesAndDeletes
        d.insertMovimiento(5_500L, 6)
        val record = checkNotNull(d.retainedRecord(a))
        val filesBefore = driveA.files.keys
        val auditBefore = driveA.audit.size
        d.failAt(ErasureSteps.checkpoint(ErasureSteps.Persisted))

        assertNull(d.erase())

        assertEquals(true, records().recordOf(a.subject)?.googleErasePending != null)
        d.advance(10.minutes)
        d.assertErasePending(record)
        d.foreground()
        d.background()
        d.advance(10.minutes)
        assertTrue(driveA.syncFilesCreatedSince(auditBefore).isEmpty(), "a sync file")
        assertEquals(filesBefore, driveA.files.keys, "the failed run changed Drive")

        d.startResumer()
        d.advance(10.minutes)

        assertTrue(driveA.syncFilesCreatedSince(auditBefore).isEmpty(), "a sync file")
        d.assertGateReleased(a.subject)
        assertErased(a, record)
        checkNoFailures()
      }

  @Test
  fun `a cancellation before the marker leaves the gate open and the backup working`() =
      runPhone(seed = 11) {
        openAccount(a, guestRows = 2)
        val d = device
        var asked = false
        d.faults.beforeMarkWrite = {
          asked = true
          awaitCancellation()
        }

        val running = d.koin.get<GoogleAccountErasure>().erase()
        advanceUntil("the marker is asked for") { asked }
        assertTrue(d.koin.get<ErasureGate>().isHeld(a.subject))
        running.cancel()
        d.advance(1.seconds)

        d.assertGateReleased(a.subject)
        assertEquals(false, records().recordOf(a.subject)?.googleErasePending != null)
        assertTrue(d.isGoogleOpen)
        val auditBefore = driveA.audit.size
        d.insertMovimiento(5_500L, 6)
        d.advance(10.minutes)
        d.backUpNow()
        assertTrue(driveA.syncFilesCreatedSince(auditBefore).isNotEmpty(), "the backup stopped")
        checkNoFailures()
      }

  /**
   * The resumer starts only once A is no longer linked: while A is linked it would finish A's erase
   * by itself, and what is under test is a pending A that nobody is signed in as.
   */
  @Test
  fun `an incomplete erasure leaves the process able to create another account's dataset`() =
      runPhone(seed = 12) {
        device.autoResume = false
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        val folderA = driveA.files(excludingMarkers = true).keys
        d.view.onCall(DriveOp.Delete, 1) {
          d.view.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }

        assertEquals(
            ErasureOutcome.Incomplete(DriveErasureReason.PermissionDenied),
            d.erase(),
        )
        d.assertGateReleased(a.subject)
        d.signOut()
        d.startResumer()
        val callsA = driveA.calls.size

        d.associate(moves = false, account = b)
        d.insertMovimiento(3_000L, 3)
        backUpUntilIdle()

        assertTrue(d.isGoogleOpen)
        assertEquals(b.subject, (d.session.dataset as Dataset.Google).subject)
        assertTrue(driveB.files.isNotEmpty(), "the new account's dataset never reached its Drive")
        assertEquals(true, records().recordOf(a.subject)?.googleErasePending != null)
        assertEquals(callsA, driveA.calls.size, "the pending account's Drive was called")
        assertEquals(folderA, driveA.files(excludingMarkers = true).keys)
        assertTrue(files.exists(record.dataset), "the pending account's dataset was touched")
        checkNoFailures()
      }

  @Test
  fun `an incomplete erasure leaves the same process able to open B's dataset`() =
      runPhone(seed = 13) {
        device.autoResume = false
        openAccount(a, guestRows = 2)
        val d = device
        d.signOut()
        openAccount(b)
        val bDataset = checkNotNull(d.retainedDataset(b))
        d.signOut()
        d.linkAccount(a)
        d.settleUntil("A opens") { d.isGoogleOpen }
        d.view.onCall(DriveOp.Delete, 1) {
          d.view.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }
        assertEquals(
            ErasureOutcome.Incomplete(DriveErasureReason.PermissionDenied),
            d.erase(),
        )
        d.assertGateReleased(a.subject)
        val auditA = driveA.audit.size

        d.signOut()
        d.startResumer()
        val callsA = driveA.calls.size
        d.linkAccount(b)
        d.settleUntil("B opens") { d.isGoogleOpen }
        d.insertMovimiento(3_000L, 3)
        val auditB = driveB.audit.size
        backUpUntilIdle()

        assertEquals(bDataset, d.session.dataset)
        assertTrue(driveB.syncFilesCreatedSince(auditB).isNotEmpty(), "B did not publish")
        assertEquals(auditA, driveA.audit.size)
        assertEquals(callsA, driveA.calls.size, "the pending account's Drive was called")
        assertEquals(true, records().recordOf(a.subject)?.googleErasePending != null)
        checkNoFailures()
      }

  @Test
  fun `an incomplete first run resumes once by itself and a failed resume does not loop`() =
      runPhone(seed = 14) {
        openAccount(a, guestRows = 2)
        val d = device
        d.view.onCall(DriveOp.Delete, 1) {
          d.view.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }
        assertEquals(
            ErasureOutcome.Incomplete(DriveErasureReason.PermissionDenied),
            d.erase(),
        )
        val callsFirstRun = driveA.calls.size
        d.view.failNext(DriveOp.List, DriveFault.Fail(GoogleApiError.PermissionDenied))

        d.advance(10.minutes)

        assertEquals(
            listOf("list"),
            driveA.calls.drop(callsFirstRun),
            "the resume is one refused listing through A's own token",
        )
        val callsAfterResume = driveA.calls.size
        assertNotNull(records().recordOf(a.subject)?.googleErasePending)
        d.assertGateReleased(a.subject)
        d.advance(60.minutes)
        assertEquals(callsAfterResume, driveA.calls.size, "a failed resume ran again by itself")

        d.signOut()
        d.associate(moves = false, account = b)
        d.insertMovimiento(3_000L, 3)
        backUpUntilIdle()
        d.advance(10.minutes)

        assertEquals(callsAfterResume, driveA.calls.size, "the pending account's Drive was called")
        assertNotNull(records().recordOf(a.subject)?.googleErasePending)
        assertTrue(driveB.files.isNotEmpty(), "the new account's dataset never reached its Drive")
        checkNoFailures()
      }

  private companion object {
    const val DIRTY_ROWS = 4
    const val BACKOFF_ATTEMPTS = 4
    const val ACCESS_CHECK = "access-check"
  }
}
