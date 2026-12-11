package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.DatasetConvergence
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GoogleAccountErasure
import com.kurobello.tallybook.core.data.dataset.GuestEraser
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.data.sync.createdMarkerIds
import com.kurobello.tallybook.core.data.sync.isMarker
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Several accounts on one phone, each with its own dataset and its own Drive: an unfinished erasure
 * of one blocks only that one, and a finished one removes only what is provably its own, including
 * its own export and nothing of the guest's or another account's.
 */
class ErasureAccountsTest {
  private val a = SIM_ACCOUNT_A
  private val b = SIM_ACCOUNT_B

  /**
   * The app's own resumer is off: what is under test is the block of A's local marker while the
   * link is still A's, which holds for as long as the erase is unfinished; the resumer that
   * finishes it is the resume tests'.
   */
  @Test
  fun `a pending erasure of A blocks A everywhere while B opens, syncs and publishes`() =
      runPhone(seed = 5) {
        device.autoResume = false
        openAccount(a, guestRows = 2)
        val aRecord = checkNotNull(device.retainedRecord(a))
        device.signOut()
        openAccount(b)
        device.insertMovimiento(3_000L, 3)
        backUpUntilIdle()
        val bRecord = checkNotNull(device.retainedRecord(b))
        device.signOut()
        device.signIn(a)
        val d = device
        d.view.onCall(DriveOp.Delete, 1) {
          d.view.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }
        assertEquals(ErasureOutcome.Incomplete(DriveErasureReason.PermissionDenied), d.erase())
        d.restart()
        d.assertErasePending(aRecord)
        assertEquals(true, records().recordOf(a.subject)?.googleErasePending != null)
        val callsBefore = d.view.calls.size
        val auditA = driveA.audit.size
        val auditB = driveB.audit.size

        // Everything that could touch A while the link is still A's.
        d.foreground()
        d.background()
        d.koin.get<AppForeground>().set(false)
        d.koin.get<AppForeground>().set(true)
        d.setNetwork(false)
        d.setNetwork(true)
        d.advance(10.minutes)
        assertIsErasePending(controller.open(aRecord.dataset))
        assertIsErasePending(controller.ensureOpen(aRecord.dataset))
        assertNull(d.association().createFromSeeds().await())
        assertNull(d.association().move().await())
        assertNull(d.association().join(aRecord.dataset.id).await())
        assertNull(d.association().mergeGuestInto(aRecord.dataset).await())
        d.koin.get<DatasetConvergence>().converge(aRecord.dataset.id).await()
        d.koin.get<GuestEraser>().eraseIfBackedUp()
        d.restart()
        d.advance(10.minutes)

        assertEquals(callsBefore, d.view.calls.size, "a call reached Drive for the pending account")
        assertEquals(auditA, driveA.audit.size)
        assertEquals(auditB, driveB.audit.size)
        d.assertErasePending(aRecord)
        assertTrue(files.exists(aRecord.dataset))

        // B signs in while A's marker stays: its own dataset opens, backs up and publishes.
        d.signOut()
        d.signIn(b)
        assertEquals(bRecord.dataset, d.session.dataset)
        d.insertMovimiento(4_000L, 4)
        backUpUntilIdle()

        assertTrue(
            driveB.syncFilesCreatedSince(auditB).isNotEmpty(),
            "B did not publish while A's erasure was pending",
        )
        assertEquals(auditA, driveA.audit.size, "B's session reached A's Drive")
        assertEquals(true, records().recordOf(a.subject)?.googleErasePending != null)
        assertEquals(bRecord.dataset, records().recordOf(b.subject)?.dataset)
        checkNoFailures()
      }

