package com.kurobello.tallybook.core.data.sync

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import okio.Buffer
import okio.IOException
import okio.buffer

class CompressionTest {

  @Test fun emptyInputRoundTrips() = assertRoundTrip(ByteArray(0))

  @Test fun smallInputRoundTrips() = assertRoundTrip("hello tallybook".encodeToByteArray())

  @Test
  fun multiMebibyteIncompressibleInputRoundTrips() =
      assertRoundTrip(pseudoRandomBytes(5 * 1024 * 1024 + 13, seed = 42))

  @Test
  fun multiMebibyteCompressibleInputRoundTripsAndShrinks() {
    val data = ByteArray(6 * 1024 * 1024) { (it % 251).toByte() }
    val compressed = compress(data)
    assertTrue(compressed.size < data.size / 10)
    assertContentEquals(data, decompress(compressed, data.size.toLong()))
  }

  @Test
  fun outputIsRealGzip() {
    val compressed = compress("abc".encodeToByteArray())
    assertEquals(0x1f, compressed[0].toInt() and 0xff)
    assertEquals(0x8b, compressed[1].toInt() and 0xff)
    assertEquals(8, compressed[2].toInt())
  }

  @Test
  fun inputExactlyAtTheCapPasses() {
    val data = pseudoRandomBytes(10_000, seed = 3)
    assertContentEquals(data, decompress(compress(data), maxInflated = data.size.toLong()))
  }

  @Test
  fun inputPastTheCapFails() {
    val data = ByteArray(5 * 1024 * 1024)
    val failure =
        assertFailsWith<InflatedSizeExceededException> {
          decompress(compress(data), maxInflated = 1024)
        }
    assertEquals(1024, failure.maxInflated)
  }

  @Test
  fun zeroCapRejectsAnyContentButAllowsEmpty() {
    assertContentEquals(ByteArray(0), decompress(compress(ByteArray(0)), maxInflated = 0))
    assertFailsWith<InflatedSizeExceededException> {
      decompress(compress(byteArrayOf(1)), maxInflated = 0)
    }
  }

  @Test
  fun corruptStreamFailsWithIoException() {
    val compressed = compress(pseudoRandomBytes(50_000, seed = 9))
    compressed[compressed.size - 6] = (compressed[compressed.size - 6].toInt() xor 0x55).toByte()
    assertFailsWith<IOException> { decompress(compressed, maxInflated = 1L shl 20) }
  }

  @Test
  fun truncatedStreamFailsWithIoException() {
    val compressed = compress(pseudoRandomBytes(50_000, seed = 11))
    assertFailsWith<IOException> {
      decompress(compressed.copyOf(compressed.size / 2), maxInflated = 1L shl 20)
    }
  }

  @Test
  fun notGzipFailsWithIoException() {
    assertFailsWith<IOException> {
      decompress("plain text, not gzip".encodeToByteArray(), maxInflated = 1L shl 20)
    }
  }

  private fun assertRoundTrip(data: ByteArray) {
    assertContentEquals(data, decompress(compress(data), maxInflated = data.size.toLong()))
  }
}

internal fun compress(data: ByteArray): ByteArray {
  val out = Buffer()
  val sink = gzip(out).buffer()
  sink.write(data)
  sink.close()
  return out.readByteArray()
}

internal fun decompress(compressed: ByteArray, maxInflated: Long): ByteArray {
  val source = inflating(Buffer().write(compressed), maxInflated).buffer()
  try {
    return source.readByteArray()
  } finally {
    source.close()
  }
}
