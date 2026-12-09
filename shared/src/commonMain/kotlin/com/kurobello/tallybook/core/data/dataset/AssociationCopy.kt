package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.ChangeClock
import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncEncodeResult
import com.kurobello.tallybook.core.data.sync.SyncRepairs
import com.kurobello.tallybook.core.data.sync.isSystemCategoria
import com.kurobello.tallybook.core.data.sync.restamped
import com.kurobello.tallybook.core.data.sync.selectAllAggregates
import com.kurobello.tallybook.core.model.CategoriaOrigen
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.map
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncMerge
import kotlin.time.Clock
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Replaces [destination]'s content with the guest rows and stamps the ones that held `SEED`, in
 * [destination]'s own database. Verifies that the destination then holds exactly what was captured,
 * with only those rows restamped, by hashing the capture with the destination's stamps substituted
 * in memory and comparing it with the destination's local hash. Returns what moved.
 */
internal suspend fun copyGuestInto(
    guest: AssociationDb,
    destination: AssociationDb,
    storage: AssociationStorage,
    clock: ChangeClock,
): AssociationCounts {
  val captured = storage.capture(guest).orThrow()
  destination.local.replaceWith(captured.asSequence()).orThrow()
  storage.prepare(clock, destination).orThrow()
  val restamped = destination.local.restampForSync(clock).orThrow()
  verifyCopy(captured, restamped, destination, storage.dispatcher)
  return countsOf(captured)
}

/**
 * Merges [captured] (a guest's or a former dataset's rows) into [destination], which already holds
 * a dataset's rows, and repairs the result. The merge is verified before the repairs rewrite
 * anything: the destination must hold exactly the merge of what it held and what was captured, with
 * only the `SEED` rows restamped. The merged keys stay in the outbox, so they are published
 * whichever installation stamped the rows.
 */
internal suspend fun mergeCapturedInto(
    captured: List<SyncAggregate>,
    destination: AssociationDb,
    storage: AssociationStorage,
    clock: ChangeClock,
) {
  val held = withContext(storage.dispatcher) { destination.database.selectAllAggregates() }
  val expected = SyncMerge.merge(held.associateBy { it.key }, captured.asSequence()).aggregates
  destination.local.mergeIn(captured.asSequence()).orThrow()
  storage.prepare(clock, destination).orThrow()
  val restamped = destination.local.restampForSync(clock).orThrow()
  verifyCopy(expected.values.toList(), restamped, destination, storage.dispatcher)
  destination.local.runRepairs(clock, SyncRepairs::run).orThrow()
}

/**
 * [captured] is what the destination must hold before the restamp, and may include the `SEED`
 * system categorías, which stay `SEED`.
 */
internal suspend fun verifyCopy(
    captured: List<SyncAggregate>,
    restamped: Int,
    destination: AssociationDb,
    dispatcher: CoroutineDispatcher,
) {
  val seeded = captured.filter { it.isRestampedSeed() }
  check(restamped == seeded.size) { "Association copy restamped an unexpected number of rows" }
  val stored =
      withContext(dispatcher) { destination.database.selectAllAggregates() }.associateBy { it.key }
  val expected = captured.map { aggregate ->
    val after = stored[aggregate.key]
    if (!aggregate.isRestampedSeed()) {
      aggregate
    } else {
      check(
          after != null &&
              after.stamp != ChangeStamp.SEED &&
              after == aggregate.restamped(after.stamp)
      ) {
        "Association copy changed a restamped row"
      }
      after
    }
  }
  val hash = destination.local.localHash().orThrow().hash
  check(hash == CanonicalContent.hash(expected.sortedBy { it.key }.asSequence())) {
    "Association copy does not hold the captured content"
  }
}

private fun SyncAggregate.isRestampedSeed(): Boolean =
    stamp == ChangeStamp.SEED && !root.isSystemCategoria()

/** Live rows only: what a person sees as moved, not the tombstones that travel with them. */
internal fun countsOf(aggregates: List<SyncAggregate>): AssociationCounts {
  val live = aggregates.map { it.root }.filter { it.deletedAt == null }
  return AssociationCounts(
      movimientos = live.count { it is MovimientoRow },
      cuentas = live.count { it is CuentaRow },
      categorias =
          live.count { it is CategoriaRow && it.origen != CategoriaOrigen.SISTEMA.storageKey },
  )
}

/**
 * Whether a base holding [aggregates] would encode within the file cap, by encoding it for real: a
 * dataset that could not be backed up is not moved.
 */
internal class BaseSizeCheck(
    private val codec: SyncCodec,
    private val installation: InstallationIdRepository,
    private val clock: Clock,
    private val dispatcher: CoroutineDispatcher,
) {
  suspend fun fits(owner: Dataset.Google, aggregates: List<SyncAggregate>): DataOutcome<Boolean> =
      installation.nodeId().map { node ->
        val now = clock.now()
        // Association stamps these rows later; any real stamp encodes to the same size.
        val placeholder = ChangeStamp.of(now.toEpochMilliseconds(), 0, node)
        val sorted =
            aggregates
                .map { if (it.stamp == ChangeStamp.SEED) it.restamped(placeholder) else it }
                .sortedBy { it.key }
        val envelope =
            SyncEnvelope(
                schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
                datasetId = owner.id,
                ownerSubject = owner.subject,
                node = node,
                createdAt = now,
                aggregates = sorted,
                base =
                    SyncBaseInfo(
                        manifest = emptyList(),
                        supersedes = emptyList(),
                        contentHash = CanonicalContent.hash(sorted.asSequence()),
                    ),
            )
        withContext(dispatcher) { codec.encode(envelope) } is SyncEncodeResult.Encoded
      }
}
