package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.dataset.LocalDataBed
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncEncodeResult
import com.kurobello.tallybook.core.data.sync.SyncFileFormat
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.manifestDigest
import com.kurobello.tallybook.core.data.sync.sha256Digest
import com.kurobello.tallybook.core.data.sync.upsertAggregateRaw
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.CATEGORIA_OTROS_ID
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CompactionThresholds
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncBaseInfo
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.TransferenciaRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.datetime.LocalDate

private val GRANT = DriveAccessGrant("t", GoogleScopes.driveAccess)
private val CASH_ID = Cuenta.defaultCashId(Moneda.COP)
private const val HIGH_COUNT = 100
private const val BYTES_OFF = 1L shl 20

/** A settled two-device world every invariant accepts, to damage by hand. */
private class Healthy(val world: SimWorld, val writes: WriteLog, val invariants: WorldInvariants)

private suspend fun SimWorld.healthy(): Healthy {
  associateFirst(Association.Move, guestMovimientos = 1)
  join(1, guestMovimientos = 1)
  val writes = WriteLog()
  val invariants = WorldInvariants(this, writes)
  devices.forEach { device ->
    device.insertMovimiento(2_000L * (device.index + 1), device.index + 1)
    writes.record(device)
    advance(1.minutes)
  }
  invariants.check()
  assertEquals(
      emptyList(),
      invariants.violations().map { it.toString() },
      "the world starts healthy",
  )
  return Healthy(this, writes, invariants)
}

private fun Healthy.violated(): Set<Invariant> =
    invariants.violations().map { it.invariant }.toSet()

private fun SimDevice.write(vararg aggregates: SyncAggregate) = aggregates.forEach {
  inSession<TallybookDatabase>().upsertAggregateRaw(it)
}

/** Forgets what is waiting to be published, so a hand-made row stays this device's secret. */
private fun SimDevice.keepSecret() = inSession<TallybookDatabase>().syncQueries.deleteAllOutbox()

private fun SimDevice.stamp(ahead: Duration = Duration.ZERO): ChangeStamp =
    ChangeStamp.of((clock.trueNow() + ahead).toEpochMilliseconds(), 0, identity.node)

private fun movimiento(
    id: String,
    stamp: ChangeStamp,
    cuenta: String = CASH_ID,
    categoria: String = CATEGORIA_OTROS_ID,
    recurrencia: String? = null,
    fecha: String = "2026-01-05",
    deleted: Boolean = false,
    etiquetas: List<String> = emptyList(),
) =
    SyncAggregate.of(
        MovimientoRow(
            id = id,
            tipo = "GASTO",
            montoMinor = 1_000,
            fecha = fecha,
            descripcion = null,
            createdAt = "2026-01-05T00:00:00Z",
            titulo = "t-$id",
            categoriaId = categoria,
            cuentaId = cuenta,
            medioPago = "EFECTIVO",
            recurrenciaId = recurrencia,
            updatedAt = stamp.value,
            deletedAt = stamp.value.takeIf { deleted },
        ),
        etiquetas.mapIndexed { index, etiqueta ->
          MovimientoEtiquetaRow(id, etiqueta, index.toLong())
        },
    )

private fun cuenta(
    id: String,
    stamp: ChangeStamp,
    archived: Boolean = false,
    deleted: Boolean = false,
) =
    SyncAggregate.of(
        CuentaRow(
            id = id,
            nombre = "n-$id",
            tipo = "EFECTIVO",
            moneda = "COP",
            saldoInicialMinor = 0,
            diaCorte = null,
            color = "EMERALD",
            archivada = if (archived) 1 else 0,
            createdAt = "2026-01-05T00:00:00Z",
            updatedAt = stamp.value,
            deletedAt = stamp.value.takeIf { deleted },
        )
    )

private fun categoria(id: String, stamp: ChangeStamp, deleted: Boolean) =
    SyncAggregate.of(
        CategoriaRow(
            id = id,
            nombre = "c-$id",
            padreId = null,
            icono = "HOME",
            color = "BLUE",
            descripcion = null,
            origen = "usuario",
            oculta = 0,
            updatedAt = stamp.value,
            deletedAt = stamp.value.takeIf { deleted },
        )
    )

private fun etiqueta(id: String, stamp: ChangeStamp, deleted: Boolean) =
    SyncAggregate.of(
        EtiquetaRow(
            id,
            "e-$id",
            null,
            "2026-01-05T00:00:00Z",
            stamp.value,
            stamp.value.takeIf { deleted },
        )
    )

private fun presupuesto(id: String, categoria: String, stamp: ChangeStamp) =
    SyncAggregate.of(
        PresupuestoRow(id, categoria, "COP", 1_000, "2026-01-05T00:00:00Z", stamp.value, null)
    )

private fun transferencia(id: String, from: String, to: String, stamp: ChangeStamp) =
    SyncAggregate.of(
        TransferenciaRow(
            id,
            from,
            to,
            1_000,
            1_000,
            "2026-01-05",
            null,
            "2026-01-05T00:00:00Z",
            stamp.value,
            null,
        )
    )

