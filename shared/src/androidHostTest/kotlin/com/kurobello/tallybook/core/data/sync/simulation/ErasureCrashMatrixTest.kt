package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.sync.createdMarkerIds
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The Google erasure killed at every checkpoint and at every Drive delete, as a real process death
 * (the files are copied at the instant, the process is torn down and the next one boots over the
 * copy), on the production graph over files and a fake Drive. Whatever the kill, the account never
 * uploads again, nothing of another account is touched, the erase finishes by itself with the one
 * marker it wrote first, and it never asks the person to authenticate again.
 */
class ErasureCrashMatrixTest {
  private val a = SIM_ACCOUNT_A

  @Test
  fun `a kill at each checkpoint leaves the erasure pending until the resumer finishes it`() =
      PENDING_STEPS.forEach { step ->
        runPhone(seed = step.toLong()) {
          killAndResume(ErasureKill.AtStep(step), observePending = true)
        }
      }

  @Test
  fun `a kill before each Drive delete leaves the erasure pending until the resumer finishes it`() =
      (1..SEEDED_FILES).forEach { nth ->
        runPhone(seed = 100L + nth) {
          killAndResume(ErasureKill.beforeDelete(nth), observePending = true)
        }
      }

  @Test
  fun `a restart finishes by itself an erasure killed at each checkpoint and delete`() {
    PENDING_STEPS.forEach { step ->
      runPhone(seed = 500L + step) {
        killAndResume(ErasureKill.AtStep(step), observePending = false)
      }
    }
    (1..SEEDED_FILES).forEach { nth ->
      runPhone(seed = 600L + nth) {
        killAndResume(ErasureKill.beforeDelete(nth), observePending = false)
      }
    }
  }

  /**
   * The create was accepted and the process died before the read-back: the resume probes the
   * persisted marker ID and writes no duplicate. Metadata calls of the erasure are the probe (#1)
   * and the read-back (#2).
   */
  @Test
  fun `a kill after the marker was accepted and before its read-back writes no second marker`() =
      runPhone(seed = 700) {
        killAndResume(ErasureKill.BeforeDriveCall(DriveOp.Metadata, 2), observePending = true)
        val marker = driveA.createdMarkerIds.single()
        assertEquals(1, driveA.calls.count { it == "create:$marker:raw" })
      }

  /**
   * A phone linked to A with a base on Drive, two files of an older dataset beside it, an
   * unpublished row, a protected copy and the guest copy of the moved rows on the phone (its claim
   * is `Moved`: the first cycle was held before it could verify), killed at [kill]. With
   * [observePending] nothing resumes after the restart until the test starts the resumer, so the
   * pending state can be looked at; without it the app's own resumer runs from the boot.
   */
  private suspend fun SimPhone.killAndResume(kill: ErasureKill, observePending: Boolean) {
    device.autoResume = !observePending
    openAccountWithClaimedGuest(a)
    val d = device
    d.accessCheck = AccessCheck.CreatesAndDeletes
    seedDriveFile(a, "leftover-base", SyncFileKind.Base)
    seedDriveFile(a, "leftover-change", SyncFileKind.Change)
    d.insertMovimiento(9_000L, 5)
    val record = checkNotNull(d.retainedRecord(a))
    assertEquals(GuestClaim.Moved, record.guestClaim)
    files.saveCopy(record.dataset)
    assertEquals(GUEST_ROWS, d.guestMovimientosOnDisk().size)
    assertEquals(SEEDED_FILES, driveA.files.size, "the drive holds ${driveA.files.keys}")
    val exportA = ExportOwner.Account(a.subject)
    artifacts.writeExport(exportA, "a rows")
    artifacts.writeExport(ExportOwner.Account(SIM_ACCOUNT_B.subject), "b rows")
    artifacts.writeExport(ExportOwner.Guest, "guest rows")
    val othersExports =
        artifacts.snapshot().filterKeys {
          !it.startsWith(exportA.key) && !it.startsWith(ExportOwner.Guest.key)
        }
    val auditBefore = driveA.audit.size
    val driveBBefore = driveB.audit.size

    val killed = d.erase(afterReauthentication = { kill.arm(d) })

    assertNull(killed, "$kill: the erasure was not interrupted")
    assertEquals(2, d.boots, "$kill: the process did not restart exactly once")
    val pickers = d.accounts.pickerOpens
    val authorizations = d.accounts.authorizations
    val plan = checkNotNull(records().recordOf(a.subject)?.googleErasePending) { "$kill: no plan" }
    if (observePending) {
      d.assertErasePending(record)
      // The moved copy is account data: the erase deletes it before Drive, and a restart that
      // follows an earlier kill deletes it in recovery, so no restart opens it as a guest.
      assertEquals(emptySet(), d.openGuestMovimientos(), "$kill: the guest copy of the moved rows")
      val callsAtRestart = d.view.calls.size
      d.foreground()
      d.background()
      d.setNetwork(false)
      d.setNetwork(true)
      d.advance(10.minutes)
      assertEquals(callsAtRestart, d.view.calls.size, "$kill: a pending erasure called Drive")
      assertTrue(driveA.syncFilesCreatedSince(auditBefore).isEmpty(), "$kill: a sync file")
      d.startResumer()
    }
    d.advance(10.minutes)

    assertErased(a, record, plannedIds(record) + LEFTOVER_ID)
    assertEquals(pickers, d.accounts.pickerOpens, "$kill: the person was asked to pick again")
    assertEquals(authorizations, d.accounts.authorizations, "$kill: Drive was authorized again")
    assertTrue(driveA.syncFilesCreatedSince(auditBefore).isEmpty(), "$kill: a sync file")
    driveA.assertMarkerFirst(auditBefore, plan)
    assertEquals(1, driveA.createdMarkerIds.size, "$kill: the erase wrote more than one marker")
    assertEquals(driveBBefore, driveB.audit.size, "$kill: another account's Drive was touched")
    assertEquals(emptySet(), d.openGuestMovimientos(), "$kill: the flagged guest copy is left")
    assertNull(records().claimed, "$kill: the claim outlived the record")
    assertEquals(emptyList(), artifacts.filesOf(exportA), "$kill: the account's export is left")
    assertEquals(
        emptyList(),
        artifacts.filesOf(ExportOwner.Guest),
        "$kill: the export of the moved copy is left",
    )
    assertSameFiles(othersExports, artifacts.snapshot(), "$kill: an export of B")
    checkNoFailures()
  }

