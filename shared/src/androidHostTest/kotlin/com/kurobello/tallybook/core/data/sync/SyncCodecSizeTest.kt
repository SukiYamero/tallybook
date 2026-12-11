package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import okio.Buffer
import okio.blackholeSink
import okio.buffer
import org.junit.Assume.assumeTrue

/**
 * Size, time and memory of a base at realistic scale. The default suite runs the 10k case; the 20k
 * and 50k cases run with `-Ptallybook.syncSizeFull`, which is the stage-exit run. Time and heap are
 * written to `build/reports/sync-codec-size.txt` and never asserted: the JVM makes them
 * nondeterministic.
 */
class SyncCodecSizeTest {
  private val codec = SyncCodec()

  @Test
  fun tenThousandMovimientosFitTheCapAndRoundTrip() {
    val run = measure(10_000)
    report(listOf(run))
    assertFits(run)
  }

  @Test
  fun sizeGrowsLinearlyAndFiftyThousandFitTheCap() {
    assumeTrue("Set -Ptallybook.syncSizeFull for the 20k and 50k cases", FULL_RUN)
    val runs = FULL_SIZES.map(::measure)
    report(runs)
    runs.forEach(::assertFits)
    runs.zipWithNext().forEach { (smaller, larger) ->
      val ratio = larger.bytesPerMovimiento / smaller.bytesPerMovimiento
      assertTrue(
          ratio in 1 / MAX_STEP_RATIO..MAX_STEP_RATIO,
          "${smaller.movimientos} to ${larger.movimientos}: per-movimiento size changed ${ratio}x",
      )
    }
  }

  @Test
  fun inflatedCapBoundsEverythingTheDecoderReads() {
    val envelope = SyncSizeDataset(2_000).envelope()
    val bytes = assertIs<SyncEncodeResult.Encoded>(codec.encode(envelope)).bytes
    val inflated = inflatedSize(bytes)

    val exact = SyncCodec(maxInflated = inflated)
    assertIs<SyncDecodeResult.Decoded>(exact.decode(bytes, expectationOf(envelope)))

    val oneShort = SyncCodec(maxInflated = inflated - 1)
    val failed = assertIs<SyncDecodeResult.Failed>(oneShort.decode(bytes, expectationOf(envelope)))
    assertEquals(SyncDecodeError.InflatedTooLarge, failed.error)
  }

  private fun measure(movimientos: Int): SizeRun {
    warmUp()
    val heapBefore = usedAfterGc()
    val envelope = SyncSizeDataset(movimientos).envelope()
    val baseline = usedAfterGc()
    val expected = expectationOf(envelope)

    val encodeStart = System.nanoTime()
    val encoded = assertIs<SyncEncodeResult.Encoded>(codec.encode(envelope), "Does not fit")
    val encodeNanos = System.nanoTime() - encodeStart

    val decodeStart = System.nanoTime()
    val decoded = codec.decode(encoded.bytes, expected.copy(sha256 = encoded.digests.sha256))
    val decodeNanos = System.nanoTime() - decodeStart
    assertEquals(envelope, assertIs<SyncDecodeResult.Decoded>(decoded).envelope)

    val encodePeak = peakAbove(baseline) { codec.encode(envelope) }
    val decodePeak = peakAbove(baseline) { codec.decode(encoded.bytes, expected) }
    return SizeRun(
        movimientos = movimientos,
        aggregates = envelope.aggregates.size,
        compressedBytes = encoded.bytes.size.toLong(),
        inflatedBytes = inflatedSize(encoded.bytes),
        encodeMillis = encodeNanos / NANOS_PER_MILLI,
        decodeMillis = decodeNanos / NANOS_PER_MILLI,
        datasetHeapBytes = baseline - heapBefore,
        encodePeakBytes = encodePeak,
        decodePeakBytes = decodePeak,
    )
  }

  private fun assertFits(run: SizeRun) {
    assertTrue(
        run.compressedBytes <= SyncCodec.DEFAULT_MAX_BYTES,
        "${run.movimientos} movimientos take ${run.compressedBytes} B, over the cap",
    )
  }

