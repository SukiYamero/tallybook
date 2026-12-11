package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.LocalDataBed
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncDecodeResult
import com.kurobello.tallybook.core.data.sync.SyncExpectation
import com.kurobello.tallybook.core.data.sync.isMarker
import com.kurobello.tallybook.core.data.sync.manifestDigest
import com.kurobello.tallybook.core.model.CategoriaOrigen
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.RecurrenciaEtiquetaRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncMerge
import com.kurobello.tallybook.core.model.sync.TransferenciaRow
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** How far ahead of Google's time a device may publish a stamp of its own node. */
private val PUBLISH_TOLERANCE = 10.minutes

/** Big enough that only the change-count rule can make a compaction due. */
private const val BYTES_RULE_OFF = 1L shl 20
private const val LISTED_LIMIT = 6
private const val MAX_CURRENT_BASES_AT_REST = 1

/** The invariants of the multi-device simulation; deletes are split in their two checks. */
internal enum class Invariant(val title: String) {
  Convergence("1 convergence"),
  NoLostWrite("2 no write lost beyond last-writer-wins"),
  DeleteProvenance("3 no unproven delete (provenance)"),
  DeleteContent("3 no unproven delete (content)"),
  ForeignChangeSurvives("4 a foreign change survives"),
  Bounds("5 bounds"),
  Repairs("6 repairs hold"),
  Occurrences("7 occurrences"),
  CleanDataLayer("8 clean data layer"),
  ErasureOrder("9 erasure deletes follow the marker, bases first"),
  ErasureSilence("10 no sync file while an erasure or a reaction is unfinished"),
  MarkerFirst("11 the first delete of an erase follows its marker, created and read back"),
  MarkerKept("12 no erase marker is ever deleted"),
  MarkerAuthority("13 a delete of a marked dataset's file has a marker or a manifest behind it"),
  NoRevival("14 no dataset a marker names comes back"),
  ReactionComplete("15 a device a marker names ends without its dataset"),
  GuestUntouched("16 a guest with no claim is not touched by an erase or a reaction"),
}

internal class Violation(val invariant: Invariant, val detail: String) {
  override fun toString(): String = "[${invariant.title}] $detail"
}

/**
 * A change file another device created between a compaction's listing and its cleanup. [fromSeq] is
 * the length of the Drive audit when the compaction of [compactor] began: the first base that
 * device creates from then on is the compaction, and [fileId] must be neither in its manifest nor
 * among its deletes.
 */
internal class ForeignWindow(val fileId: String, val compactor: Int, val fromSeq: Int)

/** Every file Drive's audit knows, decoded once through the production codec. */
private class DriveFiles(drive: FakeDrive) {
  private val codec = SyncCodec()
  private val decoded = HashMap<String, SyncEnvelope?>()
  val created: List<DriveEvent.Created> = drive.audit.filterIsInstance<DriveEvent.Created>()
  val byId: Map<String, DriveEvent.Created> = created.associateBy { it.id }

  /** `null` when the file does not decode for the account and dataset its properties name. */
  fun envelope(id: String): SyncEnvelope? =
      decoded.getOrPut(id) {
        byId[id]?.let { file ->
          val expectation =
              SyncExpectation(
                  SIM_ACCOUNT.subject,
                  file.properties.datasetId,
                  file.properties.sha256,
              )
          (codec.decode(file.storedBytes, expectation) as? SyncDecodeResult.Decoded)?.envelope
        }
      }

  fun stamps(id: String): Map<AggregateKey, ChangeStamp>? =
      envelope(id)?.aggregates?.associate { it.key to it.stamp }
}

/**
 * Files the devices set aside; the quarantines no scenario named as poison are [unexplained]. A
 * quarantined file other than a declined one stops every compaction while it is listed, so
 * [blocksCompaction] lifts the bounds that only a compaction can bring about.
 */
private class Exclusion(
    val files: Set<String>,
    val unexplained: List<String>,
    val blocksCompaction: Boolean,
)

/**
 * What must hold in a world once it is quiet, judged only from Drive's bytes, the devices' rows and
 * the [WriteLog], never from the code under test: every device converged, no write lost beyond
 * last-writer-wins, no file deleted without proof (provenance and content), a foreign change
 * surviving a compaction it was not part of, bounded Drive, repairs holding, one movimiento per
 * occurrence and a clean data layer.
 *
 * The scenario tells the checker what it injected on purpose: [markPoison] for files that are in
 * Drive but in no merge, [listingLagInjected] for a seed whose lag may have caused a hash mismatch,
 * [watchForeignChange] for a change created inside a compaction.
 */
