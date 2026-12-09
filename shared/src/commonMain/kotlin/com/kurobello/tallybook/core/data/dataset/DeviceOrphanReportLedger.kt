package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * The ledger as one string-set preference in the device DataStore, entries `"<id>#<reason>"`. A
 * failed read answers "report" (a lost report is worse than a repeated one) and a failed write is
 * dropped; recovery never waits on, or fails because of, this file.
 */
internal class DeviceOrphanReportLedger(
    private val deviceDataStore: DataStore<Preferences>,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : OrphanReportLedger {
  override suspend fun shouldReport(id: DatasetId, reason: OrphanKeepReason): Boolean =
      stored()?.contains(entry(id, reason))?.not() ?: true

  override suspend fun markReported(id: DatasetId, reason: OrphanKeepReason) {
    edit { it + entry(id, reason) }
  }

  override suspend fun forget(entries: Set<Pair<DatasetId, OrphanKeepReason>>) {
    if (entries.isEmpty()) return
    val gone = entries.mapTo(mutableSetOf()) { (id, reason) -> entry(id, reason) }
    edit { it - gone }
  }

  override suspend fun entries(): Set<Pair<DatasetId, OrphanKeepReason>> =
      stored().orEmpty().mapNotNullTo(mutableSetOf(), ::parse)

  /** `null` when the ledger cannot be read. */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun stored(): Set<String>? =
      try {
        deviceDataStore.data.first()[KEY].orEmpty()
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        failures.onFailure(DataOperation.DATASET_ORPHAN_LEDGER, error)
        null
      }

  @Suppress("TooGenericExceptionCaught")
  private suspend fun edit(transform: (Set<String>) -> Set<String>) {
    try {
      failures.onWrite(DataOperation.DATASET_ORPHAN_LEDGER)
      deviceDataStore.edit { it[KEY] = transform(it[KEY].orEmpty()) }
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.DATASET_ORPHAN_LEDGER, error)
    }
  }

  private companion object {
    val KEY = stringSetPreferencesKey("reported_orphans")
    const val SEPARATOR = '#'

    fun entry(id: DatasetId, reason: OrphanKeepReason) = "$id$SEPARATOR${reason.name}"

    fun parse(raw: String): Pair<DatasetId, OrphanKeepReason>? {
      val id = DatasetId.parse(raw.substringBeforeLast(SEPARATOR, missingDelimiterValue = ""))
      val name = raw.substringAfterLast(SEPARATOR, missingDelimiterValue = "")
      val reason = OrphanKeepReason.entries.firstOrNull { it.name == name }
      return if (id != null && reason != null) id to reason else null
    }
  }
}