private fun recurrencia(id: String, stamp: ChangeStamp, anchor: String, next: String) =
    SyncAggregate.of(
        RecurrenciaRow(
            id = id,
            tipo = "GASTO",
            montoMinor = 5_000,
            titulo = "r-$id",
            descripcion = null,
            categoriaId = CATEGORIA_OTROS_ID,
            cuentaId = CASH_ID,
            medioPago = "EFECTIVO",
            frecuencia = "MENSUAL",
            fechaAncla = anchor,
            proximaFecha = next,
            createdAt = "2026-01-05T00:00:00Z",
            updatedAt = stamp.value,
            deletedAt = null,
        )
    )

/** Uploads [envelope] through the production codec as a foreign writer would, via device [as]. */
private suspend fun SimWorld.upload(
    fileId: String,
    envelope: SyncEnvelope,
    corruptManifestDigest: Boolean = false,
    asDevice: Int = 1,
) {
  val encoded = assertIs<SyncEncodeResult.Encoded>(SyncCodec().encode(envelope))
  val base = envelope.base
  val properties =
      SyncFileProperties(
          kind = envelope.kind,
          datasetId = envelope.datasetId,
          node = envelope.node,
          formatVersion = SyncFileFormat.VERSION,
          sha256 = encoded.digests.sha256,
          contentHash = base?.contentHash,
          manifestSha256 =
              base?.let {
                manifestDigest(it.manifest + listOfNotNull("x".takeIf { corruptManifestDigest }))
              },
          supersedes = base?.supersedes.orEmpty(),
      )
  drive.view(asDevice).create(GRANT, fileId, properties, encoded.bytes)
}

private fun SimWorld.envelope(
    device: Int,
    aggregates: List<SyncAggregate>,
    base: SyncBaseInfo? = null,
) =
    SyncEnvelope(
        schemaVersion = SyncCodec.CURRENT_SCHEMA_VERSION,
        datasetId = this[device].session.dataset.id,
        ownerSubject = SIM_ACCOUNT.subject,
        node = this[device].identity.node,
        createdAt = this[device].clock.trueNow(),
        aggregates = aggregates.sortedBy { it.key },
        base = base,
    )

private fun baseInfo(
    aggregates: List<SyncAggregate>,
    manifest: List<String>,
    supersedes: List<String> = emptyList(),
) =
    SyncBaseInfo(
        manifest,
        supersedes,
        CanonicalContent.hash(aggregates.sortedBy { it.key }.asSequence()),
    )

class WorldInvariantsTest {
  @Test
  fun `a healthy world, edited and compacted on every device, violates nothing`() =
      runWorld(3) {
        associateFirst(Association.Seeds)
        join(1)
        join(2, guestMovimientos = 1)
        val writes = WriteLog()
        val invariants = WorldInvariants(this, writes)
        val ids = devices.map { it.insertMovimiento(1_000L * (it.index + 1), it.index + 1) }
        devices.forEach(writes::record)
        advance(2.minutes)
        settleToIdle("an edit on every device")
        devices[1].deleteMovimiento(ids[0])
        devices[2].editMovimiento(ids[1], 9_999, 2)
        devices.forEach(writes::record)
        advance(2.minutes)

        invariants.check()

        assertTrue(writes.entries.isNotEmpty())
        assertEquals(1, localHashes().toSet().size)
      }

  @Test
  fun `a world that raced to create holds every invariant when device 0 has the lower dataset`() =
      racedWorldHoldsEveryInvariant(listOf(listOf("a0a0a0a0-0000"), listOf("b0b0b0b0-0000")))

  @Test
  fun `a world that raced to create holds every invariant when device 1 has the lower dataset`() =
      racedWorldHoldsEveryInvariant(listOf(listOf("b0b0b0b0-0000"), listOf("a0a0a0a0-0000")))

  private fun racedWorldHoldsEveryInvariant(datasetIds: List<List<String>>) =
      runWorld(2, datasetIds = datasetIds) {
        val writes = WriteLog()
        associateBoth(guestMovimientos = 1)
        foregroundAll()
        advance(2.minutes)
        foregroundAll()
        writes.recordAll(this)

        WorldInvariants(this, writes).check()

        assertEquals(1, datasetIdsOpen().values.toSet().size)
      }

  @Test
  fun `a lost write is detected when a device keeps a row nobody else ever received`() =
      runWorld(2) {
        val healthy = healthy()
        val second = this[1]
        second.write(movimiento("m-secret", second.stamp()))
        second.keepSecret()
        healthy.writes.record(second)

        assertTrue(Invariant.NoLostWrite in healthy.violated())
        assertTrue(Invariant.Convergence in healthy.violated())
      }

  @Test
  fun `a diverged device is detected even though no write was logged`() =
      runWorld(2) {
        val healthy = healthy()
        this[1].write(movimiento("m-secret", this[1].stamp()))
        this[1].keepSecret()

        assertEquals(setOf(Invariant.Convergence), healthy.violated())
      }

  @Test
  fun `a log entry above everything the world holds is a lost write`() =
      runWorld(2) {
        val healthy = healthy()
        val ahead = movimiento("m-never-arrived", this[0].stamp(ahead = 1.minutes))
        healthy.writes.log(0, listOf(ahead))

        assertEquals(setOf(Invariant.NoLostWrite), healthy.violated())
      }