internal class WorldInvariants(private val world: SimWorld, private val writes: WriteLog) {
  private val poison = mutableSetOf<String>()
  private val inFlight = mutableSetOf<String>()
  private val residual = mutableSetOf<String>()

  /** The guest files of the devices, across their erases and reactions. */
  val guest = GuestWatch()
  private val windows = mutableListOf<ForeignWindow>()
  private val drive: FakeDrive
    get() = world.drive

  /** A seed that injected listing lag on purpose may meet a hash mismatch. */
  var listingLagInjected = false

  /** [fileIds] are deliberate poison: unreadable, future-stamped or foreign by design. */
  fun markPoison(vararg fileIds: String) {
    poison += fileIds
  }

  /**
   * [fileIds] were sent by a device before its erasure began and accepted by Drive after it: the
   * request was already on the wire, so the silence rule does not count them, and the erasure must
   * remove them by their staged ID.
   */
  fun markInFlight(vararg fileIds: String) {
    inFlight += fileIds
  }

  /**
   * [fileIds] are strays of an erased dataset that the scenario leaves on Drive on purpose, because
   * no device lists after them: hidden from every consumer, removed by the first device that does.
   */
  fun markResidual(vararg fileIds: String) {
    residual += fileIds
  }

  fun watchForeignChange(fileId: String, compactor: Int, fromSeq: Int) {
    windows += ForeignWindow(fileId, compactor, fromSeq)
  }

  /**
   * Quiesces the world, checks the listing at rest, makes every device compact once more so the
   * bounds are decidable, quiesces again and fails with the full report on any violation.
   */
  suspend fun check(compactEachDevice: Boolean = true) {
    world.settleToIdle("the final quiescence")
    writes.recordAll(world)
    val files = DriveFiles(drive)
    val before = exclusion(files)
    val atRest = listingBound(files, before)
    if (compactEachDevice && !before.blocksCompaction) compactOnceMore()
    world.settleToIdle("the final compaction")
    writes.recordAll(world)
    assertHolds(atRest)
  }

  fun assertHolds(earlier: List<Violation> = emptyList()) {
    val found = earlier + violations()
    if (found.isNotEmpty()) fail(report(found))
  }

  fun violations(): List<Violation> {
    val files = DriveFiles(drive)
    val exclusion = exclusion(files)
    val content = driveContent(files, exclusion.files)
    return convergence(content, exclusion) +
        noLostWrite(content) +
        deletes(files) +
        foreignChanges(files) +
        bounds(files, exclusion) +
        repairs() +
        occurrences() +
        cleanDataLayer() +
        erasures(files) +
        markerRules(files) +
        guest.changes.map { Violation(Invariant.GuestUntouched, it) }
  }

  /** The failure text: seed, what every device holds, Drive's history and the step log. */
  fun report(found: List<Violation>): String = buildString {
    appendLine("world seed=${world.seed} violated ${found.size} invariant(s):")
    found.forEach { appendLine(" - $it") }
    appendLine("per-device state:")
    world.devices.forEach { device ->
      val state =
          if (device.isBooted && device.isGoogleOpen) device.describeState() else "not running"
      appendLine("  device ${device.index}: $state")
    }
    appendLine("Drive history:")
    appendLine(world.driveHistory())
    appendLine("log:")
    append(world.log.text())
  }

  private fun openDevices(): List<SimDevice> =
      world.devices.filter { it.isBooted && it.isGoogleOpen }

  private suspend fun compactOnceMore() {
    world.participants().forEach { device ->
      val before = device.tuning.thresholds
      device.tuning.thresholds = CompactionThresholds(1, BYTES_RULE_OFF)
      device.insertMovimiento(COMPACTION_MINOR, COMPACTION_DAY)
      writes.record(device)
      world.settleToIdle("the compaction of device ${device.index}")
      writes.recordAll(world)
      device.tuning.thresholds = before
    }
  }

  private fun exclusion(files: DriveFiles): Exclusion {
    val quarantined = linkedMapOf<String, QuarantineReason>()
    openDevices().forEach { device ->
      device.stateStore().quarantined().forEach { (id, reason) ->
        if (drive.hasFile(id)) quarantined.putIfAbsent(id, reason)
      }
    }
    val unreadablePoison = poison.filter { drive.hasFile(it) && files.envelope(it) == null }
    return Exclusion(
        files = quarantined.keys + unreadablePoison + strays(files),
        unexplained =
            quarantined
                .filter { (id, reason) -> reason != QuarantineReason.Declined && id !in poison }
                .map { (id, reason) -> "$id ($reason)" },
        blocksCompaction = quarantined.values.any { it != QuarantineReason.Declined },
    )
  }

