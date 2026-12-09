package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncEncodeResult
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.andThen
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Keeps this phone's rows inside the app, as an encoded base of [owner]'s dataset, before they are
 * replaced. The codec decodes what it encoded once, so a copy that could not be restored is never
 * reported as kept.
 */
@Suppress("LongParameterList")
internal class CopyProtector(
    private val owner: Dataset.Google,
    private val codec: SyncCodec,
    private val store: ProtectedCopyStore,
    private val installation: InstallationIdRepository,
    private val clock: Clock,
    private val dispatcher: CoroutineDispatcher,
    private val failures: DataFailureReporter,
) {
  /** `false` when [aggregates] could not be encoded within the file cap or could not be written. */
  suspend fun protect(aggregates: List<SyncAggregate>): Boolean {
    val now = clock.now()
    val saved = installation.nodeId().andThen { node -> save(aggregates, node, now) }
    if (saved is DataOutcome.Failure) failures.onFailure(DataOperation.SYNC_CHOICE, saved.error)
    return saved is DataOutcome.Success
  }

  private suspend fun save(
      aggregates: List<SyncAggregate>,
      node: String,
      now: Instant,
  ): DataOutcome<ProtectedCopy.Owned> =
      when (
          val encoded = withContext(dispatcher) { codec.encode(envelope(aggregates, node, now)) }
      ) {
        is SyncEncodeResult.Encoded -> store.save(owner, encoded.bytes, now)
        else -> DataOutcome.Failure(DataError.InvalidInput("The copy cannot be encoded"))
      }

  private fun envelope(aggregates: List<SyncAggregate>, node: String, now: Instant): SyncEnvelope =
      SyncEnvelope(
          schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
          datasetId = owner.id,
          ownerSubject = owner.subject,
          node = node,
          createdAt = now,
          aggregates = aggregates,
          base =
              SyncBaseInfo(
                  manifest = emptyList(),
                  supersedes = emptyList(),
                  contentHash = CanonicalContent.hash(aggregates.asSequence()),
              ),
      )
}