  @Test
  fun `erasing A leaves every file, export and the record of B untouched`() =
      runPhone(seed = 6) {
        val cast = phoneHoldingBothAccounts()
        val d = device
        val guestExport = ExportOwner.Guest
        val exportA = ExportOwner.Account(a.subject)
        val exportB = ExportOwner.Account(b.subject)
        artifacts.writeExport(guestExport, "guest rows")
        artifacts.writeExport(exportA, "a rows")
        artifacts.writeExport(exportB, "b rows")
        val others = artifacts.snapshot().filterKeys { !it.startsWith(exportA.key) }
        assertEquals(2, others.size)
        val bFiles = bFileSnapshot(cast)
        val bRecord = records().recordOf(b.subject)
        val bDrive = driveB.files.mapValues { it.value.toList() }
        val bAudit = driveB.audit.size
        val bCalls = driveB.calls.size
        val aAudit = driveA.audit.size
        d.eraseFromPlan(a)

        assertSameFiles(bFiles, bFileSnapshot(cast), "a file of B")
        assertEquals(bRecord, records().recordOf(b.subject))
        assertEquals(bDrive, driveB.files.mapValues { it.value.toList() })
        assertEquals(bAudit, driveB.audit.size)
        assertEquals(bCalls, driveB.calls.size)
        assertSameFiles(others, artifacts.snapshot(), "an export of B or of the guest")
        assertEquals(emptyList(), artifacts.filesOf(exportA), "A's own export is left")
        assertEquals(listOf(exportA), artifacts.clearedOwners.takeLast(1))
        driveA.assertDriveHoldsOnlyMarkers(cast.aDatasets.map { it.id }.toSet())
        assertTrue(driveA.createdSince(aAudit).count { it.isMarker } == 1)
        cast.aDatasets.forEach { assertFalse(files.exists(it), "$it is left") }
        assertFalse(files.exists(cast.aOrphan), "A's proven orphan is left")
        assertTrue(files.copiesOf(a.subject).isEmpty())
        assertNull(records().recordOf(a.subject))
        assertTrue(files.exists(cast.bOrphan), "B's orphan was deleted")
        assertTrue(files.exists(cast.unprovable), "an orphan nobody can prove was deleted")
        d.assertWelcome()

        // B still owns a working dataset.
        d.signIn(b)
        assertEquals(cast.bDatasets.first(), d.session.dataset)
        d.insertMovimiento(6_000L, 6)
        backUpUntilIdle()
        assertTrue(driveB.syncFilesCreatedSince(bAudit).isNotEmpty(), "B could not back up")
        assertEquals(
            aAudit + driveA.audit.count { it is DriveEvent.Deleted } + 1,
            driveA.audit.size,
            "the deletes and the one erase marker",
        )
        checkNoFailures()
      }

  @Test
  fun `erasing A deletes its datasets, former dataset, orphan, copies and export`() =
      runPhone(seed = 7) {
        val cast = phoneHoldingOnlyA()
        val d = device
        val exportA = ExportOwner.Account(a.subject)
        artifacts.writeExport(exportA, "a rows")
        assertEquals(2, files.copiesOf(a.subject).size)

        d.eraseFromPlan(a)

        driveA.assertDriveHoldsOnlyMarkers(cast.aDatasets.map { it.id }.toSet())
        cast.aDatasets.forEach { assertFalse(files.exists(it), "$it is left") }
        assertFalse(files.exists(cast.aOrphan), "A's proven orphan is left")
        assertTrue(files.copiesOf(a.subject).isEmpty(), "a protected copy is left")
        assertEquals(emptyList(), artifacts.filesOf(exportA), "A's export is left")
        assertNull(records().recordOf(a.subject))
        assertTrue(files.exists(cast.unprovable), "an orphan nobody can prove was deleted")
        d.assertWelcome()
        checkNoFailures()
      }

  @Test
  fun `no report of an erasure carries an identifier, a device name, an email or a token`() =
      runPhone(seed = 10) { reportsOfAnIncompleteErasure(finishedByResumer = false) }

  @Test
  fun `no report of an erasure the resumer finishes carries an identifier, a name or a token`() =
      runPhone(seed = 10) { reportsOfAnIncompleteErasure(finishedByResumer = true) }

