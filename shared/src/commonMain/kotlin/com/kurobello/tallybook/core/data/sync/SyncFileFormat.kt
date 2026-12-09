package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncAggregate
import kotlinx.serialization.Serializable
import okio.Buffer
import okio.BufferedSource
import okio.Closeable
import okio.Sink
import okio.Timeout

/**
 * A sync file is gzip-compressed JSON Lines in UTF-8: one header object, then one line per
 * aggregate in key order (the shape [com.kurobello.tallybook.core.model.sync.CanonicalContent]
 * hashes). Every value is escaped, so a raw newline only ends a line, which lets both directions
 * stream without ever holding the whole JSON text.
 */
internal object SyncFileFormat {
  const val NAME = "tallybook.sync"

  /** Bumped by any change to the file layout or to the synced data an older app would drop. */
  const val VERSION = 1

  // Header and aggregate lines are far smaller; the bound only stops a newline-less hostile stream.
  const val MAX_LINE_BYTES = 8L * 1024 * 1024
}

/** The first line of a sync file. */
@Serializable
internal data class SyncFileHeader(
    val format: String,
    val formatVersion: Int,
    val schemaVersion: Int,
    val kind: String,
    val datasetId: String,
    val ownerSubject: String,
    val node: String,
    val createdAt: String,
    val counts: Map<String, Int>,
    val manifest: List<String>? = null,
    val supersedes: List<String>? = null,
    val contentHash: String? = null,
)

/** Control flow inside decoding: carries the typed error out of nested helpers. */
internal class SyncDecodeFailure(val error: SyncDecodeError) : Exception(error.code)

internal fun fail(error: SyncDecodeError): Nothing = throw SyncDecodeFailure(error)

/**
 * The next line without its `\n`, or `null` at a clean end. A final line missing its newline or a
 * line over [SyncFileFormat.MAX_LINE_BYTES] is a malformed file.
 */
internal fun BufferedSource.readFileLine(): String? {
  if (exhausted()) return null
  val end = indexOf('\n'.code.toByte(), 0, SyncFileFormat.MAX_LINE_BYTES + 1)
  if (end < 0) fail(SyncDecodeError.Malformed)
  return readUtf8(end).also { skip(1) }
}

/**
 * Keeps up to [limit] bytes and counts all of them, so an oversized file reports its real size
 * while memory stays bounded by the cap.
 */
internal class CappedSink(private val limit: Long) : Sink {
  val buffer = Buffer()
  var total = 0L
    private set

  override fun write(source: Buffer, byteCount: Long) {
    if (total + byteCount <= limit) buffer.write(source, byteCount) else source.skip(byteCount)
    total += byteCount
  }

  override fun flush() = Unit

  override fun timeout(): Timeout = Timeout.NONE

  override fun close() = Unit
}

private const val DIGEST_CHUNK = 64 * 1024

internal fun StreamingDigest.updateAll(bytes: ByteArray): StreamingDigest = also {
  var offset = 0
  while (offset < bytes.size) {
    val count = minOf(DIGEST_CHUNK, bytes.size - offset)
    update(bytes, offset, count)
    offset += count
  }
}

/** `use` for okio resources: kotlin.io's version is JVM-only. */
internal inline fun <T : Closeable, R> T.closing(block: (T) -> R): R =
    try {
      block(this)
    } finally {
      close()
    }

/** Adds the rows of [aggregate], root and children, to a per-table tally. */
internal fun MutableMap<String, Int>.countRows(aggregate: SyncAggregate) {
  for (key in listOf(aggregate.key) + aggregate.children.map { it.key }) {
    this[key.table] = (this[key.table] ?: 0) + 1
  }
}