  @Test
  fun `the same stamp with other content is a lost write`() =
      runWorld(2) {
        val healthy = healthy()
        val own = this[0].liveMovimientos().keys.first()
        val held = aggregates(0).first { it.key.id == own }
        val other = (held.root as MovimientoRow).copy(montoMinor = 42)
        healthy.writes.log(0, listOf(SyncAggregate.of(other, held.children)))

        assertTrue(Invariant.NoLostWrite in healthy.violated())
      }

  @Test
  fun `a file deleted outside every manifest is an unproven delete`() =
      runWorld(2) {
        val healthy = healthy()
        devices.forEach { it.tuning.thresholds = CompactionThresholds(HIGH_COUNT, BYTES_OFF) }
        this[1].insertMovimiento(5_000, 9)
        this[1].backUpNow()
        val change = drive.audit.filterIsInstance<DriveEvent.Created>().last { it.device == 1 }.id

        drive.view(0).delete(GRANT, change)

        assertTrue(Invariant.DeleteProvenance in healthy.violated())
      }

  @Test
  fun `a manifest naming a file the base lacks passes provenance and fails the content check`() =
      runWorld(2) {
        val healthy = healthy()
        devices.forEach { it.tuning.thresholds = CompactionThresholds(HIGH_COUNT, BYTES_OFF) }
        this[1].insertMovimiento(5_000, 9)
        this[1].backUpNow()
        val change = drive.audit.filterIsInstance<DriveEvent.Created>().last { it.device == 1 }.id
        val content = aggregates(0).filter { it.stamp != ChangeStamp.SEED }
        upload(
            "forged-base",
            envelope(0, content, baseInfo(content, manifest = listOf(change))),
            asDevice = 0,
        )
        drive.view(0).deleteProbe = { DeleteEvidence(0, null, "forged-base", setOf(change)) }

        drive.view(0).delete(GRANT, change)

        val violated = healthy.violated()
        assertTrue(Invariant.DeleteContent in violated, "$violated")
        assertTrue(
            Invariant.DeleteProvenance !in violated,
            "provenance alone is satisfied: $violated",
        )
      }

  @Test
  fun `a manifest whose digest on Drive does not match is an unproven delete`() =
      runWorld(2) {
        val healthy = healthy()
        devices.forEach { it.tuning.thresholds = CompactionThresholds(HIGH_COUNT, BYTES_OFF) }
        this[1].insertMovimiento(5_000, 9)
        this[1].backUpNow()
        val change = drive.audit.filterIsInstance<DriveEvent.Created>().last { it.device == 1 }.id
        val content = aggregates(0).filter { it.stamp != ChangeStamp.SEED }
        upload(
            "forged-base",
            envelope(0, content, baseInfo(content, manifest = listOf(change))),
            corruptManifestDigest = true,
            asDevice = 0,
        )
        drive.view(0).deleteProbe = { DeleteEvidence(0, null, "forged-base", setOf(change)) }

        drive.view(0).delete(GRANT, change)

        assertTrue(Invariant.DeleteProvenance in healthy.violated())
      }

  @Test
  fun `a delete of a file a base only superseded is an unproven delete`() =
      runWorld(2) {
        val healthy = healthy()
        val oldBase = drive.propertiesById.entries.first { it.value.kind == SyncFileKind.Base }.key
        val content = aggregates(0).filter { it.stamp != ChangeStamp.SEED }
        upload(
            "newer-base",
            envelope(
                0,
                content,
                baseInfo(content, manifest = listOf(oldBase), supersedes = listOf(oldBase)),
            ),
            asDevice = 0,
        )
        drive.view(0).deleteProbe = { DeleteEvidence(0, null, "newer-base", setOf(oldBase)) }

        drive.view(0).delete(GRANT, oldBase)

        assertTrue(Invariant.DeleteProvenance in healthy.violated())
      }

  @Test
  fun `a foreign change inside a compaction's manifest and deletes is detected`() =
      runWorld(2) {
        val healthy = healthy()
        devices.forEach { it.tuning.thresholds = CompactionThresholds(HIGH_COUNT, BYTES_OFF) }
        val fromSeq = drive.audit.size
        this[1].insertMovimiento(5_000, 9)
        this[1].backUpNow()
        val change = drive.audit.filterIsInstance<DriveEvent.Created>().last { it.device == 1 }.id
        val content = aggregates(0).filter { it.stamp != ChangeStamp.SEED }
        upload(
            "forged-base",
            envelope(0, content, baseInfo(content, manifest = listOf(change))),
            asDevice = 0,
        )
        drive.view(0).deleteProbe = { DeleteEvidence(0, null, "forged-base", setOf(change)) }
        drive.view(0).delete(GRANT, change)
        healthy.invariants.watchForeignChange(change, compactor = 0, fromSeq = fromSeq)

        assertTrue(Invariant.ForeignChangeSurvives in healthy.violated())
      }

  @Test
  fun `a foreign change that survives its compaction passes`() =
      runWorld(2) {
        val healthy = healthy()
        devices.forEach { it.tuning.thresholds = CompactionThresholds(HIGH_COUNT, BYTES_OFF) }
        val fromSeq = drive.audit.size
        this[0].tuning.thresholds = CompactionThresholds(1, BYTES_OFF)
        this[0].insertMovimiento(1_234, 3)
        this[0].backUpNow()
        this[1].insertMovimiento(5_000, 9)
        this[1].backUpNow()
        val change = drive.audit.filterIsInstance<DriveEvent.Created>().last { it.device == 1 }.id
        healthy.invariants.watchForeignChange(change, compactor = 0, fromSeq = fromSeq)

        assertTrue(
            Invariant.ForeignChangeSurvives !in healthy.violated(),
            "${healthy.invariants.violations()}",
        )
      }

