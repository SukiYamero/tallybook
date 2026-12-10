package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.AssociationStorage
import com.kurobello.tallybook.core.data.dataset.DatasetConvergence
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.ErasureGate
import com.kurobello.tallybook.core.data.dataset.GuestEraser
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.sync.ErasePlan
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The zero-upload property of an unfinished Google erasure, through the real controller, startup,
 * coordinators and association entry points, with a fake Drive that records every create. The app's
 * own resumer is off: what is under test is the block of the local marker, which holds for as long
 * as the erase is unfinished, not the resumer that finishes it.
 */
class ErasePendingSimTest {
  @Test
  fun `with the account marked nothing is uploaded and its dataset never opens again`() =
      runWorld(2) {
        val a = devices.first()
        a.autoResume = false
        associateFirst(Association.Move, guestMovimientos = 2)
        val subject = SIM_ACCOUNT.subject
        val datasetId = checkNotNull(a.retainedDataset()).id
        val repository = a.koin.get<RetainedDatasetRepository>()
        val gate = a.koin.get<ErasureGate>()
        val controller = a.koin.get<ActiveDatasetController>()
        a.insertMovimiento(9_000L, 5)
        val fromSeq = drive.audit.size

        // The confirmation: the gate first, then the marker, then the session closes.
        gate.hold(subject)
        a.background()
        assertEquals(
            Unit,
            (repository.markGoogleErasePending(subject, ErasePlan(setOf(datasetId), "marker-a"))
                    as DataOutcome.Success)
                .data,
        )
        controller.close()
        controller.ensureOpen(Dataset.Guest)
        gate.release(subject)
        advance(10.minutes)
        assertTrue(syncFilesSince(fromSeq).isEmpty(), "the ON_STOP flush created a file")

        a.restart()

        assertFalse(a.isGoogleOpen)
        assertEquals(
            TransitionState.Idle(StartupSelection.ErasePending(checkNotNull(a.retainedDataset()))),
            a.koin.get<DatasetTransitions>().state.value,
        )
        a.insertMovimiento(7_000L, 6)
        val storage = a.koin.get<AssociationStorage>()
        val guestBefore = (storage.captureGuest() as DataOutcome.Success).data

        a.foreground()
        a.background()
        a.setNetwork(false)
        a.setNetwork(true)
        a.advance(10.minutes)
        assertNull(a.association().createFromSeeds().await())
        assertNull(a.association().move().await())
        assertNull(a.association().join(datasetId).await())
        a.koin.get<DatasetConvergence>().converge(datasetId).await()
        a.koin.get<GuestEraser>().eraseIfBackedUp()
        a.restart()
        a.advance(10.minutes)

        assertTrue(syncFilesSince(fromSeq).isEmpty(), "a sync file was created for the account")
        assertFalse(a.isGoogleOpen)
        assertEquals(
            Dataset.Guest,
            (a.koin.get<ActiveDatasetController>().active.value as ActiveDataset.Open)
                .session
                .dataset,
        )
        val guestAfter =
            (a.koin.get<AssociationStorage>().captureGuest() as DataOutcome.Success).data
        assertEquals(guestBefore, guestAfter)
        assertTrue(guestAfter.isNotEmpty())
        checkNoFailures()
      }

  private fun SimWorld.syncFilesSince(seq: Int) =
      drive.audit.drop(seq).filterIsInstance<DriveEvent.Created>().filter { it.isSyncFile }
}
