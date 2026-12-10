package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.RetainedRecord
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.data.sync.createdMarkerIds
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

/**
 * What the app's own resumer does with an unfinished erase of the linked account, over a real
 * process restart: it waits while the phone is offline, finishes silently when the network returns
 * (the person kept using the guest meanwhile), finishes with the welcome screen when it runs
 * online, never asks the person to authenticate by itself, and leaves other accounts alone.
 */
class ErasureResumeSimTest {
  private val a = SIM_ACCOUNT_A
  private val b = SIM_ACCOUNT_B

  /** A phone killed at [step] of A's erase and restarted with no network. */
  private suspend fun SimPhone.killedOffline(step: Int): Wait {
    openAccountWithClaimedGuest(a)
    val d = device
    d.accessCheck = AccessCheck.CreatesAndDeletes
    seedDriveFile(a, "leftover-base", SyncFileKind.Base)
    seedDriveFile(a, "leftover-change", SyncFileKind.Change)
    d.insertMovimiento(9_000L, 5)
    val record = checkNotNull(d.retainedRecord(a))
    files.saveCopy(record.dataset)
    val auditBefore = driveA.audit.size
    d.offlineAtDeath = true

    assertNull(d.erase(afterReauthentication = { ErasureKill.AtStep(step).arm(d) }))

    val plan = checkNotNull(records().recordOf(a.subject)?.googleErasePending)
    return Wait(record, plan, auditBefore, d.accounts.pickerOpens, d.accounts.authorizations)
  }

  private class Wait(
      val record: RetainedRecord,
      val plan: ErasePlan,
      val auditBefore: Int,
      val pickers: Int,
      val authorizations: Int,
  )

  @Test
  fun `restarted offline the guest is usable and claim-free, then the erase completes silently`() =
      runPhone(seed = 20) {
        val wait = killedOffline(ErasureSteps.FirstDelete)
        val d = device
        val record = wait.record

        d.assertErasePending(record)
        assertEquals(GuestClaim.None, records().recordOf(a.subject)?.guestClaim)
        assertEquals(emptySet(), d.openGuestMovimientos(), "the moved copy opened as a guest")
        val calls = d.view.calls.size
        d.foreground()
        d.background()
        d.advance(10.minutes)
        assertEquals(calls, d.view.calls.size, "Drive was called while offline")
        assertTrue(driveA.syncFilesCreatedSince(wait.auditBefore).isEmpty())
        assertFalse(d.isGoogleOpen, "A's dataset opened while its erase waits")
        d.assertErasePending(record)

        val epoch = d.session.epoch
        d.insertMovimiento(1_234L, 2)
        val guestRows = d.openGuestMovimientos()
        assertEquals(1, guestRows.size, "the guest is not usable")

        d.setNetwork(true)
        d.advance(10.minutes)

        assertErasedSilently(a, record, epoch, guestRows, plannedIds(record) + LEFTOVER_ID)
        driveA.assertMarkerFirst(wait.auditBefore, wait.plan)
        assertEquals(1, driveA.createdMarkerIds.size)
        assertEquals(wait.pickers, d.accounts.pickerOpens, "the person was asked to pick")
        assertEquals(wait.authorizations, d.accounts.authorizations)
        assertTrue(driveA.syncFilesCreatedSince(wait.auditBefore).isEmpty(), "a sync file")
        assertEquals(0, driveB.audit.size)
        checkNoFailures()
      }

  @Test
  fun `a connection that drops during the online resume makes the next one silent`() =
      runPhone(seed = 21) {
        openAccountWithClaimedGuest(a)
        val d = device
        seedDriveFile(a, "leftover-base", SyncFileKind.Base)
        seedDriveFile(a, "leftover-change", SyncFileKind.Change)
        val record = checkNotNull(d.retainedRecord(a))
        val auditBefore = driveA.audit.size

        // The first delete of the resumed run loses the connection.
        assertNull(
            d.erase(
                afterReauthentication = {
                  ErasureKill.AtStep(ErasureSteps.DriveMarker).arm(d)
                  d.view.onCall(DriveOp.Delete, 1) { d.setNetwork(false) }
                }
            )
        )
        val failures = collectFailures()
        d.advance(10.minutes)

        val plan = checkNotNull(records().recordOf(a.subject)?.googleErasePending)
        d.assertErasePending(record)
        assertTrue(failures.isEmpty(), "a dropped connection is not a failure to announce")
        assertEquals(1, driveA.createdMarkerIds.size, "the marker stays")
        val epoch = d.session.epoch
        val guestRows = d.openGuestMovimientos()

        d.setNetwork(true)
        d.advance(10.minutes)

        assertErasedSilently(a, record, epoch, guestRows, plannedIds(record) + LEFTOVER_ID)
        driveA.assertMarkerFirst(auditBefore, plan)
        assertTrue(failures.isEmpty())
        checkNoFailures()
      }

