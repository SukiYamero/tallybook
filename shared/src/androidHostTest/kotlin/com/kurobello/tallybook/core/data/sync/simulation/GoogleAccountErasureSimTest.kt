package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.AppStartupUiState
import com.kurobello.tallybook.AppStartupViewModel
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.data.dataset.ErasureOutcome
import com.kurobello.tallybook.core.data.dataset.GuestUserDataSource
import com.kurobello.tallybook.core.data.dataset.LocalDataBed
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.ErasureSteps
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.di.ScopeQualifier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import org.koin.core.qualifier.named

/**
 * The Google erasure through the production graph over files, a real coordinator and the fake
 * Drive. The crash and block matrix is the next task's; these are the smoke paths that prove the
 * graph is wired and the order holds.
 */
class GoogleAccountErasureSimTest {
  @Test
  fun `a dirty linked dataset is erased from Drive and the phone, session first`() =
      runWorld(2) {
        associateFirst(Association.Move, guestMovimientos = 2)
        val a = devices.first()
        val owner = checkNotNull(a.retainedDataset())
        val bed = LocalDataBed(a.dataDirectory)
        bed.saveCopy(owner)
        a.insertMovimiento(9_000L, 5)
        assertTrue(drive.files.isNotEmpty())
        val fromSeq = drive.audit.size
        var openAtFirstDelete: Boolean? = null
        drive.onCall(DriveOp.Delete, 1) { openAtFirstDelete = a.isGoogleOpen }

        val outcome = a.erase()
        a.advance(10.minutes)

        assertEquals(ErasureOutcome.Erased, outcome)
        assertEquals(false, openAtFirstDelete, "the owner's session was still open at the delete")
        drive.account(SIM_ACCOUNT.subject).assertDriveHoldsOnlyMarkers(setOf(owner.id))
        assertTrue(syncFilesSince(fromSeq).isEmpty(), "a sync file was created")
        assertFalse(bed.exists(owner))
        assertTrue(bed.copiesOf(SIM_ACCOUNT.subject).isEmpty())
        assertWelcome(a)
        assertFalse(a.koin.get<ErasureGate>().isHeld(SIM_ACCOUNT.subject))
        checkNoFailures()
      }

  @Test
  fun `an ON_STOP flush after the confirmation publishes nothing`() =
      runWorld(2) {
        associateFirst(Association.Move, guestMovimientos = 2)
        val a = devices.first()
        val owner = checkNotNull(a.retainedDataset())
        a.insertMovimiento(7_000L, 6)
        val fromSeq = drive.audit.size
        val held = a.suspendAt(ErasureSteps.checkpoint(ErasureSteps.Persisted), 1)
        val outcomes = mutableListOf<ErasureOutcome?>()
        val run = launch(a) { outcomes += erase() }

        a.advanceUntilHeld(held)
        assertTrue(a.koin.get<ErasureGate>().isHeld(SIM_ACCOUNT.subject))
        assertTrue(a.isGoogleOpen)
        a.background()
        a.foreground()
        a.setNetwork(false)
        a.setNetwork(true)
        a.advance(5.minutes)
        assertTrue(syncFilesSince(fromSeq).isEmpty(), "a flush published while the gate held")
        held.release()
        advance(10.minutes)
        run.join()

        assertEquals(listOf<ErasureOutcome?>(ErasureOutcome.Erased), outcomes)
        assertTrue(syncFilesSince(fromSeq).isEmpty(), "a sync file was created")
        drive.account(SIM_ACCOUNT.subject).assertDriveHoldsOnlyMarkers(setOf(owner.id))
        checkNoFailures()
      }

  @Test
  fun `a kill after the local half restarts on the welcome screen over an empty guest`() =
      listOf(ErasureSteps.RecordCleared, ErasureSteps.SignedOut).forEach { step ->
        runWorld(2) {
          associateFirst(Association.Move, guestMovimientos = 2)
          val a = devices.first()
          val fromSeq = drive.audit.size
          val point = ErasureSteps.checkpoint(step)
          val held = a.suspendAt(point, 1)
          a.arm(KillPlan(point, 1))
          val outcomes = mutableListOf<ErasureOutcome?>()
          val run = launch(a) { outcomes += erase() }
          a.advanceUntilHeld(held)
          val callsAtKill = drive.calls.size
          held.release()
          advance(1.minutes)
          run.join()

          assertEquals(listOf<ErasureOutcome?>(null), outcomes, "step $step")
          assertEquals(listOf<SyncCheckpoint>(point), a.kills)
          assertWelcome(a)
          a.restart()
          a.advance(10.minutes)
          assertWelcome(a)
          assertEquals(callsAtKill, drive.calls.size, "step $step: recovery called Drive")
          assertTrue(syncFilesSince(fromSeq).isEmpty(), "step $step: a sync file was created")
          checkNoFailures()
        }
      }

  private suspend fun assertWelcome(device: SimDevice) {
    val koin = device.koin
    assertEquals(
        DataOutcome.Success(AccountLink.Undecided),
        koin.get<AccountLinkRepository>().link.first(),
    )
    val retained = koin.get<RetainedDatasetRepository>()
    assertEquals(DataOutcome.Success(null), retained.signOutPending.first())
    assertTrue((retained.state.first() as DataOutcome.Success).data.records.isEmpty())
    assertEquals(
        TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)),
        koin.get<DatasetTransitions>().state.value,
    )
    assertFalse(device.isGoogleOpen)
    assertEquals(Dataset.Guest, device.session.dataset)
    assertEquals(DataOutcome.Success(false), koin.get<GuestUserDataSource>().hasUserData())
    val startup =
        AppStartupViewModel(
            koin.get<ActiveDatasetController>(),
            koin.get<AccountLinkRepository>(),
            koin.get<CoroutineScope>(named(ScopeQualifier.APPLICATION)),
        )
    device.settle()
    assertEquals(AppStartupUiState.Onboarding, startup.uiState.value)
  }

  private fun SimWorld.syncFilesSince(seq: Int) =
      drive.audit.drop(seq).filterIsInstance<DriveEvent.Created>().filter { it.isSyncFile }
}
