package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.TestChangeClock
import com.kurobello.tallybook.core.model.ChangeStamp
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.CanonicalContent
import com.kurobello.tallybook.core.model.sync.CategoriaRow
import com.kurobello.tallybook.core.model.sync.CuentaRow
import com.kurobello.tallybook.core.model.sync.EtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.PresupuestoRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaEtiquetaRow
import com.kurobello.tallybook.core.model.sync.RecurrenciaRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.TransferenciaRow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private const val REPAIR_BASE_MILLIS = 1_767_261_600_000 + 1_000_000
private const val REPAIR_NODE_A = "00000000000000aa"
private const val REPAIR_NODE_B = "00000000000000bb"

private fun repairClock(offset: Long = 0, node: String = REPAIR_NODE_A) =
    TestChangeClock(startEpochMillis = REPAIR_BASE_MILLIS + offset, node = node)

private fun aCuenta(
    id: String,
    stamp: String,
    deleted: Boolean = false,
    archivada: Long = 0,
    moneda: String = "COP",
) =
    SyncAggregate.of(
        CuentaRow(
            id = id,
            nombre = "Nombre $id",
            tipo = "BANCO",
            moneda = moneda,
            saldoInicialMinor = 5_000,
            diaCorte = null,
            color = "BLUE",
            archivada = archivada,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = stamp,
            deletedAt = stamp.takeIf { deleted },
        )
    )

private fun movimiento(
    id: String,
    stamp: String,
    cuentaId: String = "cue-live",
    categoriaId: String = "cat-live",
    deleted: Boolean = false,
    tags: List<String> = emptyList(),
    tipo: String = "GASTO",
    amount: Long = 1_000,
) =
    SyncAggregate.of(
        MovimientoRow(
            id = id,
            tipo = tipo,
            montoMinor = amount,
            fecha = "2026-01-01",
            descripcion = null,
            createdAt = "2026-01-01T00:00:00Z",
            titulo = null,
            categoriaId = categoriaId,
            cuentaId = cuentaId,
            medioPago = "EFECTIVO",
            recurrenciaId = null,
            updatedAt = stamp,
            deletedAt = stamp.takeIf { deleted },
        ),
        tags.mapIndexed { index, tag -> etiquetaLink(id, tag, index.toLong()) },
    )

private fun transferencia(id: String, origen: String, destino: String, stamp: String) =
    SyncAggregate.of(
        TransferenciaRow(
            id = id,
            cuentaOrigenId = origen,
            cuentaDestinoId = destino,
            montoOrigenMinor = 700,
            montoDestinoMinor = 700,
            fecha = "2026-01-02",
            descripcion = null,
            createdAt = "2026-01-02T00:00:00Z",
            updatedAt = stamp,
            deletedAt = null,
        )
    )

private fun categoria(
    id: String,
    stamp: String,
    deleted: Boolean = false,
    origen: String = "usuario",
) =
    SyncAggregate.of(
        CategoriaRow(
            id = id,
            nombre = "Nombre $id",
            padreId = null,
            icono = "UTENSILS",
            color = "EMERALD",
            descripcion = null,
            origen = origen,
            oculta = 0,
            updatedAt = stamp,
            deletedAt = stamp.takeIf { deleted },
        )
    )

private fun etiqueta(id: String, stamp: String, deleted: Boolean = false) =
    SyncAggregate.of(
        EtiquetaRow(
            id = id,
            nombre = "Nombre $id",
            descripcion = null,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = stamp,
            deletedAt = stamp.takeIf { deleted },
        )
    )

private fun recurrencia(
    id: String,
    stamp: String,
    cuentaId: String,
    tags: List<String> = emptyList(),
) =
    SyncAggregate.of(
        RecurrenciaRow(
            id = id,
            tipo = "GASTO",
            montoMinor = 99_000,
            titulo = "Plan",
            descripcion = null,
            categoriaId = "cat-live",
            cuentaId = cuentaId,
            medioPago = "DEBITO",
            frecuencia = "MENSUAL",
            fechaAncla = "2026-01-31",
            proximaFecha = "2026-02-28",
            createdAt = "2026-01-31T00:00:00Z",
            updatedAt = stamp,
            deletedAt = null,
        ),
        tags.mapIndexed { index, tag -> RecurrenciaEtiquetaRow(id, tag, index.toLong()) },
    )

