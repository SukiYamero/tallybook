package com.kurobello.tallybook.core.data.dataset

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first

/**
 * The Drive dataset of each account that a join already found to need a newer app than this one, so
 * the next launch shows the update-required sheet instead of joining it again: every join closes
 * the guest, blocks the screen and downloads everything only to end the same way.
 *
 * An entry holds only while this app's supported schema is the one it was recorded under and Drive
 * still names the same dataset, so it never hides a dataset that has become joinable. No member
 * throws.
 */
internal interface UpdateRequiredLedger {
  suspend fun remember(subject: String, dataset: DatasetId)

  /**
   * Whether a join of [target], the dataset Drive names for [subject] now (`null`: none), already
   * ended update-required on this app's schema. An entry that no longer matches is dropped. An
   * unreadable ledger answers `false`: the worst case is a join that ends where it ended before.
   */
  suspend fun isRemembered(subject: String, target: DatasetId?): Boolean

  suspend fun forget(subject: String)

  companion object {
    val None: UpdateRequiredLedger =
        object : UpdateRequiredLedger {
          override suspend fun remember(subject: String, dataset: DatasetId) = Unit

          override suspend fun isRemembered(subject: String, target: DatasetId?) = false

          override suspend fun forget(subject: String) = Unit
        }
  }
}

/**
 * One preference per account in the device DataStore, valued `"<schema>#<dataset ID>"`. It is keyed
 * by subject, so another account never sees it, and it holds no token or content.
 */
internal class DeviceUpdateRequiredLedger(
    private val deviceDataStore: DataStore<Preferences>,
    private val supportedSchema: Int = SyncCodec.CURRENT_SCHEMA_VERSION,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : UpdateRequiredLedger {
  override suspend fun remember(subject: String, dataset: DatasetId) {
    edit { it[keyOf(subject)] = "$supportedSchema$SEPARATOR${dataset.value}" }
  }

  override suspend fun isRemembered(subject: String, target: DatasetId?): Boolean {
    val stored = stored(subject) ?: return false
    val holds = target != null && stored == "$supportedSchema$SEPARATOR${target.value}"
    if (!holds) forget(subject)
    return holds
  }

  override suspend fun forget(subject: String) {
    edit { it.remove(keyOf(subject)) }
  }

  /** `null` when nothing is stored or the ledger cannot be read. */
  @Suppress("TooGenericExceptionCaught")
  private suspend fun stored(subject: String): String? =
      try {
        deviceDataStore.data.first()[keyOf(subject)]
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        failures.onFailure(DataOperation.DATASET_UPDATE_REQUIRED_LEDGER, error)
        null
      }

  @Suppress("TooGenericExceptionCaught")
  private suspend fun edit(change: (MutablePreferences) -> Unit) {
    try {
      failures.onWrite(DataOperation.DATASET_UPDATE_REQUIRED_LEDGER)
      deviceDataStore.edit(change)
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      failures.onFailure(DataOperation.DATASET_UPDATE_REQUIRED_LEDGER, error)
    }
  }

  private companion object {
    const val SEPARATOR = '#'

    fun keyOf(subject: String) = stringPreferencesKey("update_required_join_$subject")
  }
}