  @Test
  fun `a watched compaction that never made a base is reported`() =
      runWorld(2) {
        val healthy = healthy()
        healthy.invariants.watchForeignChange("f-0001", compactor = 0, fromSeq = drive.audit.size)

        assertEquals(setOf(Invariant.ForeignChangeSurvives), healthy.violated())
      }

  @Test
  fun `a second current base is a bound violation`() =
      runWorld(2) {
        val healthy = healthy()
        val content = aggregates(1).filter { it.stamp != ChangeStamp.SEED }
        upload("second-base", envelope(1, content, baseInfo(content, manifest = emptyList())))

        assertTrue(Invariant.Bounds in healthy.violated())
      }

  @Test
  fun `a file that is neither the base nor its protection is a bound violation`() =
      runWorld(2) {
        val healthy = healthy()
        devices.forEach { it.tuning.thresholds = CompactionThresholds(HIGH_COUNT, BYTES_OFF) }
        this[1].insertMovimiento(5_000, 9)
        this[1].backUpNow()

        assertTrue(Invariant.Bounds in healthy.violated())
      }

  @Test
  fun `changes left at rest beyond the threshold are a bound violation`() =
      runWorld(2) {
        val healthy = healthy()
        devices.forEach { it.tuning.thresholds = CompactionThresholds(HIGH_COUNT, BYTES_OFF) }
        repeat(3) {
          this[1].insertMovimiento(1_000L + it, 10 + it)
          this[1].backUpNow()
        }
        devices.forEach { it.tuning.thresholds = CompactionThresholds(3, BYTES_OFF) }

        assertTrue(
            healthy.invariants.violations().any {
              it.invariant == Invariant.Bounds && "change files are listed" in it.detail
            }
        )
      }

  @Test
  fun `an own stamp more than ten minutes ahead of Google's time is a bound violation unless poison`() =
      runWorld(2) {
        val healthy = healthy()
        val ahead = movimiento("m-ahead", this[1].stamp(ahead = 12.minutes))
        upload("ahead-change", envelope(1, listOf(ahead)))

        assertTrue(healthy.stampViolations().isNotEmpty())
        healthy.invariants.markPoison("ahead-change")
        assertEquals(emptyList(), healthy.stampViolations())
      }

  @Test
  fun `a device publishing its own write eleven minutes ahead is a bound violation`() =
      runWorld(2) {
        val healthy = healthy()
        upload("own-11", envelope(1, listOf(movimiento("m-own-11", this[1].stamp(11.minutes)))))
        upload("own-9", envelope(1, listOf(movimiento("m-own-9", this[1].stamp(9.minutes)))))

        val found = healthy.stampViolations()
        assertEquals(1, found.size, "$found")
        assertTrue("own-11" in found.single() && "device 1's own" in found.single())
      }

  @Test
  fun `a received stamp up to fifteen minutes ahead may be republished, beyond that may not`() =
      runWorld(2) {
        val healthy = healthy()
        val foreign = POISON_NODE
        fun received(id: String, ahead: Duration) =
            movimiento(
                id,
                ChangeStamp.of((this[0].clock.trueNow() + ahead).toEpochMilliseconds(), 0, foreign),
            )
        upload("received-14", envelope(1, listOf(received("m-r14", 14.minutes))))
        assertEquals(emptyList(), healthy.stampViolations())

        upload("received-16", envelope(1, listOf(received("m-r16", 16.minutes))))
        val found = healthy.stampViolations()
        assertEquals(1, found.size, "$found")
        assertTrue("received-16" in found.single() && "a received" in found.single())
      }

  @Test
  fun `a device that holds a row beyond the receive bound is a bound violation`() =
      runWorld(2) {
        val healthy = healthy()
        this[1].write(movimiento("m-held", this[1].stamp(ahead = 20.minutes)))
        this[1].keepSecret()

        assertTrue(
            healthy.invariants.violations().any {
              it.invariant == Invariant.Bounds && "receive bound" in it.detail
            }
        )
      }

  @Test
  fun `a poison file beyond the receive bound that a device applied or a base folded is reported`() =
      runWorld(2) {
        val healthy = healthy()
        val future =
            ChangeStamp.of(
                (this[0].clock.trueNow() + 40.minutes).toEpochMilliseconds(),
                0,
                POISON_NODE,
            )
        val row = movimiento("m-future", future)
        upload("future-poison", envelope(1, listOf(row)))
        healthy.invariants.markPoison("future-poison")
        assertEquals(emptyList(), healthy.stampViolations())

        this[0].write(row)
        this[0].keepSecret()
        assertTrue(healthy.stampViolations().any { "applied future-poison" in it })

        upload("folding-base", envelope(0, listOf(row), baseInfo(listOf(row), emptyList())))
        assertTrue(healthy.stampViolations().any { "folding-base folded future-poison" in it })
      }

  private fun Healthy.stampViolations() =
      invariants
          .violations()
          .filter {
            it.invariant == Invariant.Bounds &&
                ("ahead of Google" in it.detail ||
                    "receive bound" in it.detail ||
                    "applied" in it.detail ||
                    "folded" in it.detail)
          }
          .map { it.toString() }

