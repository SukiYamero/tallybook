package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Instant

private const val ERASED = "dataset-0"
private val ERASED_ID = checkNotNull(DatasetId.parse(ERASED))

private fun marker(named: Set<DatasetId>) =
    SyncFile.EraseMarker("marker-1", named, Instant.fromEpochMilliseconds(5), "Tablet")

/**
 * A dataset an erase marker names is absent from every cycle step: it is never merged or offered.
 */
class SyncCycleErasedListingTest {

  @Test
  fun `a lower dataset a marker names is not converged into`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.listedOnly += listedFile("lower-base", dataset = ERASED, kind = SyncFileKind.Base)
    h.audited.listedOnly += marker(setOf(ERASED_ID))

    assertIs<SyncStatus.UpToDate>(h.run())

    assertEquals(emptyList(), h.convergenceRequests)
    assertNull(h.stateStore.read()?.pause)
    assertEquals(0, h.audited.count("download"))
  }

  @Test
  fun `an unreadable base of an erased dataset does not raise a choice on the new one`() =
      withCycle { h ->
        h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
        h.audited.listedOnly +=
            SyncFile.Unreadable(
                "leftover",
                "missing:sha256",
                SyncFileKind.Base,
                datasetId = ERASED_ID,
            )

        assertEquals(SyncStatus.ChoiceRequired, h.run(), "Without the marker the base blocks")
        h.stateStore.clearPause()
        h.audited.listedOnly += marker(setOf(ERASED_ID))

        assertIs<SyncStatus.UpToDate>(h.run())
        assertNull(h.stateStore.read()?.pause)
      }

  @Test
  fun `a newer format file of an erased dataset does not ask for an update`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.listedOnly +=
        SyncFile.Unrecognized("newer", "change", formatVersion = 9, datasetId = ERASED_ID)

    assertEquals(SyncStatus.UpdateRequired, h.run(), "Without the marker the file blocks")
    h.stateStore.clearPause()
    h.audited.listedOnly += marker(setOf(ERASED_ID))

    assertIs<SyncStatus.UpToDate>(h.run())
    assertNull(h.stateStore.read()?.pause)
  }

  @Test
  fun `a corrupt marker pauses nothing and hides nothing`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.listedOnly += listedFile("lower-base", dataset = ERASED, kind = SyncFileKind.Base)
    h.audited.listedOnly += SyncFile.UnreadableMarker("corrupt", "invalid:idCount")

    assertEquals(SyncStatus.Converging, h.run(), "The lower dataset is still seen")

    assertNull(h.stateStore.read()?.pause)
  }

  @Test
  fun `a marker for another dataset leaves this one's files and uploads alone`() = withCycle { h ->
    h.fixture.write(movimientoAggregate("mov-1", ownStamp(1)))
    h.audited.listedOnly += marker(setOf(ERASED_ID))

    assertIs<SyncStatus.UpToDate>(h.run())

    assertEquals(listOf(SyncFileKind.Base), h.audited.createdKinds())
  }
}