  /**
   * A kill during a silent run leaves no memory of the wait: the next process runs online, so the
   * person sees the working screen and lands on the welcome screen. That is the defined behavior.
   */
  @Test
  fun `a silent completion killed halfway is resumed online at the next start`() =
      runPhone(seed = 22) {
        val wait = killedOffline(ErasureSteps.FirstDelete)
        val d = device
        val record = wait.record
        d.insertMovimiento(1_234L, 2)
        val guestRows = d.openGuestMovimientos()
        d.arm(KillPlan(ErasureSteps.checkpoint(ErasureSteps.LocalFiles), 1))

        d.setNetwork(true)
        d.offlineAtDeath = false
        d.advance(10.minutes)

        assertEquals(3, d.boots, "the silent run was not killed")
        assertErased(a, record, plannedIds(record) + LEFTOVER_ID, guestHasData = true)
        assertEquals(guestRows, d.openGuestMovimientos(), "a guest edit was lost")
        assertEquals(emptySet(), d.erasedNotices(), "the welcome run left a notice")
        assertEquals(1, driveA.createdMarkerIds.size)
        driveA.assertMarkerFirst(wait.auditBefore, wait.plan)
        checkNoFailures()
      }

  @Test
  fun `a failure that is not the network shows nothing while in guest and retries visibly at the foreground`() =
      runPhone(seed = 23) {
        val wait = killedOffline(ErasureSteps.FirstDelete)
        val d = device
        val record = wait.record
        val failures = collectFailures()
        d.advance(1.minutes)
        val epoch = d.session.epoch
        d.insertMovimiento(1_234L, 2)
        val guestRows = d.openGuestMovimientos()
        val working = mutableListOf<TransitionState>()
        d.view.onCall(DriveOp.Delete, 1) {
          working += d.koin.get<DatasetTransitions>().state.value
          d.view.failNext(DriveOp.Delete, DriveFault.Fail(GoogleApiError.PermissionDenied))
        }

        d.setNetwork(true)
        d.advance(10.minutes)

        assertNotNull(records().recordOf(a.subject)?.googleErasePending, "the intent must stay")
        assertTrue(failures.isEmpty(), "a silent failure was announced")
        assertTrue(working.isNotEmpty(), "the failing delete was never reached")
        assertTrue(working.none { it is TransitionState.Working }, "the silent run drew: $working")
        d.assertErasePending(record)
        assertEquals(epoch, d.session.epoch)

        d.koin.get<AppForeground>().set(false)
        d.advance(1.minutes)
        d.koin.get<AppForeground>().set(true)
        d.advance(10.minutes)

        // The silence ended with the failure: this attempt shows its progress and lands on welcome.
        assertErased(a, record, plannedIds(record) + LEFTOVER_ID, guestHasData = true)
        assertEquals(guestRows, d.openGuestMovimientos(), "a guest edit was lost")
        assertTrue(failures.isEmpty())
        checkNoFailures()
      }

  @Test
  fun `a marked account that is not linked waits for its sign-in while B syncs and publishes`() =
      runPhone(seed = 24) {
        openAccount(a, guestRows = 2)
        val aRecord = checkNotNull(device.retainedRecord(a))
        device.signOut()
        openAccount(b)
        val d = device
        val plan = d.markPending(a)
        val auditA = driveA.audit.size
        val callsA = driveA.calls.size

        d.foreground()
        d.background()
        d.setNetwork(false)
        d.setNetwork(true)
        d.advance(10.minutes)
        d.insertMovimiento(3_000L, 3)
        val auditB = driveB.audit.size
        backUpUntilIdle()

        assertTrue(driveB.syncFilesCreatedSince(auditB).isNotEmpty(), "B did not publish")
        assertEquals(auditA, driveA.audit.size, "A's Drive was changed while A is not linked")
        assertEquals(callsA, driveA.calls.size, "A's Drive was called while A is not linked")
        assertNotNull(records().recordOf(a.subject)?.googleErasePending)
        assertTrue(files.exists(aRecord.dataset))
        val bFiles = driveB.files.keys
        val bRecord = records().recordOf(b.subject)

        d.signOut()
        d.linkAccount(a)
        d.advance(10.minutes)

        assertErased(a, aRecord)
        assertEquals(listOf(plan.markerFileId), driveA.createdMarkerIds)
        assertEquals(bFiles, driveB.files.keys, "B's Drive changed")
        assertEquals(bRecord, records().recordOf(b.subject))
        checkNoFailures()
      }