  @Test
  fun `a quarantined poison file is in Drive but in no merge and no bound`() =
      runWorld(2) {
        val healthy = healthy()
        val poison = movimiento("m-poison", this[1].stamp(ahead = 30.minutes))
        upload("poison-change", envelope(1, listOf(poison)))
        devices.forEach {
          it.foreground()
          it.backUpNow()
        }
        advance(1.minutes)

        val unmarked = healthy.invariants.violations()
        assertTrue(unmarked.any { "quarantined" in it.detail }, "$unmarked")
        healthy.invariants.markPoison("poison-change")
        assertEquals(emptyList(), healthy.invariants.violations().map { it.toString() })

        healthy.invariants.check()
        assertTrue(drive.hasFile("poison-change"), "nothing deletes a quarantined file")
      }

  @Test
  fun `a declined unreadable file is left out of every merge without being named poison`() =
      runWorld(2) {
        val healthy = healthy()
        val bytes = "not a sync file".encodeToByteArray()
        drive
            .view(1)
            .create(
                GRANT,
                "unreadable-change",
                SyncFileProperties(
                    kind = SyncFileKind.Change,
                    datasetId = this[1].session.dataset.id,
                    node = this[1].identity.node,
                    formatVersion = SyncFileFormat.VERSION,
                    sha256 = sha256Digest().also { it.update(bytes) }.hex(),
                    contentHash = null,
                    manifestSha256 = null,
                    supersedes = emptyList(),
                ),
                bytes,
            )
        devices.forEach {
          it.foreground()
          it.backUpNow()
        }
        advance(1.minutes)
        assertTrue(
            healthy.invariants.violations().any { "unreadable-change" in it.detail },
            "quarantined as unreadable, nobody said why: ${healthy.invariants.violations()}",
        )

        devices.forEach { it.stateStore().declineAndResume(listOf("unreadable-change")) }

        assertEquals(emptyList(), healthy.invariants.violations().map { it.toString() })
      }

  @Test
  fun `a restamped row is re-logged and raises no false alarm`() =
      runWorld(2) {
        val healthy = healthy()
        val first = this[0]
        val stale = WriteLog()
        first.clock.skew = 30.minutes
        val id = first.insertMovimiento(7_000, 4)
        healthy.writes.record(first)
        stale.record(first)
        val loggedAhead = healthy.writes.entries.single { it.key.id == id }.stamp

        first.clock.skew = Duration.ZERO
        advance(30.seconds)
        first.backUpNow()
        healthy.writes.record(first)
        settleToIdle("the clock is right again")

        val restamped = aggregates(0).single { it.key.id == id }.stamp
        assertTrue(restamped < loggedAhead, "the clock guard lowered the stamp: $restamped")
        assertEquals(restamped, healthy.writes.entries.single { it.key.id == id }.stamp)
        assertTrue(
            Invariant.NoLostWrite !in healthy.violated(),
            "${healthy.invariants.violations()}",
        )
        assertTrue(
            Invariant.NoLostWrite in WorldInvariants(this, stale).violations().map { it.invariant },
            "a log that never re-logged the row would call it lost",
        )
      }

  @Test
  fun `an occurrence confirmed into two rows is detected`() =
      runWorld(2) {
        val healthy = healthy()
        val first = this[0]
        val anchor = LocalDate(2026, 1, 31)
        val occurrence = LocalDate(2026, 2, 28)
        val derived = ConfirmedOccurrence("rec-1", anchor, occurrence).movimientoId
        first.write(
            recurrencia("rec-1", first.stamp(), "2026-01-31", "2026-03-31"),
            movimiento(derived, first.stamp(), recurrencia = "rec-1", fecha = "2026-02-28"),
            movimiento("m-second-copy", first.stamp(), recurrencia = "rec-1", fecha = "2026-02-28"),
        )
        healthy.writes.confirmed("rec-1", anchor, occurrence)

        assertTrue(
            healthy.invariants.violations().any {
              it.invariant == Invariant.Occurrences && "2 live movimientos" in it.detail
            }
        )
      }

  @Test
  fun `a confirmed occurrence that exists once with an advanced template is accepted`() =
      runWorld(2) {
        val healthy = healthy()
        val first = this[0]
        val anchor = LocalDate(2026, 1, 31)
        val occurrence = LocalDate(2026, 2, 28)
        val derived = ConfirmedOccurrence("rec-1", anchor, occurrence).movimientoId
        first.write(
            recurrencia("rec-1", first.stamp(), "2026-01-31", "2026-03-31"),
            movimiento(derived, first.stamp(), recurrencia = "rec-1", fecha = "2026-02-28"),
        )
        healthy.writes.confirmed("rec-1", anchor, occurrence)
        first.backUpNow()
        settleToIdle("the occurrence")

        assertEquals(emptyList(), healthy.invariants.violations().map { it.toString() })
      }