  /** The merge of every file Drive holds that a device would apply, as a joining one builds it. */
  private fun driveContent(
      files: DriveFiles,
      excluded: Set<String>,
  ): Map<AggregateKey, SyncAggregate> {
    var merged = emptyMap<AggregateKey, SyncAggregate>()
    for (file in files.created) {
      if (!drive.hasFile(file.id) || file.id in excluded) continue
      val envelope = files.envelope(file.id) ?: continue
      merged = SyncMerge.merge(merged, envelope.aggregates.asSequence()).aggregates
    }
    return merged
  }

  // Invariant 1

  private fun convergence(
      content: Map<AggregateKey, SyncAggregate>,
      exclusion: Exclusion,
  ): List<Violation> = buildList {
    val driveHash = CanonicalContent.hash(content.values.sortedBy { it.key }.asSequence())
    val held = world.participants().associateWith { world.aggregates(it.index) }
    val hashes = held.mapValues { (_, rows) -> CanonicalContent.hash(rows.asSequence()) }
    exclusion.unexplained.forEach {
      add(Violation(Invariant.Convergence, "a device quarantined $it that no scenario marked"))
    }
    val reference = held.entries.firstOrNull()
    if (reference != null) {
      held.entries.drop(1).forEach { (device, rows) ->
        if (hashes[device] != hashes[reference.key]) {
          add(
              Violation(
                  Invariant.Convergence,
                  "device ${reference.key.index} and device ${device.index} hold different " +
                      "rows: " +
                      difference(
                          reference.value.associateBy { it.key },
                          rows.associateBy { it.key },
                      ),
              )
          )
        }
      }
    }
    held.forEach { (device, rows) ->
      if (hashes[device] != driveHash) {
        add(
            Violation(
                Invariant.Convergence,
                "device ${device.index} differs from the merge of Drive's files: " +
                    difference(rows.associateBy { it.key }, content),
            )
        )
      }
      val outbox = device.stateStore().outboxSize()
      if (outbox != 0) {
        add(Violation(Invariant.Convergence, "device ${device.index} has $outbox unpublished rows"))
      }
    }
  }

  private fun difference(
      left: Map<AggregateKey, SyncAggregate>,
      right: Map<AggregateKey, SyncAggregate>,
  ): String {
    fun line(aggregate: SyncAggregate?) = aggregate?.let(CanonicalContent::line)
    val keys = (left.keys + right.keys).filter { line(left[it]) != line(right[it]) }
    return "${keys.size} row(s) differ: " +
        keys.take(LISTED_LIMIT).joinToString { key ->
          "${key.table}:${key.id} ${left[key]?.stamp} vs ${right[key]?.stamp}"
        }
  }

  // Invariant 2

  private fun noLostWrite(content: Map<AggregateKey, SyncAggregate>): List<Violation> = buildList {
    val finals =
        listOf("Drive" to content) +
            world.participants().map {
              "device ${it.index}" to world.aggregates(it.index).associateBy { row -> row.key }
            }
    val writers = world.participants().mapTo(mutableSetOf()) { it.index }
    for (entry in writes.entries.filter { it.device in writers }) {
      for ((who, rows) in finals) {
        val final = rows[entry.key]
        val problem =
            when {
              final == null -> "has no such row"
              final.stamp < entry.stamp -> "holds the older stamp ${final.stamp}"
              final.stamp == entry.stamp && CanonicalContent.line(final) != entry.line ->
                  "holds the same stamp with other content"
              else -> null
            }
        if (problem != null) add(Violation(Invariant.NoLostWrite, "$who $problem for $entry"))
      }
    }
  }

  // Invariant 3

  private fun deletes(files: DriveFiles): List<Violation> = buildList {
    val marked = markedIds(files)
    for (event in drive.audit.filterIsInstance<DriveEvent.Deleted>()) {
      val created = files.byId[event.id]
      if (event.evidence?.erasing == true) continue
      if (created?.tallybookKind == ACCESS_CHECK_KIND || created?.isMarker == true) continue
      val problem = provenanceProblem(event, files)
      if (problem != null) {
        if (created != null && markerCovers(event, created, files)) continue
        val invariant =
            if (created?.properties?.datasetId in marked) {
              Invariant.MarkerAuthority
            } else {
              Invariant.DeleteProvenance
            }
        add(Violation(invariant, "#${event.seq} d${event.device} ${event.id}: $problem"))
      } else {
        contentProblems(event, files).forEach {
          add(Violation(Invariant.DeleteContent, "#${event.seq} d${event.device} ${event.id}: $it"))
        }
      }
    }
  }

