package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.sync.debug.PoisonKind
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private val FUTURE_OFFSET = 30.minutes

/**
 * Scenario 6: a file stamped thirty minutes ahead of Google's time is above the receive bound
 * ([StampBound.RECEIVE_TOLERANCE], fifteen minutes), so every device quarantines it and goes on;
 * the listing step releases it once Google's time is within the bound of its stamp, with no user
 * action.
 */
class DirectedPoisonTest {
  @Test
  fun `a future-stamped change is quarantined, blocks compaction and releases itself`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val plantedAt = drive.serverTime()
        val fromSeq = drive.audit.size

        val poison = scene.plant(a, PoisonKind.FutureStamp)
        listOf(a, b).forEach { run(it) { backUpNow() } }

        devices.forEach {
          assertEquals(QuarantineReason.FutureStamp, it.quarantineOf(poison), "device ${it.index}")
          assertNull(it.pauseCode(), "a quarantine is never a pause")
        }
        assertEquals(emptyList(), devices.map { futureTagOn(it.index) }.flatten())

        val own = scene.add(a, 1_000, 1)
        val ownStamps = ownStampsOf(a)
        assertTrue(
            ownStamps.all { it <= a.clock.trueNow() + 10.minutes },
            "an edit is stamped within the tolerance of Google's time, no clock jumped",
        )
        a.tuning.thresholds = EAGER_THRESHOLDS
        val later =
            List(3) { number ->
              scene.add(a, 2_000L + number, 2 + number).also {
                run(a) { backUpNow() }
                scene.advance(1.minutes)
              }
            }
        run(b) { backUpNow() }

        assertTrue(drive.hasFile(poison))
        assertEquals(
            emptyList(),
            drive.createdFrom(fromSeq).filter { it.properties.kind == SyncFileKind.Base },
            "no base while a quarantined file is listed",
        )
        assertEquals(emptyList(), drive.deletedFrom(fromSeq), "nothing is deleted meanwhile")
        assertTrue(b.liveMovimientos().keys.containsAll(later + own), "the other files apply")
        scene.invariants.assertHolds()

        val calls = b.view.calls.size
        run(b) { backUpNow() }
        assertTrue(
            "download:$poison" in b.view.calls.drop(calls),
            "Back up now fetches the quarantined file again",
        )
        assertEquals(QuarantineReason.FutureStamp, b.quarantineOf(poison), "and it stays set aside")

        advanceTo(plantedAt + FUTURE_OFFSET - StampBound.RECEIVE_TOLERANCE - 2.seconds)
        foregroundAll()
        settle()
        devices.forEach { assertEquals(QuarantineReason.FutureStamp, it.quarantineOf(poison)) }
        assertEquals(emptyList(), devices.map { futureTagOn(it.index) }.flatten())

