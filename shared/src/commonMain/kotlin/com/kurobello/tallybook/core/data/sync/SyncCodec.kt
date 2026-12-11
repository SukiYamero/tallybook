package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CorreccionFraseRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaEtiquetaRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncRow
import com.kurobello.tallybook.core.model.sync.SyncTables
import com.kurobello.tallybook.core.model.sync.TransferenciaRow
import kotlinx.serialization.json.Json
import okio.BufferedSink
import okio.buffer

/** What a decoded file must belong to: the account, the dataset and, when known, its SHA-256. */
data class SyncExpectation(
    val ownerSubject: String,
    val datasetId: DatasetId,
    val sha256: String?,
)

sealed interface SyncEncodeResult {
  /** [bytes] are the exact stored file; [digests] describe them. */
  class Encoded(val bytes: ByteArray, val digests: Digests) : SyncEncodeResult

  /** The compressed file would be [bytes] long, over the cap. */
  data class TooLarge(val bytes: Long) : SyncEncodeResult

  /** The produced bytes failed to decode as the envelope that went in. */
  data class NotRestorable(val reason: SyncDecodeError) : SyncEncodeResult
}

sealed interface SyncDecodeResult {
  /** [inflatedBytes] is the file's decompressed size: what a caller holding it must budget for. */
  data class Decoded(val envelope: SyncEnvelope, val inflatedBytes: Long = 0) : SyncDecodeResult

  data class Failed(val error: SyncDecodeError) : SyncDecodeResult
}

/**
 * Why a file did not decode. Names the reason only, never content. [code] is a stable diagnostic
 * value, safe to report.
 */
enum class SyncDecodeError(val code: String) {
  FileTooLarge("file_too_large"),
  DigestMismatch("digest_mismatch"),
  BadCompression("bad_compression"),
  InflatedTooLarge("inflated_too_large"),
  Malformed("malformed"),
  UnknownFormat("unknown_format"),

  /** A newer app wrote it: a newer format or schema version, or a value this app does not know. */
  UpdateRequired("update_required"),
  WrongOwner("wrong_owner"),
  WrongDataset("wrong_dataset"),
  CountMismatch("count_mismatch"),
  KeyOrder("key_order"),
  InvalidValue("invalid_value"),
  InvalidStamp("invalid_stamp"),
  InvalidDate("invalid_date"),
  ContentHashMismatch("content_hash_mismatch"),
}

/**
 * Encodes envelopes to verifiable compressed bytes and decodes only what the database would accept,
 * so a corrupt, foreign or future payload never reaches a write.
 *
 * [maxBytes] caps the compressed file, [maxInflated] its decompressed size, and
 * [currentSchemaVersion] is the newest schema this app can read.
 */
