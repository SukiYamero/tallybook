package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.time.Instant

/** What a base adds to the envelope: the files it includes, the bases it replaces and its hash. */
data class SyncBaseInfo(
    val manifest: List<String>,
    val supersedes: List<String>,
    val contentHash: String,
) {
  init {
    require(manifest.size == manifest.toSet().size) { "Manifest holds a repeated file ID" }
    require(supersedes.size <= MAX_SUPERSEDES) { "A base supersedes at most $MAX_SUPERSEDES bases" }
    require(supersedes.size == supersedes.toSet().size) { "Supersedes holds a repeated base ID" }
    require(CONTENT_HASH_FORMAT.matches(contentHash)) { "contentHash must be 64 lowercase hex" }
  }

  companion object {
    /** Drive stores the superseded bases as `sup0`..`sup7`. */
    const val MAX_SUPERSEDES = 8

    private val CONTENT_HASH_FORMAT = Regex("[0-9a-f]{64}")
  }
}

/**
 * The payload of one sync file, base or change. [aggregates] are strictly ascending by key, the
 * order every writer produces and [CanonicalContent] hashes in. [createdAt] is for display only.
 */
data class SyncEnvelope(
    val schemaVersion: Int,
    val datasetId: DatasetId,
    val ownerSubject: String,
    val node: String,
    val createdAt: Instant,
    val aggregates: List<SyncAggregate>,
    val base: SyncBaseInfo? = null,
) {
  init {
    require(aggregates.zipWithNext().all { (a, b) -> a.key < b.key }) {
      "Aggregates must be strictly ascending by key"
    }
  }

  val kind: SyncFileKind
    get() = if (base == null) SyncFileKind.Change else SyncFileKind.Base

  // The subject identifies a person and must not reach logs through the data-class default.
  override fun toString(): String =
      "SyncEnvelope(kind=$kind, dataset=$datasetId, aggregates=${aggregates.size})"
}