  @Test
  fun `a missing consent is announced and the retry asks the person once`() =
      runPhone(seed = 25) {
        device.autoResume = false
        openAccountWithClaimedGuest(a)
        val d = device
        seedDriveFile(a, "leftover-base", SyncFileKind.Base)
        val record = checkNotNull(d.retainedRecord(a))
        val auditBefore = driveA.audit.size
        assertNull(
            d.erase(afterReauthentication = { ErasureKill.AtStep(ErasureSteps.DriveMarker).arm(d) })
        )
        val plan = checkNotNull(records().recordOf(a.subject)?.googleErasePending)
        d.accounts.consentRevoked = true
        val pickers = d.accounts.pickerOpens
        val authorizations = d.accounts.authorizations
        val deletesBefore = driveA.audit.count { it is DriveEvent.Deleted }
        val failures = collectFailures()

        d.startResumer()
        d.advance(10.minutes)

        assertEquals(1, failures.size, "the failure was not announced exactly once")
        assertEquals(pickers, d.accounts.pickerOpens, "the automatic resume asked the person")
        assertNotNull(records().recordOf(a.subject)?.googleErasePending)
        assertEquals(deletesBefore, driveA.audit.count { it is DriveEvent.Deleted })

        d.resumer.retry()
        d.advance(10.minutes)

        assertEquals(pickers + 1, d.accounts.pickerOpens, "the retry must ask once")
        assertEquals(authorizations + 1, d.accounts.authorizations)
        assertErased(a, record, plannedIds(record) + LEFTOVER_ID, guestHasData = false)
        driveA.assertMarkerFirst(auditBefore, plan)
        assertEquals(1, failures.size)
        checkNoFailures()
      }

  @Test
  fun `the wrong account at the retry is refused and nothing changes`() =
      runPhone(seed = 26) {
        device.autoResume = false
        openAccount(a, guestRows = 2)
        val d = device
        val record = checkNotNull(d.retainedRecord(a))
        assertNull(
            d.erase(afterReauthentication = { ErasureKill.AtStep(ErasureSteps.DriveMarker).arm(d) })
        )
        d.accounts.consentRevoked = true
        val failures = collectFailures()
        d.startResumer()
        d.advance(10.minutes)
        assertEquals(1, failures.size)
        val recordBefore = records().recordOf(a.subject)
        val filesBefore = driveA.files.keys
        val auditBefore = driveA.audit.size
        val authorizations = d.accounts.authorizations
        val pickers = d.accounts.pickerOpens

        d.accounts.pickerChoice = b
        d.resumer.retry()
        d.advance(10.minutes)

        assertEquals(2, failures.size, "the refusal was not announced")
        assertEquals(pickers + 1, d.accounts.pickerOpens)
        assertEquals(authorizations, d.accounts.authorizations, "the wrong account was authorized")
        assertEquals(recordBefore, records().recordOf(a.subject))
        assertEquals(filesBefore, driveA.files.keys)
        assertEquals(auditBefore, driveA.audit.size, "Drive changed after a refused retry")
        assertTrue(files.exists(record.dataset))
        assertEquals(0, driveB.audit.size)

        d.accounts.pickerChoice = null
        d.resumer.retry()
        d.advance(10.minutes)

        assertErased(a, record)
        checkNoFailures()
      }

  /** The failures the resumer announces from now on, one entry each. */
  private fun SimPhone.collectFailures(): List<Unit> =
      mutableListOf<Unit>().also { seen ->
        launch { device.resumer.failures.collect { seen += it } }
      }
}