  /**
   * Whether [event] hit the staged upload of its own device, or a file named by the manifest, read
   * back from Drive's bytes, of a base that device created and verified earlier. A staged file
   * passes without a content check: it is not in any base.
   */
  private fun provenanceProblem(event: DriveEvent.Deleted, files: DriveFiles): String? {
    val evidence = event.evidence ?: return "left no evidence"
    val creation = files.byId[event.id]
    if (creation == null || creation.seq > event.seq) return "was deleted before it was created"
    if (event.id == evidence.stagedId) {
      return "is staged by device ${creation.device}".takeIf { creation.device != event.device }
    }
    val baseId = evidence.verifiedBase ?: return "was deleted with no verified base"
    if (baseId == event.id) return "is the verified base itself"
    val base = files.byId[baseId]
    return when {
      event.id !in evidence.manifest -> "is not in the manifest of $baseId in the device's database"
      base == null || base.seq > event.seq ->
          "names $baseId, which was not created before the delete"
      base.device != event.device -> "names $baseId, created by device ${base.device}"
      base.properties.kind != SyncFileKind.Base -> "names $baseId, which is not a base"
      base.corrupted -> "names $baseId, which Drive stored with other bytes"
      else -> storedManifestProblem(event.id, base, files)
    }
  }

  private fun storedManifestProblem(
      fileId: String,
      base: DriveEvent.Created,
      files: DriveFiles,
  ): String? {
    val manifest =
        files.envelope(base.id)?.base?.manifest ?: return "names ${base.id}, which does not decode"
    return when {
      fileId !in manifest -> "is not in the stored manifest of ${base.id}"
      fileId in base.properties.supersedes -> "was only superseded by ${base.id}, as protection"
      base.properties.manifestSha256 != manifestDigest(manifest) ->
          "is named by a manifest whose digest on Drive does not match"
      else -> null
    }
  }

  /** Every aggregate of the deleted file must be at or below the same key in the deleting base. */
  private fun contentProblems(event: DriveEvent.Deleted, files: DriveFiles): List<String> {
    val evidence = event.evidence ?: return emptyList()
    if (event.id == evidence.stagedId) return emptyList()
    val deleted =
        files.envelope(event.id) ?: return listOf("does not decode, so no base can hold it")
    val held = files.stamps(checkNotNull(evidence.verifiedBase)).orEmpty()
    return deleted.aggregates
        .filter { it.stamp != ChangeStamp.SEED }
        .mapNotNull { aggregate ->
          val inBase = held[aggregate.key]
          when {
            inBase == null -> "${aggregate.key.table}:${aggregate.key.id} is missing from the base"
            inBase < aggregate.stamp ->
                "${aggregate.key.table}:${aggregate.key.id} @${aggregate.stamp} is newer than " +
                    "the base's $inBase"
            else -> null
          }
        }
        .take(LISTED_LIMIT)
  }

  // Invariant 4

  private fun foreignChanges(files: DriveFiles): List<Violation> = buildList {
    for (window in windows) {
      fun flag(text: String) =
          add(Violation(Invariant.ForeignChangeSurvives, "${window.fileId}: $text"))
      val change = files.byId[window.fileId]
      val base =
          files.created.firstOrNull {
            it.device == window.compactor &&
                it.seq >= window.fromSeq &&
                it.properties.kind == SyncFileKind.Base
          }
      when {
        change == null -> flag("was never created")
        change.seq < window.fromSeq -> flag("was created before the compaction began")
        base == null -> flag("device ${window.compactor} never created the compaction's base")
        else -> {
          if (window.fileId in files.envelope(base.id)?.base?.manifest.orEmpty()) {
            flag("is in the manifest of ${base.id}, which was listed before it existed")
          }
          val deletedByIt =
              drive.audit.filterIsInstance<DriveEvent.Deleted>().any {
                it.id == window.fileId &&
                    it.device == window.compactor &&
                    it.evidence?.verifiedBase == base.id
              }
          if (deletedByIt) flag("was deleted by the cleanup of ${base.id}")
        }
      }
    }
  }

  // Invariant 5

  private fun bounds(files: DriveFiles, exclusion: Exclusion): List<Violation> = buildList {
    val kept = drive.propertiesById.filterKeys { it !in exclusion.files }
    val bases = kept.filterValues { it.kind == SyncFileKind.Base }
    val superseded = bases.values.flatMap { it.supersedes }.toSet()
    val current = bases.keys - superseded
    if (current.size > MAX_CURRENT_BASES_AT_REST) {
      add(Violation(Invariant.Bounds, "${current.size} current bases remain: $current"))
    } else if (!exclusion.blocksCompaction) {
      val protection = current.flatMap { kept.getValue(it).supersedes }.toSet()
      val unexpected = kept.keys - current - protection
      if (unexpected.isNotEmpty()) {
        add(Violation(Invariant.Bounds, "Drive still holds $unexpected next to $current"))
      }
    }
    addAll(stampsNotAhead(files))
    addAll(heldStampsWithinReceiveBound())
    addAll(futurePoisonStaysOut(files))
    addAll(listingBound(files, exclusion))
  }

