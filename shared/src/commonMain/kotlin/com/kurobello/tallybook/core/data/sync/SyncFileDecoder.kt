package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncTables
import kotlin.time.Instant
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import okio.Buffer
import okio.BufferedSource
import okio.IOException
import okio.buffer

/** An envelope and the decompressed size of the file it was read from. */
internal class DecodedFile(val envelope: SyncEnvelope, val inflatedBytes: Long)

/**
 * Reads a sync file as a stream of lines, checking each stage before the next one costs anything.
 * Every failure leaves as a [SyncDecodeFailure].
 */
internal class SyncFileDecoder(
    private val maxBytes: Long,
    private val maxInflated: Long,
    private val currentSchemaVersion: Int,
) {
  private val json = Json

  fun decode(bytes: ByteArray, expected: SyncExpectation): DecodedFile {
    if (bytes.size > maxBytes) fail(SyncDecodeError.FileTooLarge)
    if (expected.sha256 != null && sha256Digest().updateAll(bytes).hex() != expected.sha256) {
      fail(SyncDecodeError.DigestMismatch)
    }
    val inflated = inflating(Buffer().write(bytes), maxInflated)
    return try {
      val envelope = inflated.buffer().closing { readEnvelope(it, expected) }
      DecodedFile(envelope, inflated.total)
    } catch (_: InflatedSizeExceededException) {
      fail(SyncDecodeError.InflatedTooLarge)
    } catch (_: IOException) {
      fail(SyncDecodeError.BadCompression)
    }
  }

  private fun readEnvelope(source: BufferedSource, expected: SyncExpectation): SyncEnvelope {
    val header = readHeader(source.readFileLine(), expected)
    val base = header.baseInfo()
    val aggregates = mutableListOf<SyncAggregate>()
    val counts = mutableMapOf<String, Int>()
    var previous: AggregateKey? = null
    while (true) {
      val line = source.readFileLine() ?: break
      val aggregate = SyncAggregateReader.read(line)
      if (previous != null && previous >= aggregate.key) fail(SyncDecodeError.KeyOrder)
      previous = aggregate.key
      aggregates += aggregate
      counts.countRows(aggregate)
    }
    if (header.counts.filterValues { it != 0 } != counts) fail(SyncDecodeError.CountMismatch)
    if (base != null && base.contentHash != CanonicalContent.hash(aggregates.asSequence())) {
      fail(SyncDecodeError.ContentHashMismatch)
    }
    return SyncEnvelope(
        schemaVersion = header.schemaVersion,
        datasetId = DatasetId.parse(header.datasetId) ?: fail(SyncDecodeError.Malformed),
        ownerSubject = header.ownerSubject,
        node = header.node,
        createdAt = parseInstant(header.createdAt),
        aggregates = aggregates,
        base = base,
    )
  }

  private fun readHeader(line: String?, expected: SyncExpectation): SyncFileHeader {
    val element =
        SyncAggregateReader.parse(line ?: fail(SyncDecodeError.Malformed)) as? JsonObject
            ?: fail(SyncDecodeError.Malformed)
    if (element["format"]?.string() != SyncFileFormat.NAME) fail(SyncDecodeError.UnknownFormat)
    checkVersion(element["formatVersion"], SyncFileFormat.VERSION)
    checkVersion(element["schemaVersion"], currentSchemaVersion)
    val header =
        try {
          json.decodeFromJsonElement(SyncFileHeader.serializer(), element)
        } catch (_: SerializationException) {
          fail(SyncDecodeError.Malformed)
        }
    if (header.ownerSubject != expected.ownerSubject) fail(SyncDecodeError.WrongOwner)
    if (header.datasetId != expected.datasetId.value) fail(SyncDecodeError.WrongDataset)
    if (header.counts.keys.any { SyncTables.byName(it) == null }) fail(SyncDecodeError.Malformed)
    return header
  }

  private fun checkVersion(element: JsonElement?, supported: Int) {
    val version = (element as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
    when {
      version == null || version < 1 -> fail(SyncDecodeError.Malformed)
      version > supported -> fail(SyncDecodeError.UpdateRequired)
    }
  }

  private fun SyncFileHeader.baseInfo(): SyncBaseInfo? {
    val fileKind = SyncFileKind.fromWireName(kind) ?: fail(SyncDecodeError.Malformed)
    val hasBaseFields = manifest != null || supersedes != null || contentHash != null
    if (fileKind == SyncFileKind.Change) {
      if (hasBaseFields) fail(SyncDecodeError.Malformed)
      return null
    }
    return try {
      SyncBaseInfo(
          manifest = manifest ?: fail(SyncDecodeError.Malformed),
          supersedes = supersedes ?: fail(SyncDecodeError.Malformed),
          contentHash = contentHash ?: fail(SyncDecodeError.Malformed),
      )
    } catch (_: IllegalArgumentException) {
      fail(SyncDecodeError.Malformed)
    }
  }

  private fun parseInstant(text: String): Instant =
      try {
        Instant.parse(text)
      } catch (_: IllegalArgumentException) {
        fail(SyncDecodeError.InvalidDate)
      }

  private fun JsonElement.string(): String? =
      (this as? JsonPrimitive)?.takeIf { it.isString }?.content
}
