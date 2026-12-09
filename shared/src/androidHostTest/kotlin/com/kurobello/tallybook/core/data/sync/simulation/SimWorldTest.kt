package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.network.google.GoogleApiError
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.runBlocking

private const val LOWER = "a0a0a0a0-0000"
private const val HIGHER = "b0b0b0b0-0000"

class SimWorldTest {
  @Test
  fun `a joined device and the first one see each other's edits and hash alike`() =
      runWorld(2) {
        associateFirst(Association.Move, guestMovimientos = 2)
        val first = this[0]
        val second = this[1]

        join(1, guestMovimientos = 1)
        settleToIdle("the join")

        assertEquals(3, first.liveMovimientos().size, "the guest rows of both phones")
        assertEquals(first.liveMovimientos(), second.liveMovimientos())

        val added = first.insertMovimiento(5_000, 9)
        advance(2.minutes)
        settleToIdle("an edit on device 0")
        assertEquals(5_000L, second.liveMovimientos()[added])

        second.editMovimiento(added, 7_000, 9)
        advance(2.minutes)
        settleToIdle("an edit on device 1")
        assertEquals(7_000L, first.liveMovimientos()[added])

        val hashes = localHashes()
        assertEquals(1, hashes.toSet().size, "both hashes are equal: $hashes")
        assertEquals(hashes.first(), driveHash())
        checkNoFailures()
      }

  @Test
  fun `a third device joins and every edit reaches all three`() =
      runWorld(3) {
        associateFirst(Association.Seeds)
        join(1)
        join(2, guestMovimientos = 1)

        val ids = devices.map { it.insertMovimiento(1_000L * (it.index + 1), it.index + 1) }
        advance(2.minutes)
        settleToIdle("an edit on every device")
        devices[1].deleteMovimiento(ids[0])
        devices[2].editMovimiento(ids[1], 9_999, 2)
        advance(2.minutes)
        settleToIdle("a delete and an edit")

        devices.forEach { device ->
          val live = device.liveMovimientos()
          assertEquals(null, live[ids[0]], "device ${device.index} still holds the deleted gasto")
          assertEquals(9_999L, live[ids[1]], "device ${device.index}")
          assertEquals(3_000L, live[ids[2]], "device ${device.index}")
        }
        val hashes = localHashes()
        assertEquals(1, hashes.toSet().size, "the three hashes are equal: $hashes")
        assertEquals(hashes.first(), driveHash())
        assertEquals(setOf(0, 1, 2), drive.audit.map { it.device }.toSet(), "every device wrote")
        checkNoFailures()
      }

  @Test
  fun `two devices that race to create end on the lower dataset when device 0 holds it`() =
      raceEndsOnTheLowerDataset(lowerOnDevice = 0)

  @Test
  fun `two devices that race to create end on the lower dataset when device 1 holds it`() =
      raceEndsOnTheLowerDataset(lowerOnDevice = 1)

  @Test
  fun `a device whose listing lags still misses a file another device already sees`() =
      runWorld(2) {
        associateFirst(Association.Seeds)
        join(1)
        settleToIdle("the join")
        val first = this[0]
        val second = this[1]

        first.view.createLag = LAG
        val added = second.insertMovimiento(4_000)
        second.backUpNow()
        first.backUpNow()

        assertEquals(null, first.liveMovimientos()[added], "device 0's listing is stale")
        assertTrue(drive.audit.any { it is DriveEvent.Created && it.device == 1 })

        repeat(LAG + 1) {
          first.backUpNow()
          first.advance(10.seconds)
        }
        assertEquals(4_000L, first.liveMovimientos()[added], "the file is listed in the end")
        settleToIdle("the lag")
        assertEquals(1, localHashes().toSet().size)
        checkNoFailures()
      }

  @Test
  fun `a fault or an outage of one device does not touch another`() =
      runWorld(2) {
        associateFirst(Association.Seeds)
        join(1)
        settleToIdle("the join")
        val first = this[0]
        val second = this[1]

        second.setNetwork(false)
        val offline = second.insertMovimiento(2_000)
        val online = first.insertMovimiento(3_000)
        first.backUpNow()
        second.backUpNow()

        assertTrue(drive.audit.any { it is DriveEvent.Created && it.device == 0 })
        assertTrue(drive.audit.none { it is DriveEvent.Created && it.device == 1 })
        assertEquals(null, second.liveMovimientos()[online], "the offline device cannot hear of it")

        second.setNetwork(true)
        drive.failNext(
            device = 0,
            op = DriveOp.Create,
            fault = DriveFault.Fail(GoogleApiError.Transient),
        )
        val outageFaults = drive.injected.values.sum()
        val failing = first.insertMovimiento(5_000)
        val healthy = second.insertMovimiento(6_000)
        second.backUpNow()
        assertEquals(
            outageFaults,
            drive.injected.values.sum(),
            "device 1 met a fault: ${drive.injected}",
        )
        first.backUpNow()
        assertEquals(outageFaults + 1, drive.injected.values.sum(), "device 0 met its fault")

        settleToIdle("the faults")
        val expected =
            mapOf(offline to 2_000L, online to 3_000L, failing to 5_000L, healthy to 6_000L)
        devices.forEach { assertEquals(expected, it.liveMovimientos(), "device ${it.index}") }
        assertEquals(1, localHashes().toSet().size)
        checkNoFailures()
      }