private fun presupuesto(
    id: String,
    stamp: String,
    categoriaId: String = "cat-live",
    moneda: String = "COP",
    deleted: Boolean = false,
) =
    SyncAggregate.of(
        PresupuestoRow(
            id = id,
            categoriaId = categoriaId,
            moneda = moneda,
            montoMinor = 50_000,
            createdAt = "2026-01-01T00:00:00Z",
            updatedAt = stamp,
            deletedAt = stamp.takeIf { deleted },
        )
    )

private fun SyncLocalStoreFixture.byKey(): Map<String, SyncAggregate> =
    database.selectAllAggregates().associateBy { "${it.key.table}:${it.key.id}" }

private fun SyncLocalStoreFixture.row(table: String, id: String): SyncAggregate =
    checkNotNull(byKey()["$table:$id"]) { "$table:$id is missing" }

private fun SyncLocalStoreFixture.cuentaRow(id: String): CuentaRow =
    row("cuenta", id).root as CuentaRow

private fun SyncLocalStoreFixture.run(clock: TestChangeClock = repairClock()): Int =
    SyncRepairs.run(database, clock)

private fun SyncLocalStoreFixture.contentHash(): String =
    CanonicalContent.hash(database.selectAllAggregates().asSequence())

/** A live active cuenta, so a fixture only exercises the rule under test. */
private fun SyncLocalStoreFixture.writeLiveCuenta() = write(aCuenta("cue-live", ownStamp(1)))

class SyncRepairsTest {

  @Test
  fun `a cuenta deleted on one device while another adds a movimiento is revived archived`() =
      withLocalStore { fixture ->
        fixture.writeLiveCuenta()
        fixture.write(
            aCuenta("cue-gone", foreignStamp(5), deleted = true),
            movimiento("mov-new", ownStamp(6), cuentaId = "cue-gone", amount = 1_234),
        )
        fixture.clearOutbox()
        val clock = repairClock()

        assertEquals(1, fixture.run(clock))

        val revived = fixture.cuentaRow("cue-gone")
        assertEquals(null, revived.deletedAt)
        assertEquals(1L, revived.archivada)
        assertEquals(clock.issuedStamps.single().value, revived.updatedAt)
        assertEquals("Nombre cue-gone", revived.nombre)
        assertEquals(5_000L, revived.saldoInicialMinor)
        assertEquals("BANCO", revived.tipo)
        assertEquals("COP", revived.moneda)
      }

  @Test
  fun `a cuenta that only a transferencia references is revived archived`() =
      withLocalStore { fixture ->
        fixture.writeLiveCuenta()
        fixture.write(
            aCuenta("cue-origen", foreignStamp(5), deleted = true),
            aCuenta("cue-destino", foreignStamp(6), deleted = true),
            aCuenta("cue-unused", foreignStamp(7), deleted = true),
            transferencia("tra-1", "cue-origen", "cue-live", ownStamp(8)),
            transferencia("tra-2", "cue-live", "cue-destino", ownStamp(9)),
        )

        assertEquals(2, fixture.run())

        assertEquals(1L, fixture.cuentaRow("cue-origen").archivada)
        assertEquals(null, fixture.cuentaRow("cue-origen").deletedAt)
        assertEquals(1L, fixture.cuentaRow("cue-destino").archivada)
        assertEquals(null, fixture.cuentaRow("cue-destino").deletedAt)
        assertNotEquals(null, fixture.cuentaRow("cue-unused").deletedAt)
      }

  @Test
  fun `a deleted movimiento does not keep its tombstoned cuenta alive`() =
      withLocalStore { fixture ->
        fixture.writeLiveCuenta()
        fixture.write(
            aCuenta("cue-gone", foreignStamp(5), deleted = true),
            movimiento("mov-dead", ownStamp(6), cuentaId = "cue-gone", deleted = true),
        )

        assertEquals(0, fixture.run())
        assertNotEquals(null, fixture.cuentaRow("cue-gone").deletedAt)
      }