  @Test
  fun `a template behind a confirmed occurrence is accepted and a confirmation that vanished is detected`() =
      runWorld(2) {
        val healthy = healthy()
        val first = this[0]
        val anchor = LocalDate(2026, 1, 31)
        val occurrence = LocalDate(2026, 2, 28)
        first.write(recurrencia("rec-1", first.stamp(), "2026-01-31", "2026-02-28"))
        healthy.writes.confirmed("rec-1", anchor, occurrence)

        val messages =
            healthy.invariants.violations().filter { it.invariant == Invariant.Occurrences }
        assertTrue(messages.isNotEmpty(), "the vanished confirmation is reported")
        assertTrue(messages.all { "lost the movimiento" in it.detail }, "$messages")
      }

  @Test
  fun `a live movimiento on a tombstoned cuenta is a missing repair`() = missingRepair { device ->
    device.write(
        cuenta("c-dead", device.stamp(), deleted = true),
        movimiento("m-on-dead", device.stamp(), cuenta = "c-dead"),
    )
  }

  @Test
  fun `a live movimiento on a missing cuenta is a missing repair`() = missingRepair { device ->
    device.write(movimiento("m-on-missing", device.stamp(), cuenta = "c-nowhere"))
  }

  @Test
  fun `a live transferencia on a tombstoned cuenta is a missing repair`() =
      missingRepair { device ->
        device.write(
            cuenta("c-dead", device.stamp(), deleted = true),
            transferencia("t-1", CASH_ID, "c-dead", device.stamp()),
        )
      }

  @Test
  fun `no live non-archived cuenta is a missing repair`() = missingRepair { device ->
    device.write(
        *aggregates(device.index)
            .filter { it.root is CuentaRow }
            .map { cuenta(it.key.id, device.stamp(), archived = true) }
            .toTypedArray()
    )
  }

  @Test
  fun `a live movimiento on a tombstoned custom categoria is a missing repair`() =
      missingRepair { device ->
        device.write(
            categoria("k-dead", device.stamp(), deleted = true),
            movimiento("m-on-dead", device.stamp(), categoria = "k-dead"),
        )
      }

  @Test
  fun `a live presupuesto on a tombstoned custom categoria is a missing repair`() =
      missingRepair { device ->
        device.write(
            categoria("k-dead", device.stamp(), deleted = true),
            presupuesto("p-1", "k-dead", device.stamp()),
        )
      }

  @Test
  fun `a live movimiento linked to a tombstoned etiqueta is a missing repair`() =
      missingRepair { device ->
        device.write(
            etiqueta("e-dead", device.stamp(), deleted = true),
            movimiento("m-tagged", device.stamp(), etiquetas = listOf("e-dead")),
        )
      }

  @Test
  fun `two live presupuestos for one categoria and moneda are a missing repair`() =
      missingRepair { device ->
        device.write(
            presupuesto("p-1", CATEGORIA_OTROS_ID, device.stamp()),
            presupuesto("p-2", CATEGORIA_OTROS_ID, device.stamp()),
        )
      }

  private fun missingRepair(damage: SimWorld.(SimDevice) -> Unit) =
      runWorld(2) {
        val healthy = healthy()
        assertTrue(Invariant.Repairs !in healthy.violated())

        damage(this[0])

        assertTrue(Invariant.Repairs in healthy.violated(), "${healthy.invariants.violations()}")
      }

  @Test
  fun `a data layer failure and a merge invariant event are detected, a hash mismatch only without lag`() =
      runWorld(2) {
        val healthy = healthy()
        this[0].failures.failures += "SYNC_APPLY: IllegalStateException"
        assertTrue(Invariant.CleanDataLayer in healthy.violated())
        this[0].failures.failures.clear()
        assertEquals(emptySet(), healthy.violated())

        this[1].telemetry.event(SyncReport(SyncEventKey.MERGE_INVARIANT))
        assertTrue(Invariant.CleanDataLayer in healthy.violated())
        this[1].telemetry.events.clear()

        this[1].telemetry.event(SyncReport(SyncEventKey.HASH_MISMATCH))
        assertTrue(Invariant.CleanDataLayer in healthy.violated())
        healthy.invariants.listingLagInjected = true
        assertEquals(emptySet(), healthy.violated())
      }

  @Test
  fun `a failed check prints the seed, the devices, Drive's history and the log`() =
      runWorld(2, seed = 77) {
        val healthy = healthy()
        this[1].write(movimiento("m-secret", this[1].stamp()))
        this[1].keepSecret()

        val failure = assertFailsWith<AssertionError> { healthy.invariants.assertHolds() }

        val text = failure.message.orEmpty()
        assertTrue("seed=77" in text && "per-device state" in text, text)
        assertTrue("Drive history" in text && "log:" in text, text)
      }

  /** A window of [device] that holds its lock from now on, its local marker persisted at once. */
  private fun SimWorld.lockedWindow(
      device: Int,
      kind: ErasureKind = ErasureKind.Erase,
      marked: Boolean = true,
  ): ErasureWindow =
      ErasureWindow(device, drive.audit.size, kind, drive.view(device).calls.size).also {
        if (marked) it.markedAt = it.startSeq
        this[device].erasureWindows += it
      }

  private fun markerOf(named: DatasetId) = EraseMarkerData(setOf(named), AT, "Sim")

  private val AT = Instant.fromEpochSeconds(1_800_000_000)

  /** Device [by] creates the erase marker [id] naming [named]. */
  private suspend fun SimWorld.writeMarker(by: Int, id: String, named: DatasetId) {
    drive.view(by).createEraseMarker(GRANT, id, markerOf(named))
  }