  /**
   * The stamp rules of the README, per file Drive ever created. A stamp of the publishing device's
   * own node is at most [PUBLISH_TOLERANCE] ahead of Google's time at the upload: a device never
   * publishes its own future. A stamp of another node was received and applied first, so a base or
   * a change republishing it may be [StampBound.RECEIVE_TOLERANCE] ahead. Deliberate poison files
   * are exempt: they are made to break the rules.
   */
  private fun stampsNotAhead(files: DriveFiles): List<Violation> = buildList {
    for (file in files.created) {
      if (file.corrupted || file.id in poison) continue
      val ownNode = SimIdentity.of(file.device).node
      files.envelope(file.id)?.aggregates?.forEach { aggregate ->
        val own = aggregate.stamp.value.endsWith(ownNode)
        val tolerance = if (own) PUBLISH_TOLERANCE else StampBound.RECEIVE_TOLERANCE
        val stamp = Instant.fromEpochMilliseconds(aggregate.stamp.epochMillis)
        if (stamp > file.serverTime + tolerance) {
          val owner = if (own) "device ${file.device}'s own" else "a received"
          add(
              Violation(
                  Invariant.Bounds,
                  "${file.id} holds $owner stamp on ${aggregate.key.table}:${aggregate.key.id} " +
                      "($stamp), more than $tolerance ahead of Google's ${file.serverTime}",
              )
          )
        }
      }
    }
  }

  /** A device never holds a row stamped beyond the receive bound of Google's time now. */
  private fun heldStampsWithinReceiveBound(): List<Violation> = buildList {
    val limit = StampBound.limit(drive.serverTime()).toEpochMilliseconds()
    openDevices().forEach { device ->
      world
          .aggregates(device.index)
          .filter { it.stamp != ChangeStamp.SEED && it.stamp.epochMillis > limit }
          .take(LISTED_LIMIT)
          .forEach {
            add(
                Violation(
                    Invariant.Bounds,
                    "device ${device.index} holds ${it.key.table}:${it.key.id} stamped " +
                        "${it.stamp}, beyond the receive bound of Google's time",
                )
            )
          }
    }
  }

  /**
   * A poison file whose stamps are still beyond the receive bound was never applied and never
   * folded: no device holds one of those exact rows and no honest file carries one. Time only moves
   * forward, so a stamp beyond the bound now was beyond it at every earlier moment.
   */
  private fun futurePoisonStaysOut(files: DriveFiles): List<Violation> = buildList {
    val limit = StampBound.limit(drive.serverTime()).toEpochMilliseconds()
    for (id in poison) {
      val future =
          files
              .envelope(id)
              ?.aggregates
              .orEmpty()
              .filter { it.stamp != ChangeStamp.SEED && it.stamp.epochMillis > limit }
              .associate { it.key to it.stamp }
      if (future.isEmpty()) continue
      openDevices().forEach { device ->
        world
            .aggregates(device.index)
            .filter { future[it.key] == it.stamp }
            .forEach {
              add(Violation(Invariant.Bounds, "device ${device.index} applied $id's ${it.key}"))
            }
      }
      files.created
          .filter { it.id !in poison && !it.corrupted }
          .forEach { file ->
            files
                .envelope(file.id)
                ?.aggregates
                .orEmpty()
                .filter { future[it.key] == it.stamp }
                .forEach { add(Violation(Invariant.Bounds, "${file.id} folded $id's ${it.key}")) }
          }
    }
  }

  private fun listingBound(files: DriveFiles, exclusion: Exclusion): List<Violation> {
    val limit = world.participants().minOfOrNull { it.tuning.thresholds.changeCount }
    if (limit == null || exclusion.blocksCompaction) return emptyList()
    val changes =
        files.created.count {
          it.isSyncFile &&
              drive.hasFile(it.id) &&
              it.id !in exclusion.files &&
              it.properties.kind == SyncFileKind.Change
        }
    return if (changes >= limit) {
      listOf(
          Violation(
              Invariant.Bounds,
              "$changes change files are listed at rest, compaction is due at $limit",
          )
      )
    } else {
      emptyList()
    }
  }

  // Invariant 6