  @Test
  fun `the revived cuenta keeps the balance its movimientos and transferencias give it`() =
      withLocalStore { fixture ->
        fixture.writeLiveCuenta()
        fixture.write(
            aCuenta("cue-gone", foreignStamp(5), deleted = true),
            movimiento("mov-gasto", ownStamp(6), cuentaId = "cue-gone", amount = 1_234),
            movimiento(
                "mov-ingreso",
                ownStamp(7),
                cuentaId = "cue-gone",
                tipo = "INGRESO",
                amount = 9_000,
            ),
            transferencia("tra-1", "cue-live", "cue-gone", ownStamp(8)),
        )

        fixture.run()

        val saldo =
            fixture.database.saldoQueries.selectCuentaSaldos().executeAsList().single {
              it.id == "cue-gone"
            }
        assertEquals(1_234L, saldo.gastos_minor)
        assertEquals(9_000L, saldo.ingresos_minor)
        assertEquals(700L, saldo.entradas_minor)
        assertEquals(0L, saldo.salidas_minor)
        assertEquals(5_000L, saldo.saldo_inicial_minor)
      }

  @Test
  fun `a custom categoria deleted while a movimiento or presupuesto uses it is revived hidden`() =
      withLocalStore { fixture ->
        fixture.writeLiveCuenta()
        fixture.write(
            categoria("cat-by-mov", foreignStamp(5), deleted = true),
            categoria("cat-by-pre", foreignStamp(6), deleted = true),
            categoria("cat-unused", foreignStamp(7), deleted = true),
            categoria("cat-system", foreignStamp(8), deleted = true, origen = "sistema"),
            movimiento("mov-1", ownStamp(9), categoriaId = "cat-by-mov"),
            movimiento("mov-2", ownStamp(10), categoriaId = "cat-system"),
            presupuesto("pre-1", ownStamp(11), categoriaId = "cat-by-pre"),
        )

        assertEquals(2, fixture.run())

        for (id in listOf("cat-by-mov", "cat-by-pre")) {
          val revived = fixture.row("categoria", id).root as CategoriaRow
          assertEquals(null, revived.deletedAt, id)
          assertEquals(1L, revived.oculta, id)
          assertEquals("Nombre $id", revived.nombre)
        }
        assertNotEquals(null, fixture.row("categoria", "cat-unused").root.deletedAt)
        assertNotEquals(null, fixture.row("categoria", "cat-system").root.deletedAt)
        assertEquals(
            "cat-by-mov",
            (fixture.row("movimiento", "mov-1").root as MovimientoRow).categoriaId,
        )
      }

  @Test
  fun `links to a tombstoned etiqueta are removed and the root is bumped`() =
      withLocalStore { fixture ->
        fixture.writeLiveCuenta()
        fixture.write(
            etiqueta("tag-gone", foreignStamp(5), deleted = true),
            etiqueta("tag-live", foreignStamp(6)),
            movimiento("mov-1", ownStamp(7), tags = listOf("tag-gone", "tag-live")),
            movimiento("mov-clean", ownStamp(8), tags = listOf("tag-live")),
            movimiento("mov-dead", ownStamp(9), deleted = true, tags = listOf("tag-gone")),
            recurrencia("rec-1", ownStamp(10), "cue-live", tags = listOf("tag-gone", "tag-live")),
        )
        val clock = repairClock()

        assertEquals(2, fixture.run(clock))

        val movimiento = fixture.row("movimiento", "mov-1")
        assertEquals(
            listOf("tag-live"),
            movimiento.children.map { (it as MovimientoEtiquetaRow).etiquetaId },
        )
        assertEquals(clock.issuedStamps[0].value, movimiento.root.updatedAt)
        assertEquals(null, movimiento.root.deletedAt)
        val recurrencia = fixture.row("recurrencia", "rec-1")
        assertEquals(
            listOf("tag-live"),
            recurrencia.children.map { (it as RecurrenciaEtiquetaRow).etiquetaId },
        )
        assertEquals(clock.issuedStamps[1].value, recurrencia.root.updatedAt)
        assertEquals(ownStamp(8), fixture.row("movimiento", "mov-clean").root.updatedAt)
        assertEquals(1, fixture.row("movimiento", "mov-dead").children.size)
        assertEquals(ownStamp(9), fixture.row("movimiento", "mov-dead").root.updatedAt)
      }

