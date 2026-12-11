package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.CategoriaRepositoryImpl
import com.kurobello.tallybook.core.data.MonedaPrincipalRepositoryImpl
import com.kurobello.tallybook.core.data.MovimientoRepositoryImpl
import com.kurobello.tallybook.core.data.TestChangeClock
import com.kurobello.tallybook.core.data.seedReferences
import com.kurobello.tallybook.core.model.Categoria
import com.kurobello.tallybook.core.model.CategoryIcon
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.MovimientoChanges
import com.kurobello.tallybook.core.model.TipoMovimiento
import com.kurobello.tallybook.core.model.sync.AggregateKey
import com.kurobello.tallybook.core.model.sync.MovimientoRow
import com.kurobello.tallybook.core.model.sync.SyncRoot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate

class SyncOutboxTriggersTest {

  @Test
  fun `every stamped table has an insert trigger and a stamp-conditional update trigger`() =
      withSyncDatabase { db ->
        val stamped = db.stampedTables()
        val triggers =
            db.strings(
                "SELECT tbl_name || '|' || replace(sql, char(10), ' ') FROM sqlite_master WHERE type = 'trigger'"
            )

        assertTrue(stamped.isNotEmpty())
        stamped.forEach { table ->
          val own = triggers.filter { it.startsWith("$table|") }
          assertEquals(2, own.size, "$table triggers")
          assertTrue(own.any { "AFTER INSERT ON $table " in it }, "$table insert trigger")
          assertTrue(
              own.any { "AFTER UPDATE ON $table WHEN new.updated_at IS NOT old.updated_at " in it },
              "$table update trigger",
          )
        }
        assertEquals(stamped.size * 2, triggers.size, "triggers on tables without a stamp")
      }

  @Test
  fun `each stamped table enqueues its root on insert and stamp change but not on a no-op write`() =
      withSyncDatabase { db ->
        db.stampedTables().forEach { table ->
          val sample =
              checkNotNull(SyncRowSamples.roots[table]) { "$table needs a sample row" }.first()
                  as SyncRoot

          db.database.upsertRaw(sample)
          assertEquals(setOf(sample.key), db.outbox().filterTable(table), "$table insert")

          db.clearOutbox()
          db.execute("UPDATE $table SET updated_at = updated_at")
          assertEquals(emptySet(), db.outbox(), "$table update without a new stamp")

          db.execute("UPDATE $table SET updated_at = '${SyncRowSamples.stamp(9_000_000_000_000)}'")
          assertEquals(setOf(sample.key), db.outbox(), "$table update with a new stamp")
        }
      }

  @Test
  fun `a movimiento insert update delete and restore each enqueue the root`() =
      withSyncDatabase { db ->
        db.database.seedReferences(emptyList(), listOf("tag_a", "tag_b"))
        val repository =
            MovimientoRepositoryImpl(db.database, Dispatchers.Unconfined, TestChangeClock())
        val original = movimiento("mov", etiquetaIds = listOf("tag_a"))
        val root = AggregateKey("movimiento", "mov")

        fun assertEnqueued(step: String, write: suspend () -> Any) {
          db.clearOutbox()
          runBlocking { write() }
          assertEquals(setOf(root), db.outbox(), step)
        }

        assertEnqueued("insert") { repository.insert(original) }
        assertEnqueued("update") {
          repository.update("mov", original.changes().copy(titulo = "cena"))
        }
        var captured: Movimiento? = null
        assertEnqueued("delete") {
          captured = (repository.deleteAndCapture("mov") as DataOutcome.Success).data
        }
        assertEnqueued("restore") { repository.restoreDeleted(checkNotNull(captured)) }
      }

  @Test
  fun `a tag link only change enqueues the movimiento and not the link`() = withSyncDatabase { db ->
    db.database.seedReferences(emptyList(), listOf("tag_a", "tag_b"))
    val repository =
        MovimientoRepositoryImpl(db.database, Dispatchers.Unconfined, TestChangeClock())
    val original = movimiento("mov", etiquetaIds = listOf("tag_a"))
    runBlocking { repository.insert(original) }
    db.clearOutbox()

    runBlocking {
      repository.update("mov", original.changes().copy(etiquetaIds = listOf("tag_a", "tag_b")))
    }

    assertEquals(setOf(AggregateKey("movimiento", "mov")), db.outbox())
  }