  private fun repairs(): List<Violation> = buildList {
    openDevices().forEach { device ->
      addAll(repairsOn(device.index, world.aggregates(device.index)))
    }
  }

  private fun repairsOn(device: Int, aggregates: List<SyncAggregate>): List<Violation> = buildList {
    fun broken(text: String) = add(Violation(Invariant.Repairs, "device $device: $text"))
    val roots = aggregates.map { it.root }
    val cuentas = roots.filterIsInstance<CuentaRow>().associateBy { it.id }
    val tombstonedEtiquetas =
        roots.filterIsInstance<EtiquetaRow>().filter { it.deletedAt != null }.map { it.id }.toSet()
    val tombstonedCategorias =
        roots
            .filterIsInstance<CategoriaRow>()
            .filter { it.deletedAt != null && it.origen == CategoriaOrigen.USUARIO.storageKey }
            .map { it.id }
            .toSet()
    val live = aggregates.filter { it.root.deletedAt == null }
    fun cuentaProblem(id: String): String? =
        when {
          cuentas[id] == null -> "missing"
          cuentas.getValue(id).deletedAt != null -> "tombstoned"
          else -> null
        }
    for (aggregate in live) {
      when (val row = aggregate.root) {
        is MovimientoRow -> {
          cuentaProblem(row.cuentaId)?.let { broken("a live movimiento references a $it cuenta") }
          if (row.categoriaId in tombstonedCategorias) {
            broken("a live movimiento references a tombstoned custom categoria")
          }
        }
        is TransferenciaRow ->
            listOf(row.cuentaOrigenId, row.cuentaDestinoId).forEach { id ->
              cuentaProblem(id)?.let { broken("a live transferencia references a $it cuenta") }
            }
        is PresupuestoRow ->
            if (row.categoriaId in tombstonedCategorias) {
              broken("a live presupuesto references a tombstoned custom categoria")
            }
        else -> Unit
      }
      val linked =
          aggregate.children.map {
            when (it) {
              is MovimientoEtiquetaRow -> it.etiquetaId
              is RecurrenciaEtiquetaRow -> it.etiquetaId
            }
          }
      if (linked.any { it in tombstonedEtiquetas }) {
        broken("a live ${aggregate.key.table} links a tombstoned etiqueta")
      }
    }
    if (cuentas.values.none { it.deletedAt == null && it.archivada == 0L }) {
      broken("no live, non-archived cuenta")
    }
    live
        .map { it.root }
        .filterIsInstance<PresupuestoRow>()
        .groupBy { it.categoriaId to it.moneda }
        .filterValues { it.size > 1 }
        .forEach { (group, rows) ->
          broken("${rows.size} live presupuestos for ${group.first}/${group.second}")
        }
  }

  // Invariant 7

  private fun occurrences(): List<Violation> = buildList {
    val templates = mutableMapOf<String, MutableSet<String>>()
    openDevices().forEach { device ->
      val roots = world.aggregates(device.index).map { it.root }
      val movimientos = roots.filterIsInstance<MovimientoRow>()
      val recurrencias = roots.filterIsInstance<RecurrenciaRow>().associateBy { it.id }
      movimientos
          .filter { it.deletedAt == null && it.recurrenciaId != null }
          .groupBy { it.recurrenciaId to it.fecha }
          .filterValues { it.size > 1 }
          .forEach { (group, rows) ->
            add(
                Violation(
                    Invariant.Occurrences,
                    "device ${device.index} holds ${rows.size} live movimientos for the " +
                        "occurrence of ${group.first} on ${group.second}",
                )
            )
          }
      for (occurrence in writes.occurrences) {
        if (movimientos.none { it.id == occurrence.movimientoId }) {
          add(
              Violation(
                  Invariant.Occurrences,
                  "device ${device.index} lost the movimiento ${occurrence.movimientoId} of " +
                      "${occurrence.recurrenciaId} on ${occurrence.occurrence}",
              )
          )
        }
        val template = recurrencias[occurrence.recurrenciaId]
        if (
            template != null &&
                template.deletedAt == null &&
                template.fechaAncla == occurrence.fechaAncla.toString()
        ) {
          templates.getOrPut(template.id) { mutableSetOf() } += template.proximaFecha
        }
      }
    }
    templates
        .filterValues { it.size > 1 }
        .forEach { (id, dates) ->
          add(
              Violation(
                  Invariant.Occurrences,
                  "the devices disagree on when $id is next due: $dates",
              )
          )
        }
  }

  // Invariant 8

