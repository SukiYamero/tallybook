package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.GoogleDataErasure
import com.kurobello.tallybook.core.data.occurrenceMovimientoId
import com.kurobello.tallybook.core.data.sync.SyncCoordinator
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.OccurrenceResult
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.datetime.LocalDate

/**
 * Scenarios 4, 5, 7 and 9: a device that was away, clocks that are wrong, an erased and rejoined
 * phone, and one occurrence confirmed twice.
 */
class DirectedDevicesTest {
  @Test
  fun `a device that returns after three compactions applies the current base and merges its edit`() =
      runWorld(3) {
        associateFirst(Association.Seeds)
        join(1)
        join(2)
        settleToIdle("the joins")
        devices.forEach { it.tuning.thresholds = QUIET_THRESHOLDS }
        val scene = Scene(this)
        val (a, b, c) = devices
        val shared = scene.add(a, 1_000, 1)
        devices.forEach { run(it) { backUpNow() } }
        devices.forEach { run(it) { backUpNow() } }
        val applied = c.stateStore().appliedFiles().keys.toSet()
        assertTrue(applied.isNotEmpty(), "the returning device applied files before leaving")
        c.setNetwork(false)

        val carried = scene.add(c, 2_000, 2)
        scene.advance(2.minutes)
        scene.edit(a, shared, 1_500, 1)
        scene.advance(2.minutes)
        scene.edit(c, shared, 1_700, 1)
        devices.take(2).forEach { it.tuning.thresholds = EAGER_THRESHOLDS }
        val owners = listOf(a, b, a)
        owners.forEachIndexed { round, device ->
          repeat(3) { number ->
            scene.editAndSync(device, 10_000L + round * 10 + number, 3 + number)
            scene.advance(1.minutes)
          }
          run(b) { backUpNow() }
          run(a) { backUpNow() }
        }
        assertEquals(
            emptySet(),
            applied.filter { drive.hasFile(it) }.toSet(),
            "every file the offline device ever applied is gone from Drive",
        )

        c.setNetwork(true)
        run(c) { backUpNow() }
        settleToIdle("the return")

        devices.forEach { device ->
          assertTrue(carried in device.liveMovimientos(), "device ${device.index} has the row")
        }
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `concurrent edits with clocks nine minutes apart end on the later stamp in any upload order`() {
    for (firstUploads in listOf(0, 1)) {
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val row = scene.add(a, 1_000, 1)
        devices.forEach { run(it) { backUpNow() } }
        devices.forEach { run(it) { backUpNow() } }

        a.clock.skew = 9.minutes
        b.clock.skew = (-9).minutes
        scene.edit(a, row, 1_111, 1)
        scene.edit(b, row, 2_222, 1)
        listOf(devices[firstUploads], devices[1 - firstUploads]).forEach { run(it) { backUpNow() } }
        a.clock.skew = Duration.ZERO
        b.clock.skew = Duration.ZERO
        settleToIdle("the concurrent edits")

        devices.forEach {
          assertEquals(1_111L, it.liveMovimientos()[row], "upload order $firstUploads, ${it.index}")
        }
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }
    }
  }

  @Test
  fun `a clock twelve minutes ahead publishes nothing and its edits beat the other's once fixed`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val row = scene.add(a, 1_000, 1)
        devices.forEach { run(it) { backUpNow() } }
        devices.forEach { run(it) { backUpNow() } }
        val fromSeq = drive.audit.size

        a.clock.skew = 12.minutes
        scene.edit(a, row, 5_555, 1)
        val extra = scene.add(a, 6_000, 6)
        run(a) { backUpNow() }
        assertIs<SyncStatus.CheckDate>(a.inSession<SyncCoordinator>().status.value)
        assertEquals(emptyList(), drive.createdFrom(fromSeq).filter { it.device == a.index })
        scene.edit(b, row, 7_777, 1)
        run(b) { backUpNow() }

        a.clock.skew = Duration.ZERO
        run(a) { backUpNow() }
        settleToIdle("the clock is right again")
        scene.advance(1.minutes)

        devices.forEach {
          assertEquals(5_555L, it.liveMovimientos()[row], "the restamped edit wins on ${it.index}")
          assertEquals(6_000L, it.liveMovimientos()[extra])
        }
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `a phone that erased its Google data and rejoined keeps a clock above what it published`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        b.clock.skew = 5.minutes
        val row = scene.add(b, 1_000, 1)
        run(b) { backUpNow() }
        val earlier = stampOf(1, row)
        b.clock.skew = Duration.ZERO
        settleToIdle("the first edit")
        val fromSeq = drive.audit.size

        assertTrue(b.koin.get<GoogleDataErasure>().erase().await() != null, "the erase finished")
        b.settleUntil("the guest opens") { b.isBooted && !b.isGoogleOpen }
        val offer = b.inspect()
        assertIs<AssociationInspection.Join>(offer)
        assertTrue(b.association().join(offer.datasetId).await() != null, "the join finished")
        b.settleUntil("the dataset opens") { b.isGoogleOpen }
        b.foreground()
        scene.advance(2.minutes)
        settleToIdle("the rejoin")

        assertEquals(
            emptyList(),
            drive.createdFrom(fromSeq).filter { it.device == b.index },
            "nothing it already published is published again",
        )
        assertEquals(1_000L, b.liveMovimientos()[row], "it downloaded its own earlier rows")
        scene.assertConverged()
        scene.edit(b, row, 2_000, 1)
        assertTrue(stampOf(1, row) > earlier, "the new stamp is above the earlier one")
        run(b) { backUpNow() }
        run(a) { backUpNow() }
        assertEquals(2_000L, a.liveMovimientos()[row])
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  @Test
  fun `an occurrence confirmed on two devices is one movimiento, and a skip loses to a confirm`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val template = a.newRecurrencia()
        devices.forEach { run(it) { backUpNow() } }
        devices.forEach { run(it) { backUpNow() } }
        b.setNetwork(false)
        a.setNetwork(false)

