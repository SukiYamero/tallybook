package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.sync.createdMarkerIds
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The guest copy of moved data and the erase of the account that moved it (user decision D): a
 * `Moved` copy, readable or not, is deleted early, before the erase writes anything to Drive and
 * with no network, and the guest that opens afterwards is claim-free; with no claim, or a claim
 * held by another account, the guest is never touched.
 */
class ErasureGuestCopySimTest {
  private val a = SIM_ACCOUNT_A
  private val b = SIM_ACCOUNT_B

  /**
   * How many sessions the controller opened since the Google session of epoch [googleEpoch]: epochs
   * count up per open, so the open guest of an erase that opened it once is one past it, and one
   * that had to reopen it over a fresh file is further.
   */
  private fun SimDevice.opensSince(googleEpoch: Long): Long = session.epoch - googleEpoch

  @Test
  fun `a moved guest copy is deleted before the first Drive write and the guest opens fresh`() =
      listOf(false, true).forEach { corrupt ->
        runPhone(seed = if (corrupt) 31 else 30) {
          openAccountWithClaimedGuest(a)
          val d = device
          val record = checkNotNull(d.retainedRecord(a))
          assertEquals(GuestClaim.Moved, record.guestClaim)
          assertEquals(2, d.guestMovimientosOnDisk().size)
          if (corrupt) {
            files.databaseFile(Dataset.Guest).writeBytes(ByteArray(CORRUPT_BYTES) { 7 })
          }
          val googleEpoch = d.session.epoch
          var atFirstWrite: Triple<Set<String>, GuestClaim?, List<String>>? = null
          val callsBefore = d.view.calls.size
          d.view.onCall(DriveOp.Create, 1) {
            atFirstWrite =
                Triple(
                    d.openGuestMovimientos(),
                    records().recordOf(a.subject)?.guestClaim,
                    d.view.calls.drop(callsBefore),
                )
          }

          assertEquals(ErasureOutcome.Erased, d.erase(), "corrupt=$corrupt")

          val (rows, claim, calls) = checkNotNull(atFirstWrite) { "the marker was never written" }
          assertEquals(emptySet(), rows, "corrupt=$corrupt: the copy was still open at the write")
          assertEquals(GuestClaim.None, claim, "corrupt=$corrupt: the claim was still held")
          assertTrue(
              calls.none { it.startsWith("create:") || it.startsWith("delete:") },
              "corrupt=$corrupt: Drive was written before the guest copy went: $calls",
          )
          assertTrue(d.opensSince(googleEpoch) >= 2, "corrupt=$corrupt: the guest was not reopened")
          assertErased(a, record, guestHasData = false)
          assertEquals(emptySet(), d.openGuestMovimientos())
          assertNull(records().claimed)
          assertEquals(1, driveA.createdMarkerIds.size)
          checkNoFailures()
        }
      }

  @Test
  fun `a guest with no claim is byte-identical and its session is never replaced`() =
      runPhone(seed = 32) {
        openAccount(a, guestRows = 2)
        val d = device
        d.signOut()
        repeat(2) { d.insertMovimiento(500L + it, it + 1) }
        val rows = d.openGuestMovimientos()
        val record = checkNotNull(d.retainedRecord(a))
        d.signIn(a)
        val guestFile = files.databaseFile(Dataset.Guest)
        val before = guestFile.readBytes().toList()
        assertEquals(GuestClaim.None, records().recordOf(a.subject)?.guestClaim)
        val googleEpoch = d.session.epoch

        assertEquals(ErasureOutcome.Erased, d.erase())

        assertEquals(1, d.opensSince(googleEpoch), "the guest session was replaced")
        assertEquals(rows, d.openGuestMovimientos())
        assertEquals(before, guestFile.readBytes().toList(), "the guest file changed")
        assertErased(a, record, guestHasData = true)
        checkNoFailures()
      }

  @Test
  fun `a claim held by B leaves the guest and B's record untouched when A is erased`() =
      runPhone(seed = 33) {
        openAccount(a, guestRows = 2)
        val d = device
        d.signOut()
        openAccount(b)
        d.signOut()
        repeat(2) { d.insertMovimiento(500L + it, it + 1) }
        val repository = d.koin.get<RetainedDatasetRepository>()
        assertIs<DataOutcome.Success<*>>(repository.markGuestPendingErase(b.subject))
        val bRecord = checkNotNull(d.retainedRecord(b))
        assertEquals(GuestClaim.Moved, bRecord.guestClaim)
        val guestRows = d.openGuestMovimientos()
        val bDrive = driveB.files.mapValues { it.value.toList() }
        val bAudit = driveB.audit.size
        val record = checkNotNull(d.retainedRecord(a))
        d.signIn(a)
        val googleEpoch = d.session.epoch

        assertEquals(ErasureOutcome.Erased, d.erase())

        assertEquals(1, d.opensSince(googleEpoch), "the guest session was replaced")
        assertEquals(guestRows, d.openGuestMovimientos(), "the guest copy B claimed was erased")
        assertEquals(bRecord, records().recordOf(b.subject))
        assertEquals(bDrive, driveB.files.mapValues { it.value.toList() })
        assertEquals(bAudit, driveB.audit.size)
        assertErased(a, record, guestHasData = true)
        checkNoFailures()
      }

  /**
   * Killed right after the plan is persisted, or after the session closed, the phone restarts
   * offline: recovery alone deletes the moved copy, so the guest that opens is claim-free and
   * empty, with no Drive request; when the network returns the erase finishes silently.
   */
  @Test
  fun `a kill before the guest-copy step is finished by recovery with no network`() =
      listOf(ErasureSteps.Persisted, ErasureSteps.SessionClosed).forEach { step ->
        runPhone(seed = 40L + step) {
          openAccountWithClaimedGuest(a)
          val d = device
          val record = checkNotNull(d.retainedRecord(a))
          val auditBefore = driveA.audit.size
          d.offlineAtDeath = true

          assertNull(d.erase(afterReauthentication = { ErasureKill.AtStep(step).arm(d) }))

          val calls = d.view.calls.size
          d.assertErasePending(record)
          assertEquals(GuestClaim.None, records().recordOf(a.subject)?.guestClaim, "step $step")
          assertNull(records().claimed)
          assertEquals(emptySet(), d.openGuestMovimientos(), "step $step: the copy opened")
          assertFalse(files.databaseFile(Dataset.Guest).length() == 0L)
          d.advance(10.minutes)
          assertEquals(calls, d.view.calls.size, "step $step: recovery called Drive")
          val epoch = d.session.epoch

          d.setNetwork(true)
          d.advance(10.minutes)

          assertErasedSilently(a, record, epoch, emptySet())
          assertTrue(driveA.syncFilesCreatedSince(auditBefore).isEmpty())
          assertEquals(1, driveA.createdMarkerIds.size)
          checkNoFailures()
        }
      }

  private companion object {
    const val CORRUPT_BYTES = 4_096
  }
}