  private fun cleanDataLayer(): List<Violation> = buildList {
    for (device in world.devices) {
      device.failures.failures.forEach {
        add(Violation(Invariant.CleanDataLayer, "device ${device.index} reported $it"))
      }
      for (event in device.telemetry.events) {
        val unexpected =
            event.key == SyncEventKey.MERGE_INVARIANT ||
                (event.key == SyncEventKey.HASH_MISMATCH && !listingLagInjected)
        if (unexpected) {
          add(Violation(Invariant.CleanDataLayer, "device ${device.index} reported ${event.key}"))
        }
      }
    }
  }

  // Invariants 9 to 14

  /**
   * An erasure's deletes are no compaction's, so no manifest covers them; their rule is order: each
   * follows a marker its device created, and of the files Drive held when the erasure began, every
   * base goes before any change. The device's erasure keeps it silent: no sync file of its own is
   * created from the gate until the record is cleared, except a create already on the wire; a
   * device that reacts to another's erase is just as silent from its persisted intent on.
   */
  private fun erasures(files: DriveFiles): List<Violation> = buildList {
    val erasing =
        drive.audit.filterIsInstance<DriveEvent.Deleted>().filter { it.evidence?.erasing == true }
    for (event in erasing) {
      val window = world.devices[event.device].erasureWindows.firstOrNull { it.covers(event.seq) }
      val problem =
          when {
            window == null -> "was made outside any erasure of device ${event.device}"
            window.kind != ErasureKind.Erase -> "was made by a reaction, which deletes no file"
            markerOf(window, files, event.seq) == null -> "precedes a marker of $window"
            else -> null
          }
      if (problem != null) {
        add(
            Violation(Invariant.ErasureOrder, "#${event.seq} d${event.device} ${event.id} $problem")
        )
      }
    }
    if (!listingLagInjected) addAll(basesFirst(erasing, files))
    for (window in world.devices.flatMap { it.erasureWindows }) {
      files.created
          .filter {
            it.device == window.device &&
                it.isSyncFile &&
                it.id !in inFlight &&
                window.covers(it.seq)
          }
          .forEach {
            add(
                Violation(
                    Invariant.ErasureSilence,
                    "#${it.seq} d${it.device} created ${it.id} inside $window",
                )
            )
          }
    }
    addAll(markersFirst(erasing, files))
  }

  /** The marker [window]'s device created inside it before audit entry [before], if any. */
  private fun markerOf(window: ErasureWindow, files: DriveFiles, before: Int): DriveEvent.Created? =
      files.created.firstOrNull {
        it.isMarker && it.device == window.device && window.covers(it.seq) && it.seq < before
      }

  /**
   * The first data delete of an erase follows the creation of its marker and the read-back that
   * proves it, in the order the device sent its calls.
   */
  private fun markersFirst(
      erasing: List<DriveEvent.Deleted>,
      files: DriveFiles,
  ): List<Violation> = buildList {
    val log = drive.account(SIM_ACCOUNT.subject).callsByDevice
    for (window in world.devices.flatMap { it.erasureWindows }) {
      if (window.kind != ErasureKind.Erase) continue
      val data = erasing.filter {
        it.device == window.device &&
            window.covers(it.seq) &&
            files.byId[it.id]?.tallybookKind != ACCESS_CHECK_KIND
      }
      if (data.isEmpty()) continue
      val marker = markerOf(window, files, data.first().seq)
      if (marker == null) {
        add(Violation(Invariant.MarkerFirst, "the first delete of $window has no marker before it"))
        continue
      }
      val calls = log.filter { it.device == window.device }.drop(window.startCall).map { it.call }
      val created = calls.indexOf("create:${marker.id}:raw")
      val readBack = calls.drop(created + 1).indexOf("metadata:${marker.id}")
      val firstDelete = calls.indexOfFirst {
        it.startsWith("delete:") &&
            files.byId[it.removePrefix("delete:")]?.tallybookKind != ACCESS_CHECK_KIND
      }
      if (created < 0 || readBack < 0 || firstDelete <= created + 1 + readBack) {
        add(
            Violation(
                Invariant.MarkerFirst,
                "device ${window.device} sent a delete before its marker was created and read back",
            )
        )
      }
    }
  }

  private fun basesFirst(
      erasing: List<DriveEvent.Deleted>,
      files: DriveFiles,
  ): List<Violation> = buildList {
    for (window in world.devices.flatMap { it.erasureWindows }) {
      val deleted =
          erasing
              .filter { it.device == window.device && window.covers(it.seq) }
              .mapNotNull { event ->
                files.byId[event.id]?.takeIf { it.seq < window.startSeq }?.let { event to it }
              }
      val firstChange = deleted.firstOrNull { (_, file) ->
        file.properties.kind == SyncFileKind.Change
      }
      val lateBase = firstChange?.let { (change, _) ->
        deleted.firstOrNull { (event, file) ->
          file.properties.kind == SyncFileKind.Base && event.seq > change.seq
        }
      }
      if (lateBase != null) {
        add(
            Violation(
                Invariant.ErasureOrder,
                "${lateBase.first.id} was deleted after a change that the erasure of device " +
                    "${window.device} found beside it: bases go first",
            )
        )
      }
    }
  }