  private fun warmUp() {
    if (warmedUp) return
    val envelope = SyncSizeDataset(WARM_UP_MOVIMIENTOS).envelope()
    repeat(WARM_UP_ROUNDS) {
      val encoded = assertIs<SyncEncodeResult.Encoded>(codec.encode(envelope))
      codec.decode(encoded.bytes, expectationOf(envelope))
    }
    warmedUp = true
  }

  private fun expectationOf(envelope: SyncEnvelope) =
      SyncExpectation(envelope.ownerSubject, envelope.datasetId, sha256 = null)

  private fun inflatedSize(bytes: ByteArray): Long =
      inflating(Buffer().write(bytes), maxInflated = 1L shl 30).buffer().readAll(blackholeSink())

  private fun report(runs: List<SizeRun>) {
    val text = buildString {
      appendLine("movimientos  aggregates  compressed B  inflated B  B/mov  encode ms  decode ms")
      runs.forEach { appendLine(it.row()) }
      appendLine()
      appendLine("movimientos  dataset heap MiB  encode peak +MiB  decode peak +MiB")
      runs.forEach { appendLine(it.heapRow()) }
    }
    println(text)
    File(REPORT).apply { parentFile?.mkdirs() }.writeText(text)
  }

  private data class SizeRun(
      val movimientos: Int,
      val aggregates: Int,
      val compressedBytes: Long,
      val inflatedBytes: Long,
      val encodeMillis: Long,
      val decodeMillis: Long,
      val datasetHeapBytes: Long,
      val encodePeakBytes: Long,
      val decodePeakBytes: Long,
  ) {
    val bytesPerMovimiento: Double
      get() = compressedBytes.toDouble() / movimientos

    fun row() =
        "%11d  %10d  %12d  %10d  %5.1f  %9d  %9d"
            .format(
                movimientos,
                aggregates,
                compressedBytes,
                inflatedBytes,
                bytesPerMovimiento,
                encodeMillis,
                decodeMillis,
            )

    fun heapRow() =
        "%11d  %16.1f  %16.1f  %16.1f"
            .format(movimientos, mib(datasetHeapBytes), mib(encodePeakBytes), mib(decodePeakBytes))

    private fun mib(bytes: Long) = bytes / BYTES_PER_MIB
  }

  private companion object {
    val FULL_RUN = System.getProperty("tallybook.syncSizeFull") == "true"
    val FULL_SIZES = listOf(10_000, 20_000, 50_000)
    val REPORT = "build/reports/sync-codec-size.txt"
    const val MAX_STEP_RATIO = 2.5
    const val WARM_UP_MOVIMIENTOS = 2_000
    const val WARM_UP_ROUNDS = 2
    const val NANOS_PER_MILLI = 1_000_000L
    const val BYTES_PER_MIB = 1024.0 * 1024.0
    const val SAMPLE_INTERVAL_MILLIS = 20L

    var warmedUp = false

    fun usedAfterGc(): Long {
      repeat(2) { System.gc() }
      val runtime = Runtime.getRuntime()
      return runtime.totalMemory() - runtime.freeMemory()
    }

    /**
     * Peak live heap above [baseline] while [block] runs, sampled after a forced collection every
     * [SAMPLE_INTERVAL_MILLIS] ms so garbage does not count. A transient spike between two samples
     * can be missed, so this is a lower bound.
     */
    fun peakAbove(baseline: Long, block: () -> Unit): Long {
      val running = AtomicBoolean(true)
      val peak = AtomicLong(baseline)
      val sampler =
          thread(isDaemon = true) {
            while (running.get()) {
              peak.accumulateAndGet(usedAfterGc(), Math::max)
              Thread.sleep(SAMPLE_INTERVAL_MILLIS)
            }
          }
      try {
        block()
      } finally {
        running.set(false)
        sampler.join()
      }
      return peak.get() - baseline
    }
  }
}