  @Test
  fun `an unchanged primary currency and a seed localization enqueue nothing`() =
      withSyncDatabase { db ->
        val preferences =
            MonedaPrincipalRepositoryImpl(db.database, Dispatchers.Unconfined, TestChangeClock())
        val categorias =
            CategoriaRepositoryImpl(
                db.database,
                Dispatchers.Unconfined,
                { "custom" },
                TestChangeClock(),
            )
        val comida =
            Categoria("cat_comida", "Comida", null, CategoryIcon.UTENSILS, CategoryTint.AMBER)
        runBlocking {
          preferences.set(Moneda.COP)
          categorias.ensureSeeded(listOf(comida))
        }
        db.clearOutbox()

        runBlocking {
          assertEquals(DataOutcome.Success(Unit), preferences.set(Moneda.COP))
          assertEquals(
              DataOutcome.Success(Unit),
              categorias.localizeSeeded(listOf(comida.copy(nombre = "Food"))),
          )
        }

        assertEquals(emptySet(), db.outbox())
      }

  @Test
  fun `seed writes are enqueued too and carry the seed stamp for capture to drop`() =
      withSyncDatabase { db ->
        db.database.seedReferences(emptyList(), emptyList())

        val outbox = db.outbox()

        assertTrue(AggregateKey("categoria", "cat_comida") in outbox)
        assertEquals(
            listOf("0000000000000-0000-0000000000000000"),
            db.strings("SELECT DISTINCT updated_at FROM categoria"),
        )
      }

  @Test
  fun `writes that commit out of stamp order both reach the outbox`() = withSyncDatabase { db ->
    val earlier = movimientoRow("mov-earlier", SyncRowSamples.stamp(1_000_000_000_001))
    val later = movimientoRow("mov-later", SyncRowSamples.stamp(1_000_000_000_002))

    // The transaction holding the lower stamp commits last; a max-stamp watermark would skip it.
    db.database.transaction { db.database.upsertRaw(later) }
    db.database.transaction { db.database.upsertRaw(earlier) }

    assertEquals(setOf(earlier.key, later.key), db.outbox())
  }

  @Test
  fun `a rolled back write leaves the outbox untouched`() = withSyncDatabase { db ->
    db.database.transaction {
      db.database.upsertRaw(movimientoRow("mov-a", SyncRowSamples.stamp(1_000_000_000_001)))
      rollback()
    }

    assertEquals(emptySet(), db.outbox())
  }

  private fun Set<AggregateKey>.filterTable(table: String): Set<AggregateKey> =
      filterTo(mutableSetOf()) { it.table == table }

  private fun SyncTestDatabase.stampedTables(): List<String> =
      strings(
          "SELECT m.name FROM sqlite_master m, pragma_table_info(m.name) p " +
              "WHERE m.type = 'table' AND p.name = 'updated_at' ORDER BY m.name"
      )

  private fun movimientoRow(id: String, stamp: String): SyncRoot =
      (SyncRowSamples.roots.getValue("movimiento").first() as MovimientoRow).copy(
          id = id,
          updatedAt = stamp,
          deletedAt = null,
      )

  private fun Movimiento.changes() =
      MovimientoChanges(
          tipo,
          monto,
          fecha,
          categoriaId,
          etiquetaIds,
          titulo,
          descripcion,
          cuentaId,
          medio,
      )

  private fun movimiento(id: String, etiquetaIds: List<String> = emptyList()) =
      Movimiento(
          id = id,
          tipo = TipoMovimiento.GASTO,
          monto = Money(500, Moneda.COP),
          fecha = LocalDate(2026, 9, 5),
          categoriaId = "cat_comida",
          titulo = null,
          descripcion = null,
          createdAt = Instant.parse("2026-09-05T12:00:00Z"),
          cuentaId = Cuenta.defaultCashId(Moneda.COP),
          medio = MedioPago.EFECTIVO,
          etiquetaIds = etiquetaIds,
      )
}
