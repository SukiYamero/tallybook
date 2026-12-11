package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFile
import kotlin.test.assertIs
import kotlin.time.Instant

/**
 * Another installation of the same account: it encodes envelopes through the production codec and
 * "uploads" them to the fake Drive, returning the listing entry a device would see.
 */
internal class ForeignWriter(
    private val remote: AuditedRemote,
    private val codec: SyncCodec = SyncCodec(),
    private val datasetId: DatasetId = CYCLE_OWNER.id,
    private val ownerSubject: String = CYCLE_OWNER.subject,
    private val node: String = FOREIGN_NODE,
) {
  private val createdAt = Instant.fromEpochMilliseconds(1_767_261_600_000)

  fun change(id: String, vararg aggregates: SyncAggregate): SyncFile.Recognized =
      upload(id, envelope(aggregates.toList(), base = null))

  fun base(
      id: String,
      aggregates: List<SyncAggregate>,
      manifest: List<String> = emptyList(),
      supersedes: List<String> = emptyList(),
  ): SyncFile.Recognized =
      upload(
          id,
          envelope(
              aggregates,
              SyncBaseInfo(
                  manifest = manifest,
                  supersedes = supersedes,
                  contentHash = CanonicalContent.hash(aggregates.sortedBy { it.key }.asSequence()),
              ),
          ),
      )

  /** Stores [envelope] as it is, so a test can bend any field of it. */
  fun upload(id: String, envelope: SyncEnvelope): SyncFile.Recognized {
    val encoded = assertIs<SyncEncodeResult.Encoded>(codec.encode(envelope))
    val base = envelope.base
    val file =
        StoredFile(
            SyncFileProperties(
                kind = envelope.kind,
                datasetId = envelope.datasetId,
                node = envelope.node,
                formatVersion = SyncFileFormat.VERSION,
                sha256 = encoded.digests.sha256,
                contentHash = base?.contentHash,
                manifestSha256 = base?.let { manifestDigest(it.manifest) },
                supersedes = base?.supersedes.orEmpty(),
            ),
            encoded.bytes,
        )
    remote.stored[id] = file
    return remote.describe(id, file)
  }

  fun envelope(aggregates: List<SyncAggregate>, base: SyncBaseInfo?): SyncEnvelope =
      SyncEnvelope(
          schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
          datasetId = datasetId,
          ownerSubject = ownerSubject,
          node = node,
          createdAt = createdAt,
          aggregates = aggregates.sortedBy { it.key },
          base = base,
      )
}
