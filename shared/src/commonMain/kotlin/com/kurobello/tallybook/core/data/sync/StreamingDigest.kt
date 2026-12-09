package com.kurobello.tallybook.core.data.sync

import okio.Buffer
import okio.HashingSink
import okio.blackholeSink

/** Incremental message digest: feed chunks with [update], read the lowercase hex with [hex]. */
interface StreamingDigest {
  fun update(bytes: ByteArray, offset: Int = 0, count: Int = bytes.size)

  /** Finalizes the digest; later calls return the same value and [update] then fails. */
  fun hex(): String
}

fun sha256Digest(): StreamingDigest = OkioStreamingDigest(HashingSink.sha256(blackholeSink()))

fun md5Digest(): StreamingDigest = OkioStreamingDigest(HashingSink.md5(blackholeSink()))

private class OkioStreamingDigest(private val hashing: HashingSink) : StreamingDigest {
  private var result: String? = null

  override fun update(bytes: ByteArray, offset: Int, count: Int) {
    check(result == null) { "Digest already finalized" }
    require(offset >= 0 && count >= 0 && offset + count <= bytes.size) {
      "Range out of bounds: offset=$offset count=$count size=${bytes.size}"
    }
    // Okio's HashingSink dereferences the head segment of the source, which an empty buffer lacks.
    if (count == 0) return
    val chunk = Buffer().write(bytes, offset, count)
    hashing.write(chunk, chunk.size)
  }

  // HashingSink.hash resets the underlying digest on the JVM, so the result is cached.
  override fun hex(): String = result ?: hashing.hash.hex().also { result = it }
}
