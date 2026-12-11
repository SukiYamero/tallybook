package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncDecodeResult
import com.kurobello.tallybook.core.data.sync.SyncExpectation
import com.kurobello.tallybook.core.data.sync.isMarker
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.DatasetPreferenceRow
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncMerge
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** The ahead-of-Google tolerance of a stamp in Drive, from the README's clock rules. */
private val STAMP_TOLERANCE = 10.minutes

/** A compaction needs at most eight current bases, and leaves them as protection beside its own. */
private const val MAX_FILES_AFTER_COMPACTION = 9

/** What the scenario expects the dataset's live rows to hold, built only from what it wrote. */
internal class SimModel {
  class Mov(val minor: Long, val dayOfMonth: Int, val titulo: String, val tags: List<String>)

  val movimientos = sortedMapOf<String, Mov>()
  val etiquetas = sortedMapOf<String, String>()
  val cuentas = sortedMapOf<String, Pair<String, String>>()
  var monedaPrincipal: String? = null

  fun projection(): Map<String, String> = buildMap {
    movimientos.forEach { (id, m) ->
      put("movimiento:$id", "${m.minor}|${m.titulo}|${m.tags.sorted()}")
    }
    etiquetas.forEach { (id, nombre) -> put("etiqueta:$id", nombre) }
    cuentas.forEach { (id, cuenta) -> put("cuenta:$id", cuenta.second) }
    monedaPrincipal?.let { put("preferencia", it) }
  }
}

/** The live rows of [aggregates] that the model knows how to describe, as `table:id` to content. */
internal fun SimModel.projectionOf(aggregates: Collection<SyncAggregate>): Map<String, String> =
    buildMap {
      for (aggregate in aggregates) {
        val row = aggregate.root
        if (row.deletedAt != null) continue
        when (row) {
          is MovimientoRow ->
              put(
                  "movimiento:${row.id}",
                  "${row.montoMinor}|${row.titulo}|" +
                      aggregate.children
                          .filterIsInstance<MovimientoEtiquetaRow>()
                          .map { it.etiquetaId }
                          .sorted(),
              )
          is EtiquetaRow -> put("etiqueta:${row.id}", row.nombre)
          is CuentaRow -> if (row.id in cuentas) put("cuenta:${row.id}", row.moneda)
          is DatasetPreferenceRow ->
              if (monedaPrincipal != null) put("preferencia", row.monedaPrincipal)
          else -> Unit
        }
      }
    }

/** Reads Drive's bytes back through the production codec, never through the device's code path. */
internal class DriveReader(
    private val drive: FakeDrive,
    private val codec: SyncCodec = SyncCodec(),
) {
  fun envelope(created: DriveEvent.Created): SyncEnvelope {
    val expectation =
        SyncExpectation(
            SIM_ACCOUNT.subject,
            created.properties.datasetId,
            created.properties.sha256,
        )
    val decoded = codec.decode(created.storedBytes, expectation)
    return (decoded as? SyncDecodeResult.Decoded)?.envelope
        ?: fail("File ${created.id} does not decode: $decoded")
  }

  /** The merge of every file Drive holds now, as a device that joined from scratch would build. */
  fun mergedContent(): List<SyncAggregate> {
    val merged = HashMap<AggregateKey, SyncAggregate>()
    for (event in drive.audit.filterIsInstance<DriveEvent.Created>()) {
      if (!event.isSyncFile || !drive.hasFile(event.id)) continue
      merged.putAll(SyncMerge.merge(merged, envelope(event).aggregates.asSequence()).aggregates)
    }
    return merged.values.sortedBy { it.key }
  }
}

/** The four invariants of the task, each checked against what Drive and the device really hold. */
internal class SimInvariants(private val drive: FakeDrive, private val model: SimModel) {
  private val reader = DriveReader(drive)
  private var stampsChecked = 0

  /** 4 (stamps): no file was ever created holding a stamp far ahead of Google's time. */
  fun checkStampsNotAhead() {
    val created = drive.audit.filterIsInstance<DriveEvent.Created>()
    for (event in created.drop(stampsChecked)) {
      if (event.corrupted || !event.isSyncFile) continue
      val limit = event.serverTime + STAMP_TOLERANCE
      for (aggregate in reader.envelope(event).aggregates) {
        val stamp = Instant.fromEpochMilliseconds(aggregate.stamp.epochMillis)
        if (stamp > limit) {
          fail(
              "File ${event.id} was created holding ${aggregate.key} stamped $stamp, more than " +
                  "$STAMP_TOLERANCE ahead of Google's ${event.serverTime}"
          )
        }
      }
    }
    stampsChecked = created.size
  }

  /** Which rows Drive's merge and the device disagree on, for the report of a divergence. */
  fun divergence(local: List<SyncAggregate>): String {
    val live =
        local
            .filter { it.stamp != com.kurobello.tallybook.core.model.ChangeStamp.SEED }
            .associateBy { it.key }
    val remote = reader.mergedContent().associateBy { it.key }
    val onlyLocal = live.keys - remote.keys
    val onlyRemote = remote.keys - live.keys
    val different = live.keys.intersect(remote.keys).filter { live[it] != remote[it] }
    return "onlyLocal=${onlyLocal.map { it.id to live[it]?.stamp }} " +
        "onlyDrive=${onlyRemote.map { it.id to remote[it]?.stamp }} " +
        "different=${different.map { Triple(it.id, live[it]?.stamp, remote[it]?.stamp) }}"
  }

