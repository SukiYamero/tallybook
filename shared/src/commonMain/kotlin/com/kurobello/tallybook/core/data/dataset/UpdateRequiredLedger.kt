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
 * this build is the one it was recorded under, Drive still names the same dataset, every file the
 * join was refused on is still listed and no other base has appeared: an app update, a compaction
 * or an erased dataset all end it, while the change files the newer device adds do not. The person
 * can always bypass it by opening the offer. No member throws.
 */
internal interface UpdateRequiredLedger {
  /** [files] are the target's files in the listing the refused join was made from. */
  suspend fun remember(subject: String, dataset: DatasetId, files: TargetFiles)

  /**
   * Whether a join of [dataset], whose files in Drive's listing now are [listed], already ended
   * update-required for [subject] on this build. An entry that no longer holds, or that cannot be
   * read, is dropped and never matches: the worst case is a join that ends where it ended before.
   */
  suspend fun isRemembered(subject: String, dataset: DatasetId, listed: TargetFiles): Boolean

  suspend fun forget(subject: String)

  /**
   * Drops every entry but [linked]'s (`null`: a guest or undecided link keeps none). It is the
   * catch-all of the forgets that follow a link change, so a kill between the two or a failed write
   * leaves nothing behind.
   */
  suspend fun forgetExcept(linked: String?)

  companion object {
    val None: UpdateRequiredLedger =
        object : UpdateRequiredLedger {
          override suspend fun remember(subject: String, dataset: DatasetId, files: TargetFiles) =
              Unit

          override suspend fun isRemembered(
              subject: String,
              dataset: DatasetId,
              listed: TargetFiles,
          ) = false

          override suspend fun forget(subject: String) = Unit

          override suspend fun forgetExcept(linked: String?) = Unit
        }
  }
}

@Serializable
private class StoredJoin(
    @SerialName("s") val schema: Int,
    @SerialName("a") val build: String,
    @SerialName("d") val dataset: String,
    @SerialName("f") val files: List<String>,
    @SerialName("b") val bases: List<String>,
)

/**
 * One preference per account in the device DataStore, so another account never sees an entry. It
 * holds dataset and file IDs of Drive and no token or content; it is dropped when the person signs
 * out of the account, switches away from it, or joins its dataset. [build] is read on first use: a
 * graph that never stores an entry has none, and one that cannot read it records and matches
 * nothing.
 */
internal class DeviceUpdateRequiredLedger(
    private val deviceDataStore: DataStore<Preferences>,
    build: () -> String,
    private val supportedSchema: Int = SyncCodec.CURRENT_SCHEMA_VERSION,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : UpdateRequiredLedger {
  private val build: String? by
      lazy(build.guarded { failures.onFailure(DataOperation.DATASET_UPDATE_REQUIRED_LEDGER, it) })

  override suspend fun remember(subject: String, dataset: DatasetId, files: TargetFiles) {
    val build = build ?: return
    val entry =
        StoredJoin(supportedSchema, build, dataset.value, files.ids.sorted(), files.bases.sorted())
    edit { it[keyOf(subject)] = json.encodeToString(entry) }
  }

  override suspend fun isRemembered(
      subject: String,
      dataset: DatasetId,
      listed: TargetFiles,
  ): Boolean {
    val raw = stored(subject) ?: return false
    val holds = decode(raw)?.holdsFor(dataset, listed) == true
    if (!holds) forget(subject)
    return holds
  }

  override suspend fun forget(subject: String) {
    edit { it.remove(keyOf(subject)) }
  }

  override suspend fun forgetExcept(linked: String?) {
    val kept = linked?.let { keyOf(it).name }
    edit { preferences ->
      preferences
          .asMap()
          .keys
          .filter { it.name.startsWith(KEY_PREFIX) && it.name != kept }
          .forEach { preferences.remove(it) }
    }
  }

  private fun StoredJoin.holdsFor(target: DatasetId, listed: TargetFiles): Boolean =
      build == this@DeviceUpdateRequiredLedger.build &&
          schema == supportedSchema &&
          dataset == target.value &&
          TargetFiles(files.toSet(), bases.toSet()).stillHolds(listed)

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
    const val KEY_PREFIX = "update_required_join_"

    val json = Json

    // A malformed value is never a match.
    fun decode(raw: String): StoredJoin? =
        try {
          json.decodeFromString<StoredJoin>(raw)
        } catch (_: IllegalArgumentException) {
          null
        }

    fun keyOf(subject: String) = stringPreferencesKey("$KEY_PREFIX$subject")

    @Suppress("TooGenericExceptionCaught")
    fun (() -> String).guarded(onFailure: (Exception) -> Unit): () -> String? = {
      try {
        this()
      } catch (error: Exception) {
        onFailure(error)
        null
      }
    }
  }
}
