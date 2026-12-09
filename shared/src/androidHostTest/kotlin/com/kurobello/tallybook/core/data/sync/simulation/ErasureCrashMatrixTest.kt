package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.sync.dataFileIds
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The Google erasure killed at every step, as a real process death (the files are copied at the
 * instant, the process is torn down and the next one boots over the copy), on the production graph
 * over files and a fake Drive. Whatever the kill, the account never uploads again, nothing of
 * another account is touched, and running the erasure again finishes it.
 */
class ErasureCrashMatrixTest {
  private val a = SIM_ACCOUNT_A

  @Test
  fun `a kill at each step before the local clear leaves the erasure pending and it finishes`() =
      PENDING_STEPS.forEach { step ->
        runPhone(seed = step.toLong()) { killAndResume(ErasureKill.AtStep(step)) }
      }

  @Test
  fun `a kill before each Drive delete leaves the erasure pending and it finishes`() =
      (1..SEEDED_FILES).forEach { nth ->
        runPhone(seed = 100L + nth) { killAndResume(ErasureKill.BeforeDriveDelete(nth)) }
      }

  /**
   * A phone linked to A with a base on Drive, two files of an older dataset beside it, an
   * unpublished row, a protected copy and the guest copy of the moved rows on the phone (its claim
   * is `Moved`: the first cycle was held before it could verify), killed at [kill].
   */
  private suspend fun SimPhone.killAndResume(kill: ErasureKill) {
    openAccountWithClaimedGuest(a)
    val d = device
    d.accessCheck = AccessCheck.CreatesAndDeletes
    seedDriveFile(a, "leftover-base", SyncFileKind.Base)
    seedDriveFile(a, "leftover-change", SyncFileKind.Change)
    d.insertMovimiento(9_000L, 5)
    val record = checkNotNull(d.retainedRecord(a))
    assertEquals(GuestClaim.Moved, record.guestClaim)
    files.saveCopy(record.dataset)
    val guestRows = d.guestMovimientosOnDisk()
    assertEquals(GUEST_ROWS, guestRows.size)
    assertEquals(SEEDED_FILES, driveA.files.size, "the drive holds ${driveA.files.keys}")
    val auditBefore = driveA.audit.size
    val driveBBefore = driveB.audit.size

    val killed = d.erase(afterReauthentication = { kill.arm(d) })

    assertNull(killed, "$kill: the erasure was not interrupted")
    assertEquals(2, d.boots, "$kill: the process did not restart exactly once")
    d.assertErasePending(record)
    // The moved copy is account data: the erase deletes it before Drive, and a restart that
    // follows an earlier kill deletes it in recovery, so no restart ever opens it as a guest.
    assertEquals(
        emptySet(),
        d.openGuestMovimientos(),
        "$kill: the guest copy of the moved rows",
    )
    val callsAtRestart = d.view.calls.size
    d.foreground()
    d.background()
    d.setNetwork(false)
    d.setNetwork(true)
    d.advance(10.minutes)
    assertEquals(callsAtRestart, d.view.calls.size, "$kill: a pending erasure called Drive")
    assertTrue(driveA.syncFilesCreatedSince(auditBefore).isEmpty(), "$kill: a sync file")

    val resumed = d.erase()

    assertEquals(ErasureOutcome.Erased, resumed, "$kill: the resumed erasure")
    d.advance(10.minutes)
    assertTrue(driveA.syncFilesCreatedSince(auditBefore).isEmpty(), "$kill: a sync file")
    assertEquals(driveBBefore, driveB.audit.size, "$kill: another account's Drive was touched")
    assertErased(a, record)
    assertEquals(emptySet(), d.openGuestMovimientos(), "$kill: the flagged guest copy is left")
    checkNoFailures()
  }

  @Test
  fun `a kill in the last window restarts on the welcome screen and nothing more happens`() =
      listOf(ErasureSteps.RecordCleared, ErasureSteps.SignedOut).forEach { step ->
        runPhone(seed = 200L + step) { killInLastWindow(step, signOutFailsOnce = false) }
      }

  @Test
  fun `a restart whose sign-out fails keeps the flag and the next start finishes it`() =
      runPhone(seed = 300) { killInLastWindow(ErasureSteps.RecordCleared, signOutFailsOnce = true) }

