package com.kurobello.tallybook.core.data.sync

import okio.Buffer
import okio.GzipSource
import okio.IOException
import okio.Sink
import okio.Source
import okio.Timeout
import okio.gzip

/** Thrown by [gunzip] when the decompressed stream outgrows its cap. */
class InflatedSizeExceededException(val maxInflated: Long) :
    IOException("Inflated size exceeds $maxInflated bytes")

/**
 * Wraps [sink] so everything written is gzip-compressed into it. Closing the returned sink writes
 * the gzip trailer and closes [sink]; without that close the output is truncated.
 */
fun gzip(sink: Sink): Sink = sink.gzip()

/**
 * Wraps [source] so reads yield the decompressed bytes of a gzip stream. Reading past [maxInflated]
 * decompressed bytes throws [InflatedSizeExceededException], which bounds memory and disk use
 * against hostile or corrupt input; malformed gzip surfaces as an [IOException].
 */
fun gunzip(source: Source, maxInflated: Long): Source = inflating(source, maxInflated)

/** [gunzip] that also tells how many decompressed bytes were read so far. */
internal fun inflating(source: Source, maxInflated: Long): CappedSource {
  require(maxInflated >= 0) { "maxInflated must be >= 0" }
  return CappedSource(GzipSource(source), maxInflated)
}

internal class CappedSource(private val delegate: Source, private val maxInflated: Long) : Source {
  var total = 0L
    private set

  override fun read(sink: Buffer, byteCount: Long): Long {
    require(byteCount >= 0) { "byteCount < 0: $byteCount" }
    // One byte past the cap is requested so a stream of exactly maxInflated bytes still passes.
    val allowed = minOf(byteCount, maxInflated - total + 1)
    val read = delegate.read(sink, allowed)
    if (read > 0) {
      total += read
      if (total > maxInflated) throw InflatedSizeExceededException(maxInflated)
    }
    return read
  }

  override fun timeout(): Timeout = delegate.timeout()

  override fun close() = delegate.close()
}
