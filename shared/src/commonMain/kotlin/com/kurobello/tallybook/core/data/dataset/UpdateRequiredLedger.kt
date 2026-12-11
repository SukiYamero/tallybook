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
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The Drive dataset of each account that a join already found to need a newer app than this one, so
 * the next launch shows the update-required sheet instead of joining it again: every join closes
 * the guest, blocks the screen and downloads everything only to end the same way.
 *
 * An entry is only a hint that must never block a dataset this app can read. It holds only while
 * this app's schema and version are the ones it was recorded under, Drive still names the same
 * dataset and every file the join was refused on is still listed: an app update, a replaced base or
 * an erased dataset all end it, while the files the newer device adds next to them do not. No
 * member throws.
 */
internal interface UpdateRequiredLedger {
  /** [files] are the IDs of the target's files in the listing the refused join was made from. */
  suspend fun remember(subject: String, dataset: DatasetId, files: Set<String>)

  /**
   * Whether a join of [dataset], whose files in Drive's listing now are [listed], already ended
   * update-required for [subject] on this app. An entry that no longer holds, or that cannot be
   * read, is dropped and never matches: the worst case is a join that ends where it ended before.
   */
  suspend fun isRemembered(subject: String, dataset: DatasetId, listed: Set<String>): Boolean

  suspend fun forget(subject: String)

  companion object {
    val None: UpdateRequiredLedger =
        object : UpdateRequiredLedger {
          override suspend fun remember(subject: String, dataset: DatasetId, files: Set<String>) =
              Unit

          override suspend fun isRemembered(
              subject: String,
              dataset: DatasetId,
              listed: Set<String>,
          ) = false

          override suspend fun forget(subject: String) = Unit
        }
  }
}

@Serializable
private class StoredJoin(
    @SerialName("s") val schema: Int,
    @SerialName("a") val appVersion: String,
    @SerialName("d") val dataset: String,
    @SerialName("f") val files: List<String>,
)

/**
 * One preference per account in the device DataStore, so another account never sees an entry. It
 * holds dataset and file IDs of Drive and no token or content; it is dropped when the person signs
 * out of the account, switches away from it, or joins its dataset.
 */
internal class DeviceUpdateRequiredLedger(
    private val deviceDataStore: DataStore<Preferences>,
    appVersion: () -> String,
    private val supportedSchema: Int = SyncCodec.CURRENT_SCHEMA_VERSION,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : UpdateRequiredLedger {
  // Read on first use: only an entry needs it, and a graph that never stores one has no app info.
  private val appVersion by lazy(appVersion)

  override suspend fun remember(subject: String, dataset: DatasetId, files: Set<String>) {
    val entry = StoredJoin(supportedSchema, appVersion, dataset.value, files.sorted())
    edit { it[keyOf(subject)] = json.encodeToString(entry) }
  }

  override suspend fun isRemembered(
      subject: String,
      dataset: DatasetId,
      listed: Set<String>,
  ): Boolean {
    val raw = stored(subject) ?: return false
    val holds = decode(raw)?.holdsFor(dataset, listed) == true
    if (!holds) forget(subject)
    return holds
  }

  override suspend fun forget(subject: String) {
    edit { it.remove(keyOf(subject)) }
  }

  private fun StoredJoin.holdsFor(target: DatasetId, listed: Set<String>): Boolean =
      schema == supportedSchema &&
          appVersion == this@DeviceUpdateRequiredLedger.appVersion &&
          dataset == target.value &&
          files.isNotEmpty() &&
          listed.containsAll(files)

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
    val json = Json

    // A malformed value is never a match.
    fun decode(raw: String): StoredJoin? =
        try {
          json.decodeFromString<StoredJoin>(raw)
        } catch (_: IllegalArgumentException) {
          null
        }

    fun keyOf(subject: String) = stringPreferencesKey("update_required_join_$subject")
  }
}
