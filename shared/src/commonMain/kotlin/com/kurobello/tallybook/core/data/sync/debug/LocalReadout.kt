package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.sync.SyncLocalStore
import com.kurobello.tallybook.core.data.sync.selectAllRaw
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.sync.SyncRoot
import com.kurobello.tallybook.core.model.sync.SyncTable
import com.kurobello.tallybook.core.model.sync.SyncTables
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

private const val HASH_PREFIX_LENGTH = 12

/**
 * What the Sync tools compare between two devices: the start of the canonical content hash, the
 * live rows by table, and this installation's node.
 */
internal class LocalReadout(
    private val localStore: SyncLocalStore,
    private val database: TallybookDatabase,
    private val dispatcher: CoroutineDispatcher,
    private val node: suspend () -> DataOutcome<String>,
) {
  /** `null` when the hash could not be read. */
  suspend fun hashPrefix(): String? =
      (localStore.localHash() as? DataOutcome.Success)?.data?.hash?.take(HASH_PREFIX_LENGTH)

  /** The rows that are not tombstones, from one snapshot of the dataset's database. */
  suspend fun rowCounts(): RowCounts =
      withContext(dispatcher) {
        database.transactionWithResult {
          RowCounts(
              movimiento = live(SyncTables.Movimiento),
              cuenta = live(SyncTables.Cuenta),
              categoria = live(SyncTables.Categoria),
              etiqueta = live(SyncTables.Etiqueta),
          )
        }
      }

  /** `null` when the installation node could not be read. */
  suspend fun node(): String? = (node.invoke() as? DataOutcome.Success)?.data

  private fun live(table: SyncTable<*>): Int =
      database.selectAllRaw(table).count { (it as SyncRoot).deletedAt == null }
}