  /** Every dataset an erase marker ever created on Drive names. */
  private fun markedIds(files: DriveFiles): Set<DatasetId> =
      files.created.filter { it.isMarker }.flatMapTo(mutableSetOf()) { it.erasedDatasets }

  /** The sync files of a marked dataset that Drive still holds: hidden from every consumer. */
  private fun strays(files: DriveFiles): Set<String> {
    val marked = markedIds(files)
    if (marked.isEmpty()) return emptySet()
    return files.created
        .filter { it.isSyncFile && drive.hasFile(it.id) && it.properties.datasetId in marked }
        .mapTo(mutableSetOf()) { it.id }
  }

  /** A marker created before [event] names the dataset of [created]: a sweep may delete it. */
  private fun markerCovers(
      event: DriveEvent.Deleted,
      created: DriveEvent.Created,
      files: DriveFiles,
  ): Boolean =
      files.created.any {
        it.isMarker && it.seq < event.seq && created.properties.datasetId in it.erasedDatasets
      }

  /**
   * The marker rules: none is deleted, no dataset one names comes back (a create already on the
   * wire when the marker was written excepted, and its file must be gone once someone lists), and a
   * device that held a named dataset ends without it.
   */
  private fun markerRules(files: DriveFiles): List<Violation> = buildList {
    val markers = files.created.filter { it.isMarker }
    if (markers.isEmpty()) return@buildList
    drive.audit.filterIsInstance<DriveEvent.Deleted>().forEach { event ->
      if (files.byId[event.id]?.isMarker == true) {
        add(Violation(Invariant.MarkerKept, "#${event.seq} d${event.device} deleted ${event.id}"))
      }
    }
    addAll(revivals(files, markers))
    addAll(reactionsComplete(markers))
  }

  private fun revivals(files: DriveFiles, markers: List<DriveEvent.Created>): List<Violation> =
      buildList {
        val log = drive.account(SIM_ACCOUNT.subject).callsByDevice
        for (file in files.created.filter { it.isSyncFile }) {
          val marker =
              markers.firstOrNull {
                it.seq < file.seq && file.properties.datasetId in it.erasedDatasets
              } ?: continue
          if (file.id in inFlight || sentBeforeMarker(file, marker, log)) continue
          add(
              Violation(
                  Invariant.NoRevival,
                  "#${file.seq} d${file.device} created ${file.id} of a dataset the marker " +
                      "#${marker.seq} names, after its device listed past it",
              )
          )
        }
        if (world.participants().isNotEmpty()) {
          strays(files)
              .filter { it !in residual }
              .forEach {
                add(Violation(Invariant.NoRevival, "$it of an erased dataset is still on Drive"))
              }
        }
      }

  /**
   * The creating device's last listing came before the marker was created: its create is in flight.
   */
  private fun sentBeforeMarker(
      file: DriveEvent.Created,
      marker: DriveEvent.Created,
      log: List<DriveCallRecord>,
  ): Boolean {
    val markerCall = log.indexOfFirst { it.call == "create:${marker.id}:raw" }
    val createCall = log.indexOfFirst { it.call.startsWith("create:${file.id}:") }
    if (markerCall < 0 || createCall < 0) return false
    val listed =
        log.subList(0, createCall).indexOfLast { it.device == file.device && it.call == "list" }
    return listed in 0 until markerCall
  }

  private fun reactionsComplete(markers: List<DriveEvent.Created>): List<Violation> = buildList {
    val named = markers.flatMapTo(mutableSetOf()) { it.erasedDatasets }
    for (device in world.devices.filter { it.isBooted && !it.killed }) {
      val onDisk = LocalDataBed(device.dataDirectory).idsOnDisk().filter { it in named }
      if (onDisk.isNotEmpty()) {
        add(
            Violation(
                Invariant.ReactionComplete,
                "device ${device.index} still holds ${onDisk.size} database(s) a marker names",
            )
        )
      }
      if (device.isGoogleOpen && device.session.dataset.id in named) {
        add(
            Violation(
                Invariant.ReactionComplete,
                "device ${device.index} has open a dataset a marker names",
            )
        )
      }
    }
  }

  private companion object {
    const val COMPACTION_MINOR = 777L
    const val COMPACTION_DAY = 28
  }
}