  /** 1: the merge of every file in Drive hashes like the device's own rows. */
  fun checkMergeEqualsLocal(localHash: String, localOutbox: Int) {
    if (localOutbox != 0) fail("The device still has $localOutbox unpublished rows")
    val merged = CanonicalContent.hash(reader.mergedContent().asSequence())
    if (merged != localHash) {
      fail("The merge of Drive's ${drive.files.size} files hashes $merged, the device $localHash")
    }
  }

  /**
   * 2: every delete hit a file of the manifest of a base that was created and verified first, or a
   * file of a dataset an earlier erase marker names (an erase, or the sweep of a stray). No delete
   * ever hit a marker.
   */
  fun checkDeletesProven() {
    for (event in drive.audit.filterIsInstance<DriveEvent.Deleted>()) {
      if (deletedByErasure(event)) continue
      val evidence = event.evidence ?: fail("Delete of ${event.id} left no evidence")
      val creation =
          drive.audit.filterIsInstance<DriveEvent.Created>().firstOrNull { it.id == event.id }
      if (event.id == evidence.stagedId) {
        if (creation == null || creation.seq > event.seq) {
          fail("The staged file ${event.id} was deleted before it was created")
        }
        continue
      }
      val baseId = evidence.verifiedBase ?: fail("${event.id} was deleted with no verified base")
      if (baseId == event.id) fail("The verified base $baseId was deleted")
      if (event.id !in evidence.manifest) {
        fail("${event.id} is not in the manifest of $baseId in the device's database")
      }
      val base =
          drive.audit.filterIsInstance<DriveEvent.Created>().firstOrNull {
            it.id == baseId && it.seq < event.seq
          } ?: fail("$baseId was not created before ${event.id} was deleted")
      if (base.properties.kind != SyncFileKind.Base) fail("$baseId is not a base")
      if (base.corrupted) fail("The base $baseId was verified although Drive stored other bytes")
      val manifest = reader.envelope(base).base?.manifest.orEmpty()
      if (event.id !in manifest) fail("${event.id} is not in the stored manifest of $baseId")
      if (event.id in base.properties.supersedes) {
        fail("${event.id} was deleted although $baseId only superseded it, as protection")
      }
    }
  }

  private fun deletedByErasure(event: DriveEvent.Deleted): Boolean {
    val created = drive.audit.filterIsInstance<DriveEvent.Created>()
    val file = created.firstOrNull { it.id == event.id } ?: return false
    if (file.isMarker) fail("The erase marker ${file.id} was deleted")
    if (!file.isSyncFile) return false
    return created.any { it.seq < event.seq && file.properties.datasetId in it.erasedDatasets }
  }

  /**
   * The marker oracle: one readable marker per erase is still on Drive, none was ever deleted, and
   * no marker names [current], the dataset the device ends with.
   */
  fun checkMarkers(erases: Int, current: DatasetId) {
    val folder = drive.account(SIM_ACCOUNT.subject)
    val markers = folder.markers()
    val readable = markers.filterIsInstance<SyncFile.EraseMarker>()
    if (readable.size != markers.size) fail("An erase marker is unreadable: $markers")
    if (markers.size != erases) fail("$erases erases left ${markers.size} markers on Drive")
    val named = readable.flatMapTo(HashSet()) { it.datasetIds }
    if (current in named) fail("An erase marker names the dataset the device ends with")
  }

  /** 3: Drive and the device hold exactly the live rows the scenario wrote and did not remove. */
  fun checkNoLiveRowLost(localAggregates: List<SyncAggregate>) {
    val expected = model.projection()
    val local = model.projectionOf(localAggregates)
    val remote = model.projectionOf(reader.mergedContent())
    compare("the device's rows", expected, local)
    compare("the rows Drive restores", expected, remote)
  }

  /**
   * 4: after the final compaction one base is current and Drive holds nothing but it and the bases
   * it supersedes, which stay as protection until the next base is verified; no change file is left
   * and the protection is bounded by the eight current bases a compaction accepts.
   */
  fun checkAfterFinalCompaction() {
    val properties = drive.propertiesById
    val bases = properties.filterValues { it.kind == SyncFileKind.Base }
    val superseded = bases.values.flatMap { it.supersedes }.toSet()
    val current = bases.keys - superseded
    if (current.size != 1) fail("Expected one current base, found $current of ${bases.keys}")
    val protection = properties.getValue(current.single()).supersedes.toSet()
    val unexpected = properties.keys - current - protection
    if (unexpected.isNotEmpty()) fail("Drive still holds $unexpected next to ${current.single()}")
    if (properties.size > MAX_FILES_AFTER_COMPACTION) fail("Drive holds ${properties.keys}")
  }

  /** 4: at rest, compaction was due for no more uncovered changes than the thresholds allow. */
  fun checkListingBounded(changeCount: Int) {
    val changes = drive.propertiesById.filterValues { it.kind == SyncFileKind.Change }
    if (changes.size >= changeCount) {
      fail("${changes.size} change files are listed at rest with compaction due at $changeCount")
    }
  }

  private fun compare(who: String, expected: Map<String, String>, actual: Map<String, String>) {
    val lost = expected.filterKeys { it !in actual }
    val extra = actual.filterKeys { it !in expected }
    val different = expected.filter { (key, value) -> actual[key]?.let { it != value } == true }
    if (lost.isNotEmpty() || extra.isNotEmpty() || different.isNotEmpty()) {
      fail(
          "$who differ from what the scenario wrote: lost=$lost extra=$extra " +
              "different=${different.mapValues { it.value to actual[it.key] }}"
      )
    }
  }
}
