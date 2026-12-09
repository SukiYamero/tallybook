package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncRoot
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

class SyncChangeSignalTest {

  @Test
  fun `a write to every stamped table wakes the change signal`() = withSyncDatabase { db ->
    val tables = db.stampedTables()
    assertTrue(tables.isNotEmpty())

    runBlocking {
      val seen = Channel<Unit>(Channel.UNLIMITED)
      val collecting =
          launch(Dispatchers.Unconfined) { db.store.changes().collect { seen.send(it) } }

      tables.forEach { table ->
        val sample = SyncRowSamples.roots.getValue(table).first() as SyncRoot
        db.database.upsertRaw(sample)
        assertNotNull(withTimeoutOrNull(2.seconds) { seen.receive() }, "$table write")
      }
      collecting.cancel()
    }
  }

  @Test
  fun `the outbox triggers' own inserts and sync state writes are not changes`() =
      withSyncDatabase { db ->
        runBlocking {
          val seen = Channel<Unit>(Channel.UNLIMITED)
          val collecting =
              launch(Dispatchers.Unconfined) { db.store.changes().collect { seen.send(it) } }

          db.database.syncQueries.deleteAllOutbox()
          db.database.syncQueries.updateMissingStreakReset()

          assertNull(withTimeoutOrNull(300.milliseconds) { seen.receive() })
          collecting.cancel()
        }
      }

  private fun SyncTestDatabase.stampedTables(): List<String> =
      strings(
          "SELECT m.name FROM sqlite_master m, pragma_table_info(m.name) p " +
              "WHERE m.type = 'table' AND p.name = 'updated_at' ORDER BY m.name"
      )
}
