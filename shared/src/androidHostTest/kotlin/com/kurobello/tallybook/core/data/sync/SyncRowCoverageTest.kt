package com.kurobello.tallybook.core.data.sync

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.sync.MovimientoEtiquetaRow
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncChild
import com.kurobello.tallybook.core.model.sync.SyncRoot
import com.kurobello.tallybook.core.model.sync.SyncTable
import com.kurobello.tallybook.core.model.sync.SyncTables
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.descriptors.PrimitiveKind

/**
 * Discovers the synced schema from SQLite itself, so a table or column added without serializer
 * support fails here instead of silently dropping out of the backup.
 */
class SyncRowCoverageTest {

  private val allowlist =
      setOf(
          "android_metadata",
          "sqlite_sequence",
          "sync_applied_file",
          "sync_base_manifest",
          "sync_cleanup",
          "sync_outbox",
          "sync_quarantine",
          "sync_staged",
          "sync_staged_plan",
          "sync_state",
      )

  @Test
  fun `schema tables minus the allowlist equal the synced tables`() = withDatabase { driver, _ ->
    val schemaTables =
        driver.queryStrings("SELECT name FROM sqlite_master WHERE type = 'table'").toSet() -
            allowlist

    assertEquals(SyncTables.all.map { it.name }.toSet(), schemaTables)
  }

  @Test
  fun `each table's columns equal its row type's elements in order`() = withDatabase { driver, _ ->
    SyncTables.all.forEach { table ->
      assertEquals(
          elementNames(table),
          driver.columns(table.name).map { it.name },
          "${table.name} columns",
      )
    }
  }

  @Test
  fun `each column's type and nullability match its row type`() = withDatabase { driver, _ ->
    SyncTables.all.forEach { table ->
      val descriptor = table.serializer.descriptor
      driver.columns(table.name).forEachIndexed { index, column ->
        val element = descriptor.getElementDescriptor(index)
        val expectedKind =
            when (column.type) {
              "TEXT" -> PrimitiveKind.STRING
              "INTEGER" -> PrimitiveKind.LONG
              else -> error("${table.name}.${column.name} has unsupported type ${column.type}")
            }
        assertEquals(expectedKind, element.kind, "${table.name}.${column.name} kind")
        assertEquals(
            !column.notNull && !column.primaryKey,
            element.isNullable,
            "${table.name}.${column.name} nullability",
        )
      }
    }
  }

  @Test
  fun `roots are exactly the tables with an updated_at column`() = withDatabase { driver, _ ->
    val stamped =
        SyncTables.all.filter { table ->
          driver.columns(table.name).any { it.name == "updated_at" }
        }

    assertEquals(SyncTables.roots.map { it.name }, stamped.map { it.name })
    assertEquals(
        SyncTables.roots.map { it.name }.toSet(),
        SyncRowSamples.roots.keys,
        "a root table needs sample rows",
    )
    assertEquals(
        SyncTables.children.map { it.name }.toSet(),
        SyncRowSamples.children.keys,
        "a child table needs sample rows",
    )
  }

  @Test
  fun `selectMaxChangeStamp sees every stamped table`() = withDatabase { driver, database ->
    val highest = SyncRowSamples.stamp(9_000_000_000_000)
    SyncTables.roots.forEach { table ->
      SyncTables.roots.forEach { database.deleteAllRaw(it) }
      database.upsertRaw(SyncRowSamples.roots.getValue(table.name).first() as SyncRoot)
      driver.execute(null, "UPDATE ${table.name} SET updated_at = '$highest'", 0)

      assertEquals(
          highest,
          database.changeStampQueries.selectMaxChangeStamp().executeAsOne().max_stamp,
          "${table.name} is missing from selectMaxChangeStamp",
      )
    }
  }

  @Test
  fun `raw upsert and select round trip every root table keeping stamps and nulls`() =
      withDatabase { driver, database ->
        SyncTables.roots.forEach { table ->
          val samples = SyncRowSamples.roots.getValue(table.name)
          samples.forEach { database.upsertRaw(it as SyncRoot) }

          assertEquals(
              samples.associateBy { it.key }.toSortedMap().values.toList(),
              database.selectAllRaw(table),
              "${table.name} round trip",
          )
        }
        SyncTables.all.forEach { table -> assertNullsAndValuesStored(driver, table) }
      }

  @Test
  fun `raw upsert of an existing id replaces the row`() = withDatabase { driver, database ->
    val overwritten = SyncRowSamples.stamp(9_000_000_000_000)
    SyncTables.roots.forEach { table ->
      val sample = SyncRowSamples.roots.getValue(table.name).first() as SyncRoot
      database.upsertRaw(sample)
      driver.execute(null, "UPDATE ${table.name} SET updated_at = '$overwritten'", 0)
      database.upsertRaw(sample)

      assertEquals(listOf(sample), database.selectAllRaw(table), "${table.name} replaced")
    }
  }

  @Test
  fun `select by ids returns only those rows in id order`() = withDatabase { _, database ->
    SyncTables.roots.forEach { table ->
      SyncRowSamples.roots.getValue(table.name).forEach { database.upsertRaw(it as SyncRoot) }
      val all = database.selectAllRaw(table)
      val wanted = all.map { it.key.id }.reversed().take(1)

      assertEquals(
          all.filter { it.key.id in wanted },
          database.selectRawByIds(table, wanted),
          "${table.name} by ids",
      )
      assertEquals(emptyList(), database.selectRawByIds(table, listOf("absent")))
    }
  }