  /** The erasure delete an erasing device's evidence marks. */
  private fun SimWorld.erasingDeletes(device: Int) {
    drive.view(device).deleteProbe = {
      DeleteEvidence(device, null, null, emptySet(), erasing = true)
    }
  }

  private suspend fun SimWorld.aChange(device: Int = 1, minor: Long = 5_000): String {
    devices.forEach { it.tuning.thresholds = CompactionThresholds(HIGH_COUNT, BYTES_OFF) }
    this[device].insertMovimiento(minor, 9)
    this[device].backUpNow()
    return drive.audit.filterIsInstance<DriveEvent.Created>().last { it.device == device }.id
  }

  @Test
  fun `a sync file created inside the erasure of its own device is flagged`() =
      runWorld(2) {
        val healthy = healthy()
        val fromSeq = drive.audit.size
        lockedWindow(0)

        this[0].insertMovimiento(5_000, 9)
        this[0].backUpNow()

        val created =
            drive.audit.filterIsInstance<DriveEvent.Created>().filter {
              it.device == 0 && it.isSyncFile && it.seq >= fromSeq
            }
        assertTrue(created.isNotEmpty(), "the device published nothing")
        assertTrue(Invariant.ErasureSilence in healthy.violated(), "${healthy.violated()}")
        healthy.invariants.markInFlight(*created.map { it.id }.toTypedArray())
        assertTrue(
            Invariant.ErasureSilence !in healthy.violated(),
            "a create already on the wire before the erasure is allowed",
        )
      }

  @Test
  fun `a sync file created by a reacting device after its intent is flagged like an erasing one`() =
      runWorld(2) {
        val healthy = healthy()
        lockedWindow(1, ErasureKind.Reaction)

        this[1].insertMovimiento(5_000, 9)
        this[1].backUpNow()

        assertTrue(Invariant.ErasureSilence in healthy.violated(), "${healthy.violated()}")
      }

  @Test
  fun `a sync file created by another device or after the record was cleared is not flagged`() =
      runWorld(2) {
        val healthy = healthy()
        val window = lockedWindow(0)
        this[1].insertMovimiento(5_000, 9)
        this[1].backUpNow()
        assertTrue(Invariant.ErasureSilence !in healthy.violated(), "another device's create")

        window.clearedAt = drive.audit.size
        this[0].insertMovimiento(5_001, 10)
        this[0].backUpNow()

        assertTrue(
            Invariant.ErasureSilence !in healthy.violated(),
            "a create after the record was cleared",
        )
      }

  @Test
  fun `an erasure delete before any marker of its device is flagged`() =
      runWorld(2) {
        val healthy = healthy()
        val change = aChange()
        lockedWindow(0)
        erasingDeletes(0)

        drive.view(0).delete(GRANT, change)

        val violated = healthy.violated()
        assertTrue(Invariant.ErasureOrder in violated, "$violated")
        assertTrue(Invariant.MarkerFirst in violated, "$violated")
      }

  @Test
  fun `an erasure delete after its marker was created and read back is accepted`() =
      runWorld(2) {
        val healthy = healthy()
        val change = aChange()
        val dataset = this[0].session.dataset.id
        lockedWindow(0)
        erasingDeletes(0)
        writeMarker(0, "marker-1", dataset)
        drive.view(0).metadata(GRANT, "marker-1")

        drive.view(0).delete(GRANT, change)

        val violated = healthy.violated()
        assertTrue(
            violated.none { it == Invariant.ErasureOrder || it == Invariant.MarkerFirst },
            "an erasure delete after its marker: $violated",
        )
        assertTrue(Invariant.DeleteProvenance !in violated, "$violated")
      }

  @Test
  fun `a first delete sent before the marker was read back is flagged`() =
      runWorld(2) {
        val healthy = healthy()
        val change = aChange()
        val dataset = this[0].session.dataset.id
        lockedWindow(0)
        erasingDeletes(0)
        writeMarker(0, "marker-1", dataset)

        drive.view(0).delete(GRANT, change)

        assertTrue(Invariant.MarkerFirst in healthy.violated(), "${healthy.violated()}")
        assertTrue(Invariant.ErasureOrder !in healthy.violated(), "the marker was created first")
      }

  @Test
  fun `an erasure delete outside every erasure is flagged`() =
      runWorld(2) {
        val healthy = healthy()
        val change = aChange()
        val dataset = this[0].session.dataset.id
        lockedWindow(0).clearedAt = drive.audit.size
        erasingDeletes(0)
        writeMarker(0, "marker-1", dataset)

        drive.view(0).delete(GRANT, change)

        assertTrue(Invariant.ErasureOrder in healthy.violated(), "${healthy.violated()}")
      }