  @Test
  fun `the dataset IDs go out in the order given and the inspection's placeholder uses none`() =
      runBlocking {
        val ids = SimDatasetIds(LOWER, HIGHER)

        val placeholder = ids.forInspection { ids.next() }

        assertEquals(DatasetId.parse("inspection-placeholder"), placeholder)
        assertEquals(listOf(LOWER, HIGHER, "a-dataset-0001"), List(3) { ids.next().value })
        assertEquals(listOf(LOWER, HIGHER, "a-dataset-0001"), ids.issued.map { it.value })
      }

  @Test
  fun `a seeded world replays byte for byte`() {
    val first = playSmokeWorld(REPLAY_SEED)
    val again = playSmokeWorld(REPLAY_SEED)

    assertEquals(first.log, again.log)
    assertEquals(first.datasetIds, again.datasetIds)
    assertEquals(first.driveHistory, again.driveHistory)
    assertEquals(first.hash, again.hash)
    assertTrue(first.driveHistory.isNotEmpty())
  }

  @Test
  fun `every seeded world converges its devices on the merge of Drive`() {
    seeds().forEach { seed ->
      val played = playSmokeWorld(seed)
      assertEquals(1, played.hashes.toSet().size, "seed $seed: ${played.hashes}")
      assertEquals(played.hashes.first(), played.hash, "seed $seed: Drive and the devices differ")
    }
  }

  private fun seeds(): List<Long> =
      System.getProperty("tallybook.simWorldSeed")?.toLongOrNull()?.let { listOf(it) }
          ?: (1L..(System.getProperty("tallybook.simWorldSeeds")?.toLongOrNull() ?: DEFAULT_SEEDS))
              .toList()

  private fun raceEndsOnTheLowerDataset(lowerOnDevice: Int) {
    val ids =
        if (lowerOnDevice == 0) listOf(listOf(LOWER), listOf(HIGHER))
        else listOf(listOf(HIGHER), listOf(LOWER))
    runWorld(2, datasetIds = ids) {
      associateBoth(guestMovimientos = 1)
      val created = datasetIdsOpen()
      assertEquals(ids.map { checkNotNull(DatasetId.parse(it.single())) }, created.values.toList())
      val winner = checkNotNull(DatasetId.parse(LOWER))

      foregroundAll()
      advance(2.minutes)
      foregroundAll()
      settleToIdle("the convergence")

      assertEquals(mapOf(0 to winner, 1 to winner), datasetIdsOpen())
      assertEquals(
          listOf(winner, winner),
          devices.map { it.retainedDataset()?.id },
          "one retained dataset",
      )
      val rows = devices.map { it.liveMovimientos().keys }
      assertEquals(2, rows.first().size, "the rows of both phones: ${rows.first()}")
      assertEquals(rows[0], rows[1])
      assertTrue(devices.all { it.datasetIds.issued.size == 1 }, "each device created one dataset")
      val hashes = localHashes()
      assertEquals(1, hashes.toSet().size, "both hashes are equal: $hashes")
      checkNoFailures()
    }
  }
}

private const val LAG = 6
private const val DEFAULT_SEEDS = 20L
private const val REPLAY_SEED = 7L
private const val SMOKE_STEPS = 14

/** What a smoke world ended with: everything a replay of its seed must repeat. */
private class SmokeWorld(
    val log: String,
    val datasetIds: List<List<String>>,
    val driveHistory: String,
    val hashes: List<String>,
    val hash: String,
)

/**
 * A short seeded life of two or three devices: device 0 onboards, the others join, then edits,
 * deletions and waits fall on random devices before everything settles.
 */
private fun playSmokeWorld(seed: Long): SmokeWorld {
  val random = Random(seed)
  val deviceCount = 2 + random.nextInt(2)
  return runWorld(deviceCount, seed = seed) {
    val writes = WriteLog()
    associateFirst(
        if (random.nextBoolean()) Association.Move else Association.Seeds,
        guestMovimientos = random.nextInt(0, 3),
    )
    (1 until deviceCount).forEach { join(it, guestMovimientos = random.nextInt(0, 2)) }
    writes.recordAll(this)
    repeat(SMOKE_STEPS) {
      val device = devices[random.nextInt(deviceCount)]
      val live = device.liveMovimientos().keys.sorted()
      val minor = random.nextLong(1, 100_000)
      when (random.nextInt(10)) {
        in 0..3 -> device.insertMovimiento(minor, random.nextInt(1, 28))
        in 4..5 ->
            live.ifEmpty { null }?.let { device.editMovimiento(it[random.nextInt(it.size)], minor) }
        6 -> live.ifEmpty { null }?.let { device.deleteMovimiento(it[random.nextInt(it.size)]) }
        7 -> device.backUpNow()
        8 -> device.foreground()
        else -> Unit
      }
      writes.record(device)
      advance(listOf(2.seconds, 40.seconds, 3.minutes, 8.minutes)[random.nextInt(4)])
      writes.recordAll(this)
    }
    WorldInvariants(this, writes).check()
    SmokeWorld(
        log.text(),
        devices.map { device -> device.datasetIds.issued.map { it.value } },
        driveHistory(),
        localHashes(),
        driveHash(),
    )
  }
}
