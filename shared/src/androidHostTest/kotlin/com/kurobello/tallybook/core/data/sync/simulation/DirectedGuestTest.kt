package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.GuestClaim
import com.kurobello.tallybook.core.data.dataset.RetainedDatasetRepository
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.flow.first

/** An installation that is none of the world's: what an Auto Backup restore leaves in a guest. */
private const val OLD_NODE = "0123456789abcdef"

/**
 * Scenario 13: guest rows that carry another installation's stamps (an Auto Backup restore) are
 * published by the joining device in its first change file; the guest is erased only after that
 * file is acknowledged, and the other device receives the rows.
 */
class DirectedGuestTest {
  @Test
  fun `guest rows of an old installation are published before the guest is erased`() =
      runWorld(2) {
        val scene = Scene(this)
        associateFirst(Association.Move, guestMovimientos = 1)
        val (first, joiner) = devices
        joiner.boot()
        val guestIds = List(2) { joiner.insertMovimiento(7_000L + it, 10 + it) }
        joiner.restampGuestRows(OLD_NODE)
        joiner.linkAccount()
        val offer = joiner.inspect()
        assertIs<AssociationInspection.Join>(offer)

        val created = joiner.suspendAt(SyncCheckpoint.AfterCreate, 1)
        val acknowledged = joiner.suspendAt(SyncCheckpoint.AfterAcknowledge, 1)
        val joined = joiner.association().join(offer.datasetId)
        assertTrue(joined.await() != null, "the join succeeded")
        joiner.settleUntil("the joined dataset opens") { joiner.isGoogleOpen }
        assertTrue(joiner.guestPendingErase(), "the guest waits to be erased")
        joiner.foreground()
        val fromSeq = drive.audit.size

        joiner.advanceUntilHeld(created)
        assertTrue(joiner.guestPendingErase(), "the file is created but not acknowledged yet")
        created.release()
        joiner.advanceUntilHeld(acknowledged)
        val firstChange =
            drive
                .createdFrom(fromSeq)
                .first { it.device == joiner.index }
                .also { assertEquals(SyncFileKind.Change, it.properties.kind) }
        val published = DriveReader(drive).envelope(firstChange).aggregates
        val oldStamped = published.filter { it.stamp.value.endsWith(OLD_NODE) }.map { it.key.id }
        assertTrue(
            oldStamped.containsAll(guestIds),
            "the old-node rows are in the first change file",
        )
        assertTrue(joiner.guestPendingErase(), "acknowledged but the cycle is not over")

        acknowledged.release()
        advance(2.minutes)
        assertTrue(
            !joiner.guestPendingErase(),
            "the guest is erased once its rows are acknowledged",
        )
        run(first) { backUpNow() }
        guestIds.forEach { assertTrue(it in first.liveMovimientos(), "device 0 received $it") }
        scene.writes.log(joiner.index, published.filter { it.stamp.value.endsWith(OLD_NODE) })
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  /**
   * Gives every gasto of the open (guest) dataset a stamp of [node], as a restored backup would.
   */
  private fun SimDevice.restampGuestRows(node: String) {
    val database = inSession<TallybookDatabase>()
    database.selectAllAggregates().forEach { aggregate ->
      val row = aggregate.root as? MovimientoRow ?: return@forEach
      val stamp = ChangeStamp.of(clock.trueNow().toEpochMilliseconds() - 60_000, 0, node)
      database.upsertAggregateRaw(
          SyncAggregate.of(row.copy(updatedAt = stamp.value), aggregate.children)
      )
    }
  }

  private suspend fun SimDevice.guestPendingErase(): Boolean =
      (koin.get<RetainedDatasetRepository>().state.first() as? DataOutcome.Success)
          ?.data
          ?.claimed
          ?.guestClaim == GuestClaim.Moved
}
