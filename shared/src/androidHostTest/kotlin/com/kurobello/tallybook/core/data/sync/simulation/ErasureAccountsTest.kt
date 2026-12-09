package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.DatasetConvergence
import com.kurobello.tallybook.core.data.dataset.ErasePreflight
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GoogleAccountErasure
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.GuestCopyState
import com.kurobello.tallybook.core.data.dataset.GuestEraser
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.RetainedRecord
import com.kurobello.tallybook.core.data.sync.DriveErasureReason
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * Several accounts on one phone, each with its own dataset and its own Drive: an unfinished erasure
 * of one blocks only that one, and a finished one removes only what is provably its own.
 */
class ErasureAccountsTest {
  private val a = SIM_ACCOUNT_A
  private val b = SIM_ACCOUNT_B

  @Test
  fun `a pending erasure of A blocks A everywhere while B opens, syncs and publishes`() =
      runPhone(seed = 5) {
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
        assertEquals(true, records().recordOf(a.subject)?.googleErasePending)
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
        assertEquals(true, records().recordOf(a.subject)?.googleErasePending)
        assertEquals(bRecord.dataset, records().recordOf(b.subject)?.dataset)
        checkNoFailures()
      }

  @Test
  fun `erasing A leaves every file and the record of B untouched`() =
      runPhone(seed = 6) {
        val cast = phoneHoldingBothAccounts()
        val d = device
        d.markPending(a)
        val bFiles = bFileSnapshot(cast)
        val bRecord = records().recordOf(b.subject)
        val bDrive = driveB.files.mapValues { it.value.toList() }
        val bAudit = driveB.audit.size
        val bCalls = driveB.calls.size
        val aAudit = driveA.audit.size
        d.linkAccount(a)

        assertEquals(ErasureOutcome.Erased, d.erase())

        assertSameFiles(bFiles, bFileSnapshot(cast), "a file of B")
        assertEquals(bRecord, records().recordOf(b.subject))
        assertEquals(bDrive, driveB.files.mapValues { it.value.toList() })
        assertEquals(bAudit, driveB.audit.size)
        assertEquals(bCalls, driveB.calls.size)
        assertTrue(driveA.files.isEmpty())
        assertTrue(driveA.createdSince(aAudit).isEmpty())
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
        assertEquals(aAudit + driveA.audit.count { it is DriveEvent.Deleted }, driveA.audit.size)
        checkNoFailures()
      }

  @Test
  fun `a flagged guest copy is deleted with everything else of A, moved or diverged`() =
      listOf(GuestClaim.Moved, GuestClaim.Diverged).forEach { claim ->
        runPhone(seed = 70L + claim.ordinal) {
          openAccountWithClaimedGuest(a)
          val d = device
          d.signOut()
          val guestEpoch = d.session.epoch
          if (claim == GuestClaim.Diverged) {
            d.insertMovimiento(1_234L, 9)
            assertIs<DataOutcome.Success<*>>(
                d.koin.get<RetainedDatasetRepository>().markGuestDiverged(a.subject)
            )
          }
          val cast = phoneHoldingOnlyA()
          assertEquals(claim, records().recordOf(a.subject)?.guestClaim)
          assertTrue(d.openGuestMovimientos().isNotEmpty(), "the guest holds no rows to erase")
          d.markPending(a)
          d.linkAccount(a)
          val preflight = d.koin.get<GoogleAccountErasure>().preflight()
          assertIs<ErasePreflight.Ready>(preflight)
          assertTrue(preflight.facts.hasProtectedCopy)
          assertEquals(claim.guestCopyState(), preflight.facts.guestCopy)

          assertEquals(ErasureOutcome.Erased, d.erase(), "$claim")

          assertTrue(driveA.files.isEmpty(), "$claim")
          cast.aDatasets.forEach { assertFalse(files.exists(it), "$claim: $it is left") }
          assertFalse(files.exists(cast.aOrphan), "$claim: A's proven orphan is left")
          assertTrue(files.copiesOf(a.subject).isEmpty(), "$claim: a protected copy is left")
          assertTrue(artifacts.clears >= 1, "$claim: the exports were not cleared")
          assertNull(records().recordOf(a.subject))
          assertNull(records().claimed, "$claim: the claim outlived the record")
          assertNotEquals(guestEpoch, d.session.epoch, "$claim: the guest session is the old one")
          assertEquals(emptySet(), d.openGuestMovimientos(), "$claim: a stale guest row is left")
          d.assertWelcome()
          checkNoFailures()
        }
      }

  @Test
  fun `an unflagged guest is untouched by the erasure of A`() =
      runPhone(seed = 72) {
        openAccount(a, guestRows = 2)
        val d = device
        d.signOut()
        repeat(2) { d.insertMovimiento(500L + it, it + 1) }
        val guestRows = d.openGuestMovimientos()
        assertEquals(2, guestRows.size)
        assertEquals(GuestClaim.None, records().recordOf(a.subject)?.guestClaim)
        val record = checkNotNull(d.retainedRecord(a))
        d.signIn(a)

        assertEquals(ErasureOutcome.Erased, d.erase())

        assertEquals(guestRows, d.openGuestMovimientos())
        assertErasedExceptGuest(record)
        checkNoFailures()
      }