  @Test
  fun `a claim-free guest is byte-identical across a kill at every checkpoint`() =
      PENDING_STEPS.forEach { step ->
        runPhone(seed = 800L + step) {
          device.autoResume = false
          openAccount(a, guestRows = 2)
          val d = device
          d.signOut()
          repeat(2) { d.insertMovimiento(500L + it, it + 1) }
          val rows = d.openGuestMovimientos()
          d.signIn(a)
          val guestFile = files.databaseFile(Dataset.Guest)
          val before = guestFile.readBytes().toList()
          assertEquals(GuestClaim.None, records().recordOf(a.subject)?.guestClaim)

          assertNull(d.erase(afterReauthentication = { ErasureKill.AtStep(step).arm(d) }))

          assertEquals(rows, d.openGuestMovimientos(), "step $step")
          val epoch = d.session.epoch
          d.startResumer()
          d.advance(10.minutes)

          d.assertWelcome(guestHasData = true)
          assertEquals(epoch, d.session.epoch, "step $step: the guest session was replaced")
          assertEquals(rows, d.openGuestMovimientos(), "step $step: a guest row changed")
          assertEquals(before, guestFile.readBytes().toList(), "step $step: the guest file changed")
          checkNoFailures()
        }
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
    assertEquals(1, driveA.createdMarkerIds.size, "$kill: more than one marker")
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
        driveA.assertDriveHoldsOnlyMarkers(plannedIds(record))

        d.restart()
        d.advance(10.minutes)

        d.assertWelcome()
        assertErased(a, record)
        checkNoFailures()
      }

  /**
   * Killed after the files went and before the clear, the record names a dataset whose file is
   * gone: the marker wins over the missing file, so the restart reports the pending erasure and
   * never opens an empty dataset in its place, and the resume finishes without an error and without
   * a second marker.
   */
  @Test
  fun `a resume whose dataset file is already gone completes without an error`() =
      runPhone(seed = 400) {
        device.autoResume = false
        openAccount(a, guestRows = 2)
        val d = device
        d.accessCheck = AccessCheck.CreatesAndDeletes
        val record = checkNotNull(d.retainedRecord(a))
        val auditBefore = driveA.audit.size

        assertNull(
            d.erase(afterReauthentication = { ErasureKill.AtStep(ErasureSteps.LocalFiles).arm(d) })
        )

        assertFalse(files.exists(record.dataset), "the file was not gone at the kill")
        driveA.assertDriveHoldsOnlyMarkers(plannedIds(record))
        d.assertErasePending(record)
        assertNotNull(records().recordOf(a.subject)?.googleErasePending)
        assertTrue(files.idsOnDisk().none { it == record.dataset.id }, "an empty dataset appeared")

        d.startResumer()
        d.advance(10.minutes)

        assertTrue(driveA.syncFilesCreatedSince(auditBefore).isEmpty())
        assertEquals(1, driveA.createdMarkerIds.size, "a second marker was written")
        assertErased(a, record)
        checkNoFailures()
      }

  private companion object {
    const val GUEST_ROWS = 2

    /** The real base plus the two files seeded beside it. */
    const val SEEDED_FILES = 3

    /** The checkpoints before the local clear: each leaves the erasure pending after a kill. */
    val PENDING_STEPS =
        listOf(
            ErasureSteps.Persisted,
            ErasureSteps.SessionClosed,
            ErasureSteps.GuestCopyErased,
            ErasureSteps.DriveMarker,
            ErasureSteps.FirstDelete,
            ErasureSteps.DriveClean,
            ErasureSteps.LocalFiles,
        )
  }
}