class SyncCodec(
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val maxInflated: Long = DEFAULT_MAX_INFLATED,
    private val currentSchemaVersion: Int = CURRENT_SCHEMA_VERSION,
) {
  private val decoder = SyncFileDecoder(maxBytes, maxInflated, currentSchemaVersion)

  /**
   * Streams the rows through gzip and decodes the result once, so bytes that could not be restored
   * come back as [SyncEncodeResult.NotRestorable] and never leave this call.
   */
  fun encode(envelope: SyncEnvelope): SyncEncodeResult {
    val output = CappedSink(maxBytes)
    gzip(output).buffer().closing { writeFile(it, envelope) }
    if (output.total > maxBytes) return SyncEncodeResult.TooLarge(output.total)
    val bytes = output.buffer.readByteArray()
    val digests =
        Digests(
            sha256 = sha256Digest().updateAll(bytes).hex(),
            md5 = md5Digest().updateAll(bytes).hex(),
            size = bytes.size.toLong(),
        )
    val expectation = SyncExpectation(envelope.ownerSubject, envelope.datasetId, digests.sha256)
    return when (val decoded = decode(bytes, expectation)) {
      is SyncDecodeResult.Failed -> SyncEncodeResult.NotRestorable(decoded.error)
      is SyncDecodeResult.Decoded ->
          if (decoded.envelope == envelope) SyncEncodeResult.Encoded(bytes, digests)
          else SyncEncodeResult.NotRestorable(SyncDecodeError.Malformed)
    }
  }

  /** Never throws: every failure is a [SyncDecodeResult.Failed] naming its kind. */
  fun decode(bytes: ByteArray, expected: SyncExpectation): SyncDecodeResult =
      try {
        decoder.decode(bytes, expected).let {
          SyncDecodeResult.Decoded(it.envelope, it.inflatedBytes)
        }
      } catch (failure: SyncDecodeFailure) {
        SyncDecodeResult.Failed(failure.error)
      }

  private fun writeFile(sink: BufferedSink, envelope: SyncEnvelope) {
    val counts = SyncTables.all.associate { it.name to 0 }.toMutableMap()
    for (aggregate in envelope.aggregates) {
      counts.countRows(aggregate)
    }
    val base = envelope.base
    val header =
        SyncFileHeader(
            format = SyncFileFormat.NAME,
            formatVersion = SyncFileFormat.VERSION,
            schemaVersion = envelope.schemaVersion,
            kind = envelope.kind.wireName,
            datasetId = envelope.datasetId.value,
            ownerSubject = envelope.ownerSubject,
            node = envelope.node,
            createdAt = envelope.createdAt.toString(),
            counts = counts,
            manifest = base?.manifest,
            supersedes = base?.supersedes,
            contentHash = base?.contentHash,
        )
    sink.writeUtf8(json.encodeToString(SyncFileHeader.serializer(), header)).writeByte(NEWLINE)
    for (aggregate in envelope.aggregates) {
      writeAggregate(sink, aggregate)
      sink.writeByte(NEWLINE)
    }
  }

  private fun writeAggregate(sink: BufferedSink, aggregate: SyncAggregate) {
    sink.writeUtf8("{\"table\":\"").writeUtf8(aggregate.key.table).writeUtf8("\",\"root\":")
    sink.writeUtf8(rowJson(aggregate.root)).writeUtf8(",\"children\":[")
    aggregate.children.forEachIndexed { index, child ->
      if (index > 0) sink.writeByte(','.code)
      sink.writeUtf8("{\"table\":\"").writeUtf8(child.key.table).writeUtf8("\",\"row\":")
      sink.writeUtf8(rowJson(child)).writeByte('}'.code)
    }
    sink.writeUtf8("]}")
  }

  private fun rowJson(row: SyncRow): String =
      when (row) {
        is MovimientoRow -> json.encodeToString(MovimientoRow.serializer(), row)
        is MovimientoEtiquetaRow -> json.encodeToString(MovimientoEtiquetaRow.serializer(), row)
        is CategoriaRow -> json.encodeToString(CategoriaRow.serializer(), row)
        is EtiquetaRow -> json.encodeToString(EtiquetaRow.serializer(), row)
        is CuentaRow -> json.encodeToString(CuentaRow.serializer(), row)
        is TransferenciaRow -> json.encodeToString(TransferenciaRow.serializer(), row)
        is RecurrenciaRow -> json.encodeToString(RecurrenciaRow.serializer(), row)
        is RecurrenciaEtiquetaRow -> json.encodeToString(RecurrenciaEtiquetaRow.serializer(), row)
        is PresupuestoRow -> json.encodeToString(PresupuestoRow.serializer(), row)
        is CorreccionFraseRow -> json.encodeToString(CorreccionFraseRow.serializer(), row)
        is DatasetPreferenceRow -> json.encodeToString(DatasetPreferenceRow.serializer(), row)
      }

  companion object {
    /** Drive's multipart limit is 5 MB; the margin leaves room for the request metadata. */
    const val DEFAULT_MAX_BYTES: Long = 5_000_000L - 64 * 1024

    /** Bounds what a hostile or corrupt stream can make the decoder inflate. */
    const val DEFAULT_MAX_INFLATED: Long = 64L * 1024 * 1024

    val CURRENT_SCHEMA_VERSION: Int = TallybookDatabase.Schema.version.toInt()

    private const val NEWLINE = '\n'.code
    private val json = Json
  }
}