  private suspend fun SimPhone.reportsOfAnIncompleteErasure(finishedByResumer: Boolean) {
    device.autoResume = finishedByResumer
    openAccount(a, guestRows = 2)
    val d = device
    d.accessCheck = AccessCheck.CreatesAndDeletes
    seedDriveFile(a, "leftover-1", SyncFileKind.Change)
    val record = checkNotNull(d.retainedRecord(a))
    d.view.onCall(DriveOp.Delete, 2) {
      d.view.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
    }
    val preflight = d.koin.get<GoogleAccountErasure>().preflight()
    val incomplete = d.erase()
    val plan = checkNotNull(records().recordOf(a.subject)?.googleErasePending)
    val erased =
        if (finishedByResumer) {
          d.advance(10.minutes)
          ErasureOutcome.Erased
        } else {
          d.erase()
        }

    assertEquals(ErasureOutcome.Incomplete(DriveErasureReason.PermissionDenied), incomplete)
    assertEquals(ErasureOutcome.Erased, erased)
    assertNull(records().recordOf(a.subject), "the erasure did not finish")
    driveA.assertMarkerFirst(0, plan)
    val shown =
        listOf(
                preflight.toString(),
                incomplete.toString(),
                erased.toString(),
                plan.toString(),
                d.telemetry.text(),
            )
            .joinToString("\n")
    val identifiers =
        listOf(
            a.subject,
            a.email,
            b.subject,
            b.email,
            "sim-token",
            SIM_DEVICE_NAME,
            record.dataset.id.value,
            LEFTOVER_DATASET,
        ) +
            driveA.audit.filterIsInstance<DriveEvent.Created>().map { it.id } +
            driveA.createdMarkerIds
    identifiers.forEach { assertFalse(it in shown, "$it appears in: $shown") }
    assertEquals(1, d.telemetry.events.count { it.key == SyncEventKey.ERASE_INCOMPLETE })
    assertTrue(d.telemetry.crumbs.isNotEmpty())
    checkNoFailures()
  }

  private class Cast(
      val aDatasets: List<Dataset.Google>,
      val bDatasets: List<Dataset.Google>,
      val aOrphan: Dataset.Google,
      val bOrphan: Dataset.Google,
      val unprovable: Dataset.Google,
  )

  /**
   * A and B, each with its dataset, a former one a convergence left (a copy of it), a protected
   * copy per dataset, an orphan proven to be its own and one nobody can prove, on a signed-out
   * phone; both Drives hold a base.
   */
  private suspend fun SimPhone.phoneHoldingBothAccounts(): Cast {
    openAccount(a, guestRows = 2)
    device.signOut()
    openAccount(b)
    device.insertMovimiento(3_000L, 3)
    backUpUntilIdle()
    device.signOut()
    return leftovers(a, b)
  }

  private suspend fun SimPhone.phoneHoldingOnlyA(): Cast {
    openAccount(a, guestRows = 2)
    device.signOut()
    return leftovers(a, null)
  }

  private suspend fun SimPhone.leftovers(first: GoogleAccount, second: GoogleAccount?): Cast {
    val aDatasets = datasetsAfterConvergence(first, "former-a-0001")
    val bDatasets = second?.let { datasetsAfterConvergence(it, "former-b-0001") }.orEmpty()
    val aOrphan = Dataset.Google(datasetId("orphan-a-0001"), first.subject)
    val bOrphan = Dataset.Google(datasetId("orphan-b-0001"), SIM_ACCOUNT_B.subject)
    val unprovable = Dataset.Google(datasetId("orphan-x-0001"), "nobody")
    files.writeDatabase(aOrphan)
    if (second != null) files.writeDatabase(bOrphan, sidecars = false)
    files.writeDatabase(unprovable, association = null, sidecars = false)
    (aDatasets + bDatasets).forEachIndexed { index, owner ->
      files.saveCopy(owner, Instant.parse("2026-03-0${index + 1}T05:06:07Z"))
    }
    return Cast(aDatasets, bDatasets, aOrphan, bOrphan, unprovable)
  }

  /**
   * An erase of [account] that was persisted while its former dataset was still on the phone (the
   * plan names it) and is finished by the app's resumer when the account signs in: signing in would
   * otherwise delete the former file on its own before any erase started.
   */
  private suspend fun SimDevice.eraseFromPlan(account: GoogleAccount) {
    markPending(account)
    linkAccount(account)
    advance(10.minutes)
  }

  /** B's datasets, orphans and protected copies, as bytes. */
  private fun SimPhone.bFileSnapshot(cast: Cast) =
      files.snapshot(b.subject, cast.bDatasets + cast.bOrphan + cast.unprovable)
}
