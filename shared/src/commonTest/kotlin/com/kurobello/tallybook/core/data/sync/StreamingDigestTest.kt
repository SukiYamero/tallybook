package com.kurobello.tallybook.core.data.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class StreamingDigestTest {

  @Test
  fun sha256KnownAnswers() {
    assertEquals(
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        sha256Digest().hex(),
    )
    assertEquals(
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        sha256Digest().apply { update("abc".encodeToByteArray()) }.hex(),
    )
    assertEquals(
        "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1",
        sha256Digest()
            .apply {
              update("abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq".encodeToByteArray())
            }
            .hex(),
    )
  }

  @Test
  fun md5KnownAnswers() {
    assertEquals("d41d8cd98f00b204e9800998ecf8427e", md5Digest().hex())
    assertEquals(
        "900150983cd24fb0d6963f7d28e17f72",
        md5Digest().apply { update("abc".encodeToByteArray()) }.hex(),
    )
    assertEquals(
        "57edf4a22be3c955ac49da2e2107b67a",
        md5Digest()
            .apply {
              update(
                  "12345678901234567890123456789012345678901234567890123456789012345678901234567890"
                      .encodeToByteArray()
              )
            }
            .hex(),
    )
  }

  @Test
  fun millionAsInChunksMatchesTheKnownAnswer() {
    val digest = sha256Digest()
    val chunk = ByteArray(10_000) { 'a'.code.toByte() }
    repeat(100) { digest.update(chunk) }
    assertEquals("cdc76e5c9914fb9281a1c7e284d73e67f1809a48a497200e046d39ccc7112cd0", digest.hex())
  }

  @Test
  fun streamingInOddChunksEqualsOneShot() {
    val data = pseudoRandomBytes(300_001, seed = 7)
    listOf(::sha256Digest, ::md5Digest).forEach { factory ->
      val oneShot = factory().apply { update(data) }.hex()
      val chunked = factory()
      var offset = 0
      var step = 1
      while (offset < data.size) {
        val count = minOf(step, data.size - offset)
        chunked.update(data, offset, count)
        offset += count
        step = step * 3 + 1
      }
      assertEquals(oneShot, chunked.hex())
    }
  }

  @Test
  fun updateHonorsOffsetAndCount() {
    val bytes = "xxabcxx".encodeToByteArray()
    assertEquals(
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        sha256Digest().apply { update(bytes, offset = 2, count = 3) }.hex(),
    )
  }

  @Test
  fun anEmptyUpdateChangesNothing() {
    val digest = sha256Digest()
    digest.update(ByteArray(0))
    digest.update("abc".encodeToByteArray(), offset = 1, count = 0)
    digest.update("abc".encodeToByteArray())
    assertEquals(
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        digest.hex(),
    )
  }

  @Test
  fun hexIsStableAndFinalizes() {
    val digest = sha256Digest().apply { update("abc".encodeToByteArray()) }
    assertEquals(digest.hex(), digest.hex())
    assertFailsWith<IllegalStateException> { digest.update(byteArrayOf(1)) }
  }

  @Test
  fun updateRejectsBadRanges() {
    val digest = md5Digest()
    assertFailsWith<IllegalArgumentException> { digest.update(ByteArray(2), offset = 1, count = 2) }
    assertFailsWith<IllegalArgumentException> {
      digest.update(ByteArray(2), offset = -1, count = 1)
    }
  }
}

internal fun pseudoRandomBytes(size: Int, seed: Int): ByteArray {
  var state = seed
  return ByteArray(size) {
    state = state * 1_103_515_245 + 12_345
    (state ushr 16).toByte()
  }
}