  @Test
  fun `a claim held by B leaves the guest and B's record untouched`() =
      runPhone(seed = 73) {
        openAccount(a)
        val d = device
        d.signOut()
        openAccountWithClaimedGuest(b)
        val bRecord = checkNotNull(d.retainedRecord(b))
        assertEquals(GuestClaim.Moved, bRecord.guestClaim)
        d.signOut()
        val guestRows = d.openGuestMovimientos()
        assertEquals(2, guestRows.size)
        val bDrive = driveB.files.mapValues { it.value.toList() }
        val bAudit = driveB.audit.size
        val record = checkNotNull(d.retainedRecord(a))
        d.signIn(a)

        assertEquals(ErasureOutcome.Erased, d.erase())

        assertEquals(guestRows, d.openGuestMovimientos(), "the guest copy B claimed was erased")
        assertEquals(bRecord, records().recordOf(b.subject))
        assertEquals(bDrive, driveB.files.mapValues { it.value.toList() })
        assertEquals(bAudit, driveB.audit.size)
        assertErasedExceptGuest(record)
        checkNoFailures()
      }

  @Test
  fun `no report of an erasure carries an identifier, an email or a token`() =
      runPhone(seed = 10) {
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
        val erased = d.erase()

        assertEquals(ErasureOutcome.Incomplete(DriveErasureReason.PermissionDenied), incomplete)
        assertEquals(ErasureOutcome.Erased, erased)
        val shown =
            listOf(
                    preflight.toString(),
                    incomplete.toString(),
                    erased.toString(),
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
                record.dataset.id.value,
            ) + driveA.audit.filterIsInstance<DriveEvent.Created>().map { it.id }
        identifiers.forEach { assertFalse(it in shown, "$it appears in: $shown") }
        assertEquals(1, d.telemetry.events.count { it.key == SyncEventKey.ERASE_INCOMPLETE })
        assertTrue(d.telemetry.crumbs.isNotEmpty())
        checkNoFailures()
      }

  private suspend fun SimPhone.assertErasedExceptGuest(record: RetainedRecord) {
    assertTrue(driveA.files.isEmpty(), "left on Drive: ${driveA.files.keys}")
    assertFalse(files.exists(record.dataset))
    assertTrue(files.copiesOf(a.subject).isEmpty())
    assertNull(records().recordOf(a.subject))
  }

  private fun GuestClaim.guestCopyState() =
      when (this) {
        GuestClaim.Moved -> GuestCopyState.Moved
        GuestClaim.Diverged -> GuestCopyState.Diverged
        GuestClaim.None -> GuestCopyState.NotPending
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

  private suspend fun SimPhone.phoneHoldingOnlyA(): Cast = leftovers(a, null)

  private suspend fun SimPhone.leftovers(first: GoogleAccount, second: GoogleAccount?): Cast {
    val aDatasets = datasetsAfterConvergence(first, "former-a-0001")
    val bDatasets = second?.let { datasetsAfterConvergence(it, "former-b-0001") }.orEmpty()
    val aOrphan = Dataset.Google(dataset("orphan-a-0001"), first.subject)
    val bOrphan = Dataset.Google(dataset("orphan-b-0001"), SIM_ACCOUNT_B.subject)
    val unprovable = Dataset.Google(dataset("orphan-x-0001"), "nobody")
    files.writeDatabase(aOrphan)
    if (second != null) files.writeDatabase(bOrphan, sidecars = false)
    files.writeDatabase(unprovable, association = null, sidecars = false)
    (aDatasets + bDatasets).forEachIndexed { index, owner ->
      files.saveCopy(owner, Instant.parse("2026-03-0${index + 1}T05:06:07Z"))
    }
    return Cast(aDatasets, bDatasets, aOrphan, bOrphan, unprovable)
  }

  /**
   * Leaves the account's record naming its own dataset and, as a finished convergence does, a
   * former dataset ([formerId], a copy of it) whose file is still to be deleted. Returns the
   * dataset and the former one. The record keeps the dataset Drive's files belong to, so the
   * account can still back up afterwards.
   */
  private suspend fun SimPhone.datasetsAfterConvergence(
      account: GoogleAccount,
      formerId: String,
  ): List<Dataset.Google> {
    val record = checkNotNull(device.retainedRecord(account))
    val own = record.dataset
    val former = Dataset.Google(dataset(formerId), account.subject)
    files.databaseFile(own).copyTo(files.databaseFile(former))
    val retained = device.koin.get<RetainedDatasetRepository>()
    listOf(
            retained.convergeTo(own, former),
            retained.clearConvergedFrom(account.subject),
            retained.convergeTo(former, own),
        )
        .forEach { assertIs<DataOutcome.Success<*>>(it) }
    assertEquals(former.id, device.retainedRecord(account)?.convergedFrom)
    return listOf(own, former)
  }

  private fun dataset(id: String) = checkNotNull(DatasetId.parse(id))

  /** B's datasets, orphans and protected copies, as bytes. */
  private fun SimPhone.bFileSnapshot(cast: Cast) =
      files.snapshot(b.subject, cast.bDatasets + cast.bOrphan + cast.unprovable)

  private suspend fun SimDevice.markPending(account: GoogleAccount) {
    val marked = koin.get<RetainedDatasetRepository>().markGoogleErasePending(account.subject)
    assertIs<DataOutcome.Success<*>>(marked)
  }

  /** Signs in and waits for the account's own dataset to open. */
  private suspend fun SimDevice.signIn(account: GoogleAccount) {
    linkAccount(account)
    settleUntil("the dataset of ${account.email} opens") { isGoogleOpen }
  }
}