        advanceTo(plantedAt + FUTURE_OFFSET - StampBound.RECEIVE_TOLERANCE)
        foregroundAll()
        advance(30.seconds)
        devices.forEach {
          assertNull(it.quarantineOf(poison), "device ${it.index} released it by itself")
          assertEquals(1, futureTagOn(it.index).size, "device ${it.index} applied it")
          assertNull(it.pauseCode())
        }
        // A device that applied a stamp this far ahead publishes again once Google's time is
        // within the tolerance of it.
        scene.advance(6.minutes)
        scene.check()
        checkNoFailures()
      }

  @Test
  fun `a future-stamped base is pending, never a choice, and the other files apply meanwhile`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val plantedAt = drive.serverTime()
        val tag = forgedEtiqueta("future-base-tag", forgedStamp(plantedAt, FUTURE_OFFSET))
        val poison = scene.forge(a, listOf(tag), forgedBaseInfo(listOf(tag)))

        listOf(a, b).forEach { run(it) { backUpNow() } }
        val edited = scene.add(a, 3_000, 3)
        run(a) { backUpNow() }
        run(b) { backUpNow() }

        devices.forEach {
          assertEquals(QuarantineReason.FutureStamp, it.quarantineOf(poison), "device ${it.index}")
          assertNull(it.pauseCode(), "no choice_required for a base that is only early")
        }
        assertEquals(3_000L, b.liveMovimientos()[edited], "the other files apply meanwhile")

        advanceTo(plantedAt + FUTURE_OFFSET - StampBound.RECEIVE_TOLERANCE)
        foregroundAll()
        advance(30.seconds)
        devices.forEach {
          assertNull(it.quarantineOf(poison), "device ${it.index}")
          assertNull(it.pauseCode())
          assertTrue(
              aggregates(it.index).any { row -> (row.root as? EtiquetaRow)?.id == tag.key.id },
              "device ${it.index} applied the released base",
          )
        }
        scene.advance(6.minutes)
        scene.check()
        checkNoFailures()
      }

  @Test
  fun `a compaction folding a released row at the edge of the receive bound passes`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val plantedAt = drive.serverTime()
        val tag = forgedEtiqueta("folded-tag", forgedStamp(plantedAt, FUTURE_OFFSET))
        val poison = scene.forge(a, listOf(tag))
        val fromSeq = drive.audit.size
        a.tuning.thresholds = EAGER_THRESHOLDS
        repeat(3) { number ->
          scene.add(a, 4_000L + number, 4 + number)
          run(a) { backUpNow() }
          scene.advance(1.minutes)
        }
        run(b) { backUpNow() }
        assertEquals(QuarantineReason.FutureStamp, a.quarantineOf(poison))

        advanceTo(plantedAt + FUTURE_OFFSET - StampBound.RECEIVE_TOLERANCE)
        foregroundAll()
        settle()

        val base =
            drive.createdFrom(fromSeq).single {
              it.device == a.index && it.properties.kind == SyncFileKind.Base
            }
        val folded = DriveReader(drive).envelope(base).aggregates.single { it.key == tag.key }.stamp
        val ahead = Instant.fromEpochMilliseconds(folded.epochMillis) - base.serverTime
        assertTrue(
            ahead in 12.minutes..StampBound.RECEIVE_TOLERANCE,
            "the base republishes a received row $ahead ahead of Google's time",
        )
        // The final compaction writes a row, which a device that applied this stamp may only
        // publish once Google's time is within the tolerance of it.
        scene.advance(6.minutes)
        scene.check()
        checkNoFailures()
      }

  @Test
  fun `a stamp just inside the tolerance is applied at once`() =
      runWorld(2) {
        joinedPair()
        val scene = Scene(this)
        val (a, b) = devices
        val inside = forgedEtiqueta("inside-tag", forgedStamp(a.clock.trueNow(), 14.minutes))
        scene.forge(a, listOf(inside))

        listOf(a, b).forEach { run(it) { backUpNow() } }

        devices.forEach {
          assertTrue(
              it.stateStore().quarantined().isEmpty(),
              "device ${it.index} set nothing aside",
          )
          assertTrue(
              aggregates(it.index).any { row -> (row.root as? EtiquetaRow)?.id == inside.key.id },
              "device ${it.index} applied it",
          )
        }
        val edited = scene.add(a, 5_000, 5)
        run(a) { backUpNow() }
        assertEquals(1, a.stateStore().outboxSize(), "the edit waits for Google's time to pass it")
        assertNull(b.liveMovimientos()[edited])
        advance(5.minutes)
        run(a) { backUpNow() }
        run(b) { backUpNow() }
        assertEquals(5_000L, b.liveMovimientos()[edited], "and is published once the time has come")
        scene.check()
        checkNoFailures()
      }

  private fun SimWorld.futureTagOn(index: Int): List<String> =
      aggregates(index)
          .map { it.root }
          .filterIsInstance<EtiquetaRow>()
          .map { it.id }
          .filter { it.startsWith("debug-future-") }

  private fun SimWorld.ownStampsOf(device: SimDevice) =
      aggregates(device.index)
          .filter { it.stamp.value.endsWith(device.identity.node) }
          .map { Instant.fromEpochMilliseconds(it.stamp.epochMillis) }

  /** Moves everyone's clock forward to the virtual instant [target] (Google's time). */
  private suspend fun SimWorld.advanceTo(target: Instant) {
    val now = devices.first().clock.trueNow()
    check(target >= now) { "$target is already in the past" }
    advance(target - now)
  }
}