        val first = a.confirmOccurrence(template.id, 5_000)
        val second = b.confirmOccurrence(template.id, 5_500)
        assertIs<OccurrenceResult.Done>(first)
        assertIs<OccurrenceResult.Done>(second)
        scene.writes.confirmed(template.id, template.fechaAncla, FIRST_OCCURRENCE)
        val occurrence = occurrenceMovimientoId(template.id, template.fechaAncla, FIRST_OCCURRENCE)
        scene.writes.recordAll(this)
        a.setNetwork(true)
        b.setNetwork(true)
        settleToIdle("the double confirm")

        devices.forEach { device ->
          val rows =
              aggregates(device.index)
                  .map { it.root }
                  .filterIsInstance<MovimientoRow>()
                  .filter { it.id == occurrence && it.deletedAt == null }
          assertEquals(1, rows.size, "one movimiento for the occurrence on ${device.index}")
        }
        scene.check()
        scene.assertConverged()

        val other = a.newRecurrencia()
        devices.forEach { run(it) { backUpNow() } }
        devices.forEach { run(it) { backUpNow() } }
        a.setNetwork(false)
        b.setNetwork(false)
        assertIs<OccurrenceResult.Done>(a.skipOccurrence(other.id))
        assertIs<OccurrenceResult.Done>(b.confirmOccurrence(other.id, 4_000))
        scene.writes.confirmed(other.id, other.fechaAncla, FIRST_OCCURRENCE)
        scene.writes.recordAll(this)
        a.setNetwork(true)
        b.setNetwork(true)
        settleToIdle("the skip and the confirm")

        val paid = occurrenceMovimientoId(other.id, other.fechaAncla, FIRST_OCCURRENCE)
        devices.forEach {
          assertTrue(paid in liveMovimientoIds(it.index), "Pagado stays on ${it.index}")
        }
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  /**
   * Accepted under last-writer-wins: a device whose template is behind confirms an occurrence the
   * others already confirmed, and its template write, the newest, wins everywhere. The occurrence
   * after it shows pending again; nothing is duplicated or lost, and confirming it is one more
   * `AlreadyConfirmed` that only moves the schedule.
   */
  @Test
  fun `a stale offline confirm moves the template back without duplicating an occurrence`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val template = a.newRecurrencia()
        repeat(2) { devices.forEach { run(it) { backUpNow() } } }
        b.setNetwork(false)

        val first = templateOf(a.index, template.id).proximaFecha
        assertIs<OccurrenceResult.Done>(a.confirmDue(this, template.id, 5_000))
        val second = templateOf(a.index, template.id).proximaFecha
        assertIs<OccurrenceResult.Done>(a.confirmDue(this, template.id, 5_100))
        val third = templateOf(a.index, template.id).proximaFecha
        listOf(first, second).forEach {
          scene.writes.confirmed(template.id, template.fechaAncla, LocalDate.parse(it))
        }
        scene.writes.recordAll(this)
        run(a) { backUpNow() }
        scene.advance(1.minutes)

        assertEquals(first, templateOf(b.index, template.id).proximaFecha, "B's template is stale")
        // Done, not AlreadyConfirmed: B cannot see the movimiento yet, and both derive the same id.
        assertIs<OccurrenceResult.Done>(b.confirmDue(this, template.id, 5_500))
        scene.writes.recordAll(this)
        b.setNetwork(true)
        settleToIdle("the reconnection")

        devices.forEach { device ->
          assertEquals(
              second,
              templateOf(device.index, template.id).proximaFecha,
              "the template of device ${device.index} is at the second occurrence",
          )
          val live =
              aggregates(device.index)
                  .map { it.root }
                  .filterIsInstance<MovimientoRow>()
                  .filter { it.recurrenciaId == template.id && it.deletedAt == null }
          assertEquals(
              listOf("2026-01-10", first, second),
              live.map { it.fecha }.sorted(),
              "the seed movimiento and one per occurrence on device ${device.index}",
          )
        }
        scene.check()
        scene.assertConverged()

        assertEquals(OccurrenceResult.AlreadyConfirmed, a.confirmDue(this, template.id, 5_200))
        assertEquals(third, templateOf(a.index, template.id).proximaFecha, "and it moves on")
        scene.writes.recordAll(this)
        settleToIdle("the second confirm")
        devices.forEach { run(it) { backUpNow() } }
        devices.forEach { device ->
          assertEquals(third, templateOf(device.index, template.id).proximaFecha)
          assertEquals(
              3,
              aggregates(device.index)
                  .map { it.root }
                  .filterIsInstance<MovimientoRow>()
                  .count { it.recurrenciaId == template.id && it.deletedAt == null },
          )
        }
        scene.check()
        scene.assertConverged()
        checkNoFailures()
      }

  private fun SimWorld.templateOf(index: Int, id: String): RecurrenciaRow =
      aggregates(index).map { it.root }.filterIsInstance<RecurrenciaRow>().single { it.id == id }

  /** Confirms the occurrence the template is due on, as the Recurrentes screen does. */
  private suspend fun SimDevice.confirmDue(
      world: SimWorld,
      id: String,
      minor: Long,
  ): OccurrenceResult =
      confirmOccurrenceOf(id, LocalDate.parse(world.templateOf(index, id).proximaFecha), minor)

  private fun SimWorld.stampOf(index: Int, movimiento: String): ChangeStamp =
      aggregates(index).first { it.root is MovimientoRow && it.root.id == movimiento }.stamp
}