  @Test
  fun `of two live presupuestos for one categoria and moneda the highest stamp stays`() =
      withLocalStore { fixture ->
        fixture.writeLiveCuenta()
        fixture.write(
            presupuesto("pre-old", ownStamp(5)),
            presupuesto("pre-new", foreignStamp(8)),
            presupuesto("pre-mid", ownStamp(6)),
            presupuesto("pre-usd", ownStamp(4), moneda = "USD"),
            presupuesto("pre-other", ownStamp(3), categoriaId = "cat-other"),
            presupuesto("pre-dead", ownStamp(2), deleted = true),
        )
        val clock = repairClock()

        assertEquals(2, fixture.run(clock))

        assertEquals(null, fixture.row("presupuesto", "pre-new").root.deletedAt)
        assertEquals(foreignStamp(8), fixture.row("presupuesto", "pre-new").root.updatedAt)
        for (id in listOf("pre-old", "pre-mid")) {
          val loser = fixture.row("presupuesto", id).root
          assertIs<String>(loser.deletedAt)
          assertEquals(loser.updatedAt, loser.deletedAt)
          assertTrue(loser.updatedAt in clock.issuedStamps.map { it.value })
        }
        assertEquals(null, fixture.row("presupuesto", "pre-usd").root.deletedAt)
        assertEquals(null, fixture.row("presupuesto", "pre-other").root.deletedAt)
      }

  @Test
  fun `a categoria revived by rule 2 does not change which duplicate presupuesto stays`() =
      withLocalStore { fixture ->
        fixture.writeLiveCuenta()
        fixture.write(
            categoria("cat-gone", foreignStamp(5), deleted = true),
            presupuesto("pre-old", ownStamp(6), categoriaId = "cat-gone"),
            presupuesto("pre-new", foreignStamp(7), categoriaId = "cat-gone"),
        )

        assertEquals(2, fixture.run())

        assertEquals(1L, (fixture.row("categoria", "cat-gone").root as CategoriaRow).oculta)
        assertEquals(null, fixture.row("presupuesto", "pre-new").root.deletedAt)
        assertNotEquals(null, fixture.row("presupuesto", "pre-old").root.deletedAt)
      }

  @Test
  fun `when every live cuenta is archived the highest-stamped one is unarchived`() =
      withLocalStore { fixture ->
        fixture.write(
            aCuenta("cue-a", ownStamp(5), archivada = 1),
            aCuenta("cue-b", foreignStamp(9), archivada = 1),
            aCuenta("cue-c", ownStamp(7), archivada = 1),
            aCuenta("cue-dead", foreignStamp(20), deleted = true),
        )

        assertEquals(1, fixture.run())

        assertEquals(0L, fixture.cuentaRow("cue-b").archivada)
        assertEquals(null, fixture.cuentaRow("cue-b").deletedAt)
        assertEquals(1L, fixture.cuentaRow("cue-a").archivada)
        assertEquals(1L, fixture.cuentaRow("cue-c").archivada)
        assertNotEquals(null, fixture.cuentaRow("cue-dead").deletedAt)
      }

  @Test
  fun `when no cuenta is live the most recently stamped tombstone is revived active`() =
      withLocalStore { fixture ->
        fixture.write(
            aCuenta("cue-a", ownStamp(5), deleted = true),
            aCuenta("cue-b", foreignStamp(9), deleted = true, archivada = 1),
            aCuenta("cue-c", ownStamp(7), deleted = true),
        )

        assertEquals(1, fixture.run())

        val revived = fixture.cuentaRow("cue-b")
        assertEquals(null, revived.deletedAt)
        assertEquals(0L, revived.archivada)
        assertNotEquals(null, fixture.cuentaRow("cue-a").deletedAt)
        assertNotEquals(null, fixture.cuentaRow("cue-c").deletedAt)
      }

