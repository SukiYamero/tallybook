package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereNotice
import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereSink
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.first

private const val DEVICE = "Sim Tablet"

// The checkpoints the reaction reaches: its session closed, its files deleted, its record cleared
// and its sign-out done.
private val KILL_STEPS =
    listOf(
        ErasureSteps.SessionClosed,
        ErasureSteps.LocalFiles,
        ErasureSteps.RecordCleared,
        ErasureSteps.SignedOut,
    )

/**
 * The reaction to an erase made on another device, through the production graph over files: the
 * intent, the finisher run from startup and from the selection, the owed sign-out and the notice,
 * killed at every step. Nothing in these paths calls Drive.
 */
class ErasedElsewhereSimTest {
  private val a: GoogleAccount = SIM_ACCOUNT_A
  private val b: GoogleAccount = SIM_ACCOUNT_B

  @Test
  fun `the reaction erases the account without a Drive call and loses the unsent edit`() =
      runPhone(seed = 41) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        d.insertMovimiento(9_000L, 5)
        val gate = d.koin.get<ErasureGate>()
        val fromSeq = drive.audit.size
        val calls = drive.calls.size

        request(record.dataset)

        assertTrue(gate.isHeld(a.subject), "the gate must stop the coordinator at the request")
        d.advance(10.minutes)

