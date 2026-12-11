package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.AuditedRemote
import com.kurobello.tallybook.core.data.sync.FOREIGN_NODE
import com.kurobello.tallybook.core.data.sync.ForeignWriter
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.foreignStamp
import com.kurobello.tallybook.core.data.sync.movimientoAggregate
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo

private val NEWER_SCHEMA = SyncCodec.CURRENT_SCHEMA_VERSION + 1

/**
 * Another device of the account that runs a newer app: its files keep the sync-file format this app
 * reads, but their database schema is one this app does not know.
 */
internal fun newerAppWriter(
    remote: AuditedRemote,
    id: DatasetId = DRIVE_DATASET.id,
    subject: String = DRIVE_DATASET.subject,
) = ForeignWriter(remote, SyncCodec(currentSchemaVersion = NEWER_SCHEMA), id, subject, FOREIGN_NODE)

internal fun ForeignWriter.newerSchemaBase(id: String, aggregates: List<SyncAggregate>) {
  val base =
      SyncBaseInfo(
          manifest = emptyList(),
          supersedes = emptyList(),
          contentHash = CanonicalContent.hash(aggregates.sortedBy { it.key }.asSequence()),
      )
  upload(id, envelope(aggregates, base).copy(schemaVersion = NEWER_SCHEMA))
}

internal fun ForeignWriter.newerSchemaChange(id: String, vararg aggregates: SyncAggregate) {
  upload(id, envelope(aggregates.toList(), base = null).copy(schemaVersion = NEWER_SCHEMA))
}

/** The account's dataset as a newer app left it: a base this app cannot read. */
internal fun ForeignWriter.newerSchemaDataset() {
  newerSchemaBase(DRIVE_BASE, listOf(movimientoAggregate("mov-drive", foreignStamp(10))))
}