  @Test
  fun `children round trip by owner and replacement drops the old ones`() =
      withDatabase { _, database ->
        SyncTables.children.forEach { table ->
          val samples = SyncRowSamples.children.getValue(table.name).map { it as SyncChild }
          samples
              .groupBy { it.parentId }
              .forEach { (rootId, owned) -> database.replaceChildrenRaw(table, rootId, owned) }

          assertEquals(
              samples.sortedBy { it.key },
              database.selectAllRaw(table),
              "${table.name} round trip",
          )

          val rootId = samples.first().parentId
          val others = samples.filter { it.parentId != rootId }
          database.replaceChildrenRaw(table, rootId, emptyList())

          assertEquals(others.sortedBy { it.key }, database.selectAllRaw(table))
          assertEquals(
              others.sortedBy { it.key },
              database.selectRawByIds(table, others.map { it.parentId }.distinct()),
          )
        }
      }

  @Test
  fun `aggregates group children under their roots and survive a write read cycle`() =
      withDatabase { _, database ->
        val roots =
            SyncTables.roots.flatMap {
              SyncRowSamples.roots.getValue(it.name).distinctBy { row -> row.key }
            }
        val children = SyncTables.children.flatMap { SyncRowSamples.children.getValue(it.name) }
        val aggregates =
            groupAggregates(roots.map { it as SyncRoot }, children.map { it as SyncChild })

        assertEquals(roots.size, aggregates.size)
        assertEquals(
            listOf("tag-a", "tag-b"),
            aggregates
                .single { it.key.id == "mov-b" }
                .children
                .map { (it as MovimientoEtiquetaRow).etiquetaId },
        )
        assertEquals(emptyList(), aggregates.single { it.key.id == "cat-a" }.children)

        aggregates.forEach { database.upsertAggregateRaw(it) }

        assertEquals(aggregates.sortedBy { it.key }, database.selectAllAggregates())
      }

  @Test
  fun `writing an aggregate replaces its children`() = withDatabase { _, database ->
    val roots = SyncRowSamples.roots.getValue(SyncTables.Movimiento.name)
    val children = SyncRowSamples.children.getValue(SyncTables.MovimientoEtiqueta.name)
    val full =
        groupAggregates(roots.map { it as SyncRoot }, children.map { it as SyncChild }).first {
          it.children.isNotEmpty()
        }
    database.upsertAggregateRaw(full)

    val bare = SyncAggregate.of(full.root)
    database.upsertAggregateRaw(bare)

    assertEquals(
        bare,
        database.selectAllAggregates().single { it.key == full.key },
    )
    assertEquals(
        emptyList(),
        database.selectAllRaw(SyncTables.MovimientoEtiqueta).filter {
          it is SyncChild && it.parentId == full.key.id
        },
    )
  }

  @Test
  fun `delete all empties a table`() = withDatabase { _, database ->
    SyncTables.roots.forEach {
      database.upsertRaw(SyncRowSamples.roots.getValue(it.name).first() as SyncRoot)
    }
    SyncTables.all.forEach { database.deleteAllRaw(it) }

    SyncTables.all.forEach { assertEquals(emptyList(), database.selectAllRaw(it), it.name) }
  }

  private fun assertNullsAndValuesStored(driver: SqlDriver, table: SyncTable<*>) {
    // The preference table holds one row, so its two samples cannot show a null and a value
    // together.
    if (table == SyncTables.DatasetPreference) return
    driver
        .columns(table.name)
        .filter { it.nullable }
        .forEach { column ->
          val nulls =
              driver.queryLongs("SELECT count(*) FROM ${table.name} WHERE ${column.name} IS NULL")
          val values =
              driver.queryLongs(
                  "SELECT count(*) FROM ${table.name} WHERE ${column.name} IS NOT NULL"
              )
          assertTrue(
              nulls.single() > 0 && values.single() > 0,
              "${table.name}.${column.name} samples need both a null and a value",
          )
        }
  }

  private data class Column(
      val name: String,
      val type: String,
      val notNull: Boolean,
      val primaryKey: Boolean,
  ) {
    val nullable: Boolean
      get() = !notNull && !primaryKey
  }

  private fun elementNames(table: SyncTable<*>): List<String> {
    val descriptor = table.serializer.descriptor
    return (0 until descriptor.elementsCount).map { descriptor.getElementName(it) }
  }

  private fun SqlDriver.columns(table: String): List<Column> =
      executeQuery(
              null,
              "PRAGMA table_info($table)",
              { cursor ->
                val rows = mutableListOf<Column>()
                while (cursor.next().value) {
                  rows +=
                      Column(
                          name = requireNotNull(cursor.getString(1)),
                          type = requireNotNull(cursor.getString(2)),
                          notNull = cursor.getLong(3) == 1L,
                          primaryKey = requireNotNull(cursor.getLong(5)) > 0L,
                      )
                }
                QueryResult.Value(rows)
              },
              0,
          )
          .value

  private fun SqlDriver.queryStrings(sql: String): List<String> =
      executeQuery(
              null,
              sql,
              { cursor ->
                val rows = mutableListOf<String>()
                while (cursor.next().value) rows += requireNotNull(cursor.getString(0))
                QueryResult.Value(rows)
              },
              0,
          )
          .value

  private fun SqlDriver.queryLongs(sql: String): List<Long> =
      executeQuery(
              null,
              sql,
              { cursor ->
                val rows = mutableListOf<Long>()
                while (cursor.next().value) rows += requireNotNull(cursor.getLong(0))
                QueryResult.Value(rows)
              },
              0,
          )
          .value

  private fun withDatabase(block: (SqlDriver, TallybookDatabase) -> Unit) {
    JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).use { driver ->
      TallybookDatabase.Schema.create(driver)
      block(driver, TallybookDatabase(driver))
    }
  }
}