  private suspend fun SimPhone.killInLastWindow(step: Int, signOutFailsOnce: Boolean) {
    openAccountWithClaimedGuest(a)
    val d = device
    d.accessCheck = AccessCheck.CreatesAndDeletes
    d.insertMovimiento(9_000L, 5)
    val record = checkNotNull(d.retainedRecord(a))
    val auditBefore = driveA.audit.size
    val kill = ErasureKill.AtStep(step)
    // RecordCleared dies before the erasure's own sign-out, so the one that fails is recovery's.
    if (signOutFailsOnce) d.faults.failSignOuts = 1

    assertNull(d.erase(afterReauthentication = { kill.arm(d) }), "$kill")
    val callsAtRestart = d.view.calls.size
    val issued = d.datasetIds.issued.size
    d.advance(10.minutes)

    if (signOutFailsOnce) {
      assertEquals(a.subject, d.signOutOwed(), "the failed sign-out must leave the flag")
      assertEquals(AccountLink.Google(a), d.linkNow())
      assertEquals(StartupSelection.OpenGuest(offerAssociation = false), d.selection())
      assertEquals(0, d.faults.failSignOuts)
      d.restart()
      d.advance(10.minutes)
    }
    d.assertWelcome()
    assertEquals(callsAtRestart, d.view.calls.size, "$kill: recovery called Drive")
    assertTrue(driveA.syncFilesCreatedSince(auditBefore).isEmpty(), "$kill: a sync file")
    assertEquals(issued, d.datasetIds.issued.size, "$kill: a dataset was created")
    assertErased(a, record)
    val settled = d.stateSummary()

    d.restart()
    d.advance(10.minutes)

    d.assertWelcome()
    assertEquals(settled, d.stateSummary(), "$kill: a second restart changed something")
    assertEquals(callsAtRestart, d.view.calls.size)
    checkNoFailures()
  }

  @Test
  fun `a sign-out that fails after the erasure leaves the flag and the next start finishes it`() =
      runPhone(seed = 301) {
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        d.faults.failSignOuts = 1

        assertEquals(ErasureOutcome.Erased, d.erase())

        assertEquals(a.subject, d.signOutOwed())
        assertEquals(AccountLink.Google(a), d.linkNow())
        assertEquals(
            StartupSelection.OpenGuest(offerAssociation = false),
            d.selection(),
            "a phone still linked to the erased account must be offered nothing",
        )
        assertFalse(d.isGoogleOpen)
        assertTrue(driveA.dataFileIds.isEmpty())

        d.restart()
        d.advance(10.minutes)

        d.assertWelcome()
        assertErased(a, record)
        checkNoFailures()
      }

  /**
   * Killed after the files went and before the clear, the record names a dataset whose file is
   * gone: the marker wins over the missing file, so the restart reports the pending erasure and
   * never opens an empty dataset in its place, and the resume finishes without an error.
   */
  @Test
  fun `a resume whose dataset file is already gone completes without an error`() =
      runPhone(seed = 400) {
        openAccount(a, guestRows = 2)
        val d = device
        d.accessCheck = AccessCheck.CreatesAndDeletes
        val record = checkNotNull(d.retainedRecord(a))
        val auditBefore = driveA.audit.size

        assertNull(
            d.erase(afterReauthentication = { ErasureKill.AtStep(ErasureSteps.LocalFiles).arm(d) })
        )

        assertFalse(files.exists(record.dataset), "the file was not gone at the kill")
        assertTrue(driveA.dataFileIds.isEmpty())
        d.assertErasePending(record)
        assertTrue(records().recordOf(a.subject)?.googleErasePending != null)
        assertTrue(files.idsOnDisk().none { it == record.dataset.id }, "an empty dataset appeared")

        assertEquals(ErasureOutcome.Erased, d.erase())

        assertTrue(driveA.syncFilesCreatedSince(auditBefore).isEmpty())
        assertErased(a, record)
        checkNoFailures()
      }

  private companion object {
    const val GUEST_ROWS = 2

    /** The real base plus the two files seeded beside it. */
    const val SEEDED_FILES = 3

    /** The steps before the local clear that the flow reaches; the guest copy has its own task. */
    val PENDING_STEPS =
        listOf(
            ErasureSteps.Persisted,
            ErasureSteps.SessionClosed,
            ErasureSteps.DriveMarker,
            ErasureSteps.FirstDelete,
            ErasureSteps.DriveClean,
            ErasureSteps.LocalFiles,
        )
  }
}