  @Test
  fun `an erasure that deletes a base after a change it found beside it is flagged`() =
      runWorld(2) {
        val healthy = healthy()
        devices.forEach { it.tuning.thresholds = CompactionThresholds(HIGH_COUNT, BYTES_OFF) }
        this[1].insertMovimiento(5_000, 9)
        this[1].backUpNow()
        val found = drive.propertiesById
        val change = found.entries.first { it.value.kind == SyncFileKind.Change }.key
        val bases = found.entries.filter { it.value.kind == SyncFileKind.Base }.map { it.key }
        lockedWindow(0)
        erasingDeletes(0)
        writeMarker(0, "marker-1", this[0].session.dataset.id)
        drive.view(0).metadata(GRANT, "marker-1")

        drive.view(0).delete(GRANT, change)
        assertTrue(
            Invariant.ErasureOrder !in healthy.violated(),
            "a change on its own breaks no rule: ${healthy.violated()}",
        )
        bases.forEach { drive.view(0).delete(GRANT, it) }

        assertTrue(Invariant.ErasureOrder in healthy.violated(), "${healthy.violated()}")
        healthy.invariants.listingLagInjected = true
        assertTrue(
            Invariant.ErasureOrder !in healthy.violated(),
            "a lagging listing may show the bases late",
        )
      }

  @Test
  fun `deleting an erase marker is flagged`() =
      runWorld(2) {
        val healthy = healthy()
        writeMarker(0, "marker-1", datasetId(PLANTED_DATASET))

        drive.view(1).delete(GRANT, "marker-1")

        assertTrue(Invariant.MarkerKept in healthy.violated(), "${healthy.violated()}")
        assertTrue(
            Invariant.DeleteProvenance !in healthy.violated(),
            "a marker delete is judged by one rule only",
        )
      }

  @Test
  fun `a delete of a marked dataset's file needs a marker created before it`() =
      runWorld(2) {
        val healthy = healthy()
        val change = aChange()
        val dataset = this[0].session.dataset.id
        val another = aChange(minor = 5_001)

        drive.view(0).delete(GRANT, change)
        assertTrue(Invariant.DeleteProvenance in healthy.violated(), "no marker, no manifest")

        writeMarker(0, "marker-1", dataset)
        assertTrue(
            Invariant.MarkerAuthority in healthy.violated(),
            "a delete that came before the marker is no sweep: ${healthy.violated()}",
        )

        drive.view(1).delete(GRANT, another)
        val violated = healthy.invariants.violations().filter { it.detail.contains(another) }
        assertEquals(emptyList(), violated.map { it.toString() }, "a sweep after the marker")
      }

  @Test
  fun `a sync file created after its device listed past a marker for its dataset is a revival`() =
      runWorld(2) {
        val healthy = healthy()
        val planted = datasetId(PLANTED_DATASET)
        val late = syncFileProperties(planted)
        drive.view(1).list(GRANT)
        writeMarker(0, "marker-1", planted)
        drive.view(1).list(GRANT)
        drive.view(1).createRaw("revived", late, byteArrayOf(1))

        assertTrue(Invariant.NoRevival in healthy.violated(), "${healthy.violated()}")
        assertTrue(
            healthy.text(Invariant.NoRevival).contains("after its device listed past it"),
            healthy.text(Invariant.NoRevival),
        )
      }

  @Test
  fun `a create sent before the marker is in flight and must be gone once someone lists`() =
      runWorld(2) {
        val healthy = healthy()
        val planted = datasetId(PLANTED_DATASET)
        drive.view(1).list(GRANT)
        writeMarker(0, "marker-1", planted)
        drive.view(1).createRaw("on-the-wire", syncFileProperties(planted), byteArrayOf(1))

        val violated = healthy.violated()
        assertTrue(
            violated.none { it == Invariant.NoRevival && "created" in healthy.text(it) },
            "a create whose device listed before the marker is in flight: $violated",
        )
        assertTrue(Invariant.NoRevival in violated, "it must be gone once someone lists")

        healthy.invariants.markResidual("on-the-wire")
        assertTrue(Invariant.NoRevival !in healthy.violated(), "the declared residual")
      }

  @Test
  fun `a device that still holds a dataset a marker names has not reacted`() =
      runWorld(2) {
        val healthy = healthy()
        val dataset = this[1].session.dataset.id
        writeMarker(0, "marker-1", datasetId(PLANTED_DATASET))
        assertTrue(Invariant.ReactionComplete !in healthy.violated())

        writeMarker(0, "marker-2", dataset)

        val violated =
            healthy.invariants.violations().filter { it.invariant == Invariant.ReactionComplete }
        assertEquals(
            setOf(0, 1),
            violated.map { it.detail.substringAfter("device ").first().digitToInt() }.toSet(),
        )
      }

  @Test
  fun `a guest file that changed across an erase is flagged only when it had a baseline`() =
      runWorld(2) {
        val healthy = healthy()
        this[1].holdGuestRows(1)
        healthy.invariants.guest.baseline(this[1])

        healthy.invariants.guest.verify(this[1])
        assertTrue(Invariant.GuestUntouched !in healthy.violated(), "nothing changed")

        healthy.invariants.guest.baseline(this[1])
        val file = LocalDataBed(this[1].dataDirectory).databaseFile(Dataset.Guest)
        file.appendBytes(byteArrayOf(0))
        healthy.invariants.guest.verify(this[1])

        assertTrue(Invariant.GuestUntouched in healthy.violated(), "${healthy.violated()}")
      }

  private fun syncFileProperties(dataset: DatasetId): Map<String, String> =
      mapOf(
          "tallybookKind" to "change",
          "datasetId" to dataset.value,
          "node" to "ffffffffffffffff",
          "formatVersion" to "1",
          "sha256" to "0".repeat(64),
      )

  private fun Healthy.text(invariant: Invariant): String =
      invariants.violations().filter { it.invariant == invariant }.joinToString { it.detail }
}
