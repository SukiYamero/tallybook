package com.kurobello.tallybook.core.data.sync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class CompressionInteropTest {

  @Test
  fun `platform gzip input stream decodes our output`() {
    listOf(0, 1, 100, 3 * 1024 * 1024 + 5).forEach { size ->
      val data = pseudoRandomBytes(size, seed = size)
      val decoded = GZIPInputStream(ByteArrayInputStream(compress(data))).use { it.readBytes() }
      assertContentEquals(data, decoded)
    }
  }

  @Test
  fun `inflating decodes platform gzip output`() {
    listOf(0, 1, 100, 3 * 1024 * 1024 + 5).forEach { size ->
      val data = pseudoRandomBytes(size, seed = size + 1)
      val platformGzip =
          ByteArrayOutputStream().also { out -> GZIPOutputStream(out).use { it.write(data) } }
      assertContentEquals(data, decompress(platformGzip.toByteArray(), maxInflated = size.toLong()))
    }
  }

  @Test
  fun `digests equal java message digest`() {
    val data = pseudoRandomBytes(1_234_567, seed = 5)
    mapOf(::sha256Digest to "SHA-256", ::md5Digest to "MD5").forEach { (factory, algorithm) ->
      val expected =
          MessageDigest.getInstance(algorithm).digest(data).joinToString("") { "%02x".format(it) }
      assertEquals(expected, factory().apply { update(data) }.hex())
    }
  }
}