        assertEquals(calls, drive.calls.size, "the reaction called Drive")
        assertTrue(drive.audit.drop(fromSeq).filterIsInstance<DriveEvent.Created>().isEmpty())
        assertReacted(record.dataset)
        assertFalse(gate.isHeld(a.subject))
        checkNoFailures()
      }

  @Test
  fun `a reaction killed at every step is finished by the restart with no Drive request`() =
      KILL_STEPS.forEach { step ->
        runPhone(seed = 50L + step) {
          openAccount(a, guestRows = 2)
          val d = device
          val record = checkNotNull(d.retainedRecord(a))
          val point = ErasureSteps.checkpoint(step)
          val held = d.suspendAt(point, 1)
          d.arm(KillPlan(point, 1))
          val calls = drive.calls.size

          request(record.dataset)
          d.advanceUntilHeld(held)
          assertEquals(calls, drive.calls.size)
          held.release()
          d.advance(10.minutes)

          assertEquals(listOf<SyncCheckpoint>(point), d.kills, "step $step")
          assertEquals(2, d.boots, "step $step")
          assertEquals(calls, drive.calls.size, "step $step: recovery called Drive")
          assertReacted(record.dataset)
          checkNoFailures()
        }
      }

  @Test
  fun `a kill after the intent and before the session closes is finished at the next start`() =
      runPhone(seed = 60) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        val calls = drive.calls.size
        d.koin.get<AppForeground>().set(false)

        request(record.dataset)
        d.advance(1.minutes)

        assertTrue(d.isGoogleOpen, "a close started in the background")
        assertTrue(files.exists(record.dataset))
        assertEquals(DEVICE, d.retainedRecord(a)?.erasedElsewhere?.device)
        d.restart()
        d.advance(10.minutes)

        assertEquals(calls, drive.calls.size, "recovery called Drive")
        assertReacted(record.dataset)
        checkNoFailures()
      }

  @Test
  fun `the notice survives every restart and only acknowledging clears it`() =
      runPhone(seed = 61) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        request(record.dataset)
        d.advance(10.minutes)
        assertReacted(record.dataset)

        d.restart()
        d.advance(10.minutes)
        d.restart()

        assertEquals(ErasedElsewhereNotice(DEVICE), notice())
        assertEquals(
            DataOutcome.Success(Unit),
            d.koin.get<RetainedDatasetRepository>().acknowledgeErasedElsewhere(),
        )
        d.restart()
        assertNull(notice())
        d.assertWelcome()
        checkNoFailures()
      }

  @Test
  fun `a moved guest copy goes with the account and the guest opens fresh`() =
      runPhone(seed = 62) {
        openAccount(a, guestRows = 2)
        val d = device
        d.signOut()
        repeat(2) { d.insertMovimiento(500L + it, it + 1) }
        val repository = d.koin.get<RetainedDatasetRepository>()
        assertIs<DataOutcome.Success<*>>(repository.markGuestPendingErase(a.subject))
        d.linkAccount(a)
        d.settleUntil("the dataset of A opens") { d.isGoogleOpen }
        val record = checkNotNull(d.retainedRecord(a))
        val calls = drive.calls.size

        request(record.dataset)
        d.advance(10.minutes)

        assertEquals(calls, drive.calls.size)
        assertNull(records().claimed)
        assertEquals(emptySet(), d.openGuestMovimientos())
        assertReacted(record.dataset)
        checkNoFailures()
      }

  @Test
  fun `the guest and B are untouched when A reacts`() =
      runPhone(seed = 63) {
        openAccount(a, guestRows = 2)
        val d = device
        d.signOut()
        openAccount(b)
        d.insertMovimiento(3_000L, 3)
        backUpUntilIdle()
        val bRecord = checkNotNull(d.retainedRecord(b))
        d.signOut()
        repeat(2) { d.insertMovimiento(500L + it, it + 1) }
        val guestRows = d.openGuestMovimientos()
        val bFiles = files.snapshot(b.subject, listOf(bRecord.dataset))
        val bDrive = driveB.files.mapValues { it.value.toList() }
        val aRecord = checkNotNull(d.retainedRecord(a))
        d.linkAccount(a)
        d.settleUntil("the dataset of A opens") { d.isGoogleOpen }

        request(aRecord.dataset)
        d.advance(10.minutes)

        assertEquals(guestRows, d.openGuestMovimientos())
        assertEquals(bRecord, records().recordOf(b.subject))
        assertSameFiles(bFiles, files.snapshot(b.subject, listOf(bRecord.dataset)), "a file of B")
        assertEquals(bDrive, driveB.files.mapValues { it.value.toList() })
        assertNull(records().recordOf(a.subject))
        assertEquals(GuestClaim.None, records().recordOf(b.subject)?.guestClaim)
        val auditB = driveB.audit.size
        d.signIn(b)
        assertEquals(bRecord.dataset, d.session.dataset)
        d.insertMovimiento(4_000L, 4)
        backUpUntilIdle()
        assertTrue(driveB.syncFilesCreatedSince(auditB).isNotEmpty(), "B could not back up")
        checkNoFailures()
      }

  @Test
  fun `a failed finish keeps the intent and the next start retries it`() =
      runPhone(seed = 64) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        d.failAt(ErasureSteps.checkpoint(ErasureSteps.LocalFiles))

        request(record.dataset)
        d.advance(10.minutes)

        assertEquals(DEVICE, d.retainedRecord(a)?.erasedElsewhere?.device)
        assertFalse(d.isGoogleOpen)
        assertNotNull(d.retainedRecord(a))
        d.restart()
        d.advance(10.minutes)

        assertReacted(record.dataset)
      }

  private fun SimPhone.request(dataset: Dataset.Google) =
      device.koin.get<ErasedElsewhereSink>().requested(dataset, setOf(dataset.id), DEVICE)

  private suspend fun SimPhone.notice(): ErasedElsewhereNotice? =
      (device.koin.get<RetainedDatasetRepository>().erasedElsewhereNotice.first()
              as DataOutcome.Success)
          .data

  /** Nothing of A remains, the phone is on the welcome screen and the notice is waiting. */
  private suspend fun SimPhone.assertReacted(dataset: Dataset.Google) {
    assertFalse(files.exists(dataset), "the dataset file is left")
    assertTrue(files.copiesOf(a.subject).isEmpty(), "a protected copy is left")
    assertNull(records().recordOf(a.subject))
    assertEquals(ErasedElsewhereNotice(DEVICE), notice())
    device.assertWelcome()
  }

  private suspend fun SimDevice.signIn(account: GoogleAccount) {
    linkAccount(account)
    settleUntil("the dataset of ${account.email} opens") { isGoogleOpen }
  }
}