  @Test
  fun `rule 5 sees the cuentas rule 1 revives and writes each cuenta once`() =
      withLocalStore { fixture ->
        fixture.write(
            aCuenta("cue-live", ownStamp(5), archivada = 1),
            aCuenta("cue-gone", foreignStamp(9), deleted = true),
            movimiento("mov-1", ownStamp(10), cuentaId = "cue-gone"),
        )
        val clock = repairClock()

        assertEquals(1, fixture.run(clock))

        assertEquals(1, clock.issuedStamps.size)
        val revived = fixture.cuentaRow("cue-gone")
        assertEquals(null, revived.deletedAt)
        assertEquals(0L, revived.archivada)
        assertEquals(1L, fixture.cuentaRow("cue-live").archivada)
      }

  @Test
  fun `a revived archived cuenta alone does not count as active`() = withLocalStore { fixture ->
    fixture.write(
        aCuenta("cue-live", foreignStamp(30), archivada = 1),
        aCuenta("cue-gone", ownStamp(5), deleted = true),
        movimiento("mov-1", ownStamp(10), cuentaId = "cue-gone"),
    )

    assertEquals(2, fixture.run())

    assertEquals(0L, fixture.cuentaRow("cue-live").archivada)
    assertEquals(1L, fixture.cuentaRow("cue-gone").archivada)
    assertEquals(null, fixture.cuentaRow("cue-gone").deletedAt)
  }

  @Test
  fun `a recurrencia that references a tombstoned cuenta or categoria is left alone`() =
      withLocalStore { fixture ->
        fixture.writeLiveCuenta()
        fixture.write(
            aCuenta("cue-gone", foreignStamp(5), deleted = true),
            categoria("cat-gone", foreignStamp(6), deleted = true),
            recurrencia("rec-1", ownStamp(7), "cue-gone"),
        )
        val before = fixture.byKey()
        val clock = repairClock()

        assertEquals(0, fixture.run(clock))

        assertEquals(before, fixture.byKey())
        assertEquals(emptyList(), clock.issuedStamps)
      }

  @Test
  fun `a run with nothing wrong writes nothing and issues no stamp`() = withLocalStore { fixture ->
    fixture.writeLiveCuenta()
    fixture.write(
        categoria("cat-live", ownStamp(2)),
        movimiento("mov-1", ownStamp(3)),
        presupuesto("pre-1", ownStamp(4)),
    )
    fixture.clearOutbox()
    val before = fixture.byKey()
    val clock = repairClock()

    assertEquals(0, fixture.run(clock))

    assertEquals(before, fixture.byKey())
    assertEquals(emptyList(), clock.issuedStamps)
    assertEquals(emptySet(), fixture.outbox())
  }

  @Test
  fun `a second run writes nothing`() = withLocalStore { fixture ->
    fixture.write(
        aCuenta("cue-live", ownStamp(5), archivada = 1),
        aCuenta("cue-gone", foreignStamp(9), deleted = true),
        categoria("cat-gone", foreignStamp(5), deleted = true),
        etiqueta("tag-gone", foreignStamp(5), deleted = true),
        movimiento(
            "mov-1",
            ownStamp(10),
            cuentaId = "cue-gone",
            categoriaId = "cat-gone",
            tags = listOf("tag-gone"),
        ),
        presupuesto("pre-old", ownStamp(6)),
        presupuesto("pre-new", foreignStamp(7)),
    )

    assertTrue(fixture.run() > 0)
    val repaired = fixture.byKey()

    assertEquals(0, fixture.run(repairClock(offset = 10_000)))
    assertEquals(repaired, fixture.byKey())
  }

  @Test
  fun `repaired rows are in the outbox with the clock's node and above every merged stamp`() =
      withLocalStore { fixture ->
        fixture.writeLiveCuenta()
        fixture.write(
            aCuenta("cue-gone", foreignStamp(5), deleted = true),
            movimiento("mov-1", ownStamp(6), cuentaId = "cue-gone"),
            presupuesto("pre-old", ownStamp(7)),
            presupuesto("pre-new", foreignStamp(8)),
        )
        val merged = fixture.byKey().values.maxOf { it.stamp }
        fixture.clearOutbox()

        fixture.run()

        assertEquals(
            setOf(AggregateKey("cuenta", "cue-gone"), AggregateKey("presupuesto", "pre-old")),
            fixture.outbox(),
        )
        for (key in fixture.outbox()) {
          val stamp = fixture.byKey().getValue("${key.table}:${key.id}").stamp
          assertTrue(stamp > merged)
          assertEquals(REPAIR_NODE_A, stamp.value.takeLast(16))
        }
      }

  @Test
  fun `a SEED row is never rewritten`() = withLocalStore { fixture ->
    fixture.write(
        aCuenta("cue-seed", SEED_STAMP, deleted = true),
        movimiento("mov-1", ownStamp(6), cuentaId = "cue-seed"),
        presupuesto("pre-seed", SEED_STAMP),
        presupuesto("pre-own", ownStamp(7)),
    )
    val before = fixture.byKey()

    assertEquals(0, fixture.run())

    assertEquals(before, fixture.byKey())
  }

  @Test
  fun `two devices that repair the same merged rows concurrently converge`() = withLocalStore { a ->
    withLocalStore { b ->
      val preRepair =
          arrayOf(
              aCuenta("cue-live", ownStamp(5), archivada = 1),
              aCuenta("cue-gone", foreignStamp(9), deleted = true),
              aCuenta("cue-other", ownStamp(6), deleted = true),
              categoria("cat-gone", foreignStamp(5), deleted = true),
              etiqueta("tag-gone", foreignStamp(5), deleted = true),
              movimiento(
                  "mov-1",
                  ownStamp(10),
                  cuentaId = "cue-gone",
                  categoriaId = "cat-gone",
                  tags = listOf("tag-gone"),
              ),
              presupuesto("pre-old", ownStamp(6), categoriaId = "cat-gone"),
              presupuesto("pre-new", foreignStamp(7), categoriaId = "cat-gone"),
          )
      a.write(*preRepair)
      b.write(*preRepair)

      val repairedByA = a.run(repairClock(offset = 0, node = REPAIR_NODE_A))
      val repairedByB = b.run(repairClock(offset = 777, node = REPAIR_NODE_B))
      assertEquals(repairedByA, repairedByB)
      assertTrue(repairedByA > 0)
      assertNotEquals(a.contentHash(), b.contentHash(), "only the stamps differ at this point")

      assertIs<DataOutcome.Success<Unit>>(
          a.store.mergeIn(b.database.selectAllAggregates().asSequence())
      )
      assertIs<DataOutcome.Success<Unit>>(
          b.store.mergeIn(a.database.selectAllAggregates().asSequence())
      )

      assertEquals(a.contentHash(), b.contentHash())
      assertEquals(a.byKey(), b.byKey())
      assertEquals(0, a.run(repairClock(offset = 50_000, node = REPAIR_NODE_A)))
      assertEquals(0, b.run(repairClock(offset = 50_000, node = REPAIR_NODE_B)))
      assertEquals(a.contentHash(), b.contentHash())
    }
  }

  @Test
  fun `the plan is the same whatever the stamps the repairs will carry`() {
    val first = ChangeStamp.of(REPAIR_BASE_MILLIS, 0, REPAIR_NODE_A)
    val second = ChangeStamp.of(REPAIR_BASE_MILLIS + 5, 0, REPAIR_NODE_B)
    val input =
        RepairInput(
            cuentas = listOf((aCuenta("cue-a", ownStamp(5), deleted = true).root as CuentaRow)),
            tombstonedCuentaIdsInUse = setOf("cue-a"),
            tombstonedCategoriasInUse = emptyList(),
            tombstonedEtiquetaIds = emptySet(),
            linkedAggregates = emptyList(),
            sharedPresupuestos = emptyList(),
        )

    val plan = RepairRules.plan(input)

    assertEquals(plan, RepairRules.plan(input))
    val contentOf = { stamp: ChangeStamp ->
      (plan.single().stampedWith(stamp).root as CuentaRow).copy(updatedAt = "")
    }
    assertEquals(contentOf(first), contentOf(second))
  }
}
