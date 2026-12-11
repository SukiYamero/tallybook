package com.kurobello.tallybook.core.model.sync

import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.time.Instant

/**
 * The newest `formatVersion` of a stored sync file this app reads; a newer file is unrecognized.
 */
/** Bumped by any change to the file layout or to the synced data an older app would drop. */
const val SYNC_FILE_FORMAT_VERSION = 1

/**
 * The `tallybookKind` of the short-lived file the Drive access check writes. It is Tallybook's own,
 * so listing it is not a sign of a newer app.
 */
const val ACCESS_CHECK_KIND = "access-check"

/**
 * What the listing of `appDataFolder` knows about one Tallybook file, from its `appProperties`.
 * [debugPoison] is set only on files the debug Sync tools planted; no sync path reads it.
 */
sealed interface SyncFile {
  val fileId: String
  val debugPoison: Boolean

  data class Recognized(
      override val fileId: String,
      val kind: SyncFileKind,
      val datasetId: DatasetId,
      val node: String,
      val formatVersion: Int,
      val sha256: String,
      val contentHash: String?,
      val manifestSha256: String?,
      val supersedes: List<String>,
      val size: Long?,
      val md5Checksum: String?,
      val sha256Checksum: String?,
      override val debugPoison: Boolean = false,
  ) : SyncFile

  /**
   * An unknown `tallybookKind`, or a known kind written in a newer format than this app reads.
   * [datasetId] is the dataset the file names, when it names one that parses.
   */
  data class Unrecognized(
      override val fileId: String,
      val kindValue: String,
      val formatVersion: Int?,
      override val debugPoison: Boolean = false,
      val datasetId: DatasetId? = null,
  ) : SyncFile

  /**
   * A known kind with missing or invalid properties. [reason] is a stable code (`missing:<key>` or
   * `invalid:<key>`), safe to report because it never carries a value. [kind] is `null` when even
   * the kind is unknown; an unreadable base must pause the device while an unreadable change is
   * skipped, so the distinction has to survive the listing. [datasetId] is the dataset the file
   * names whenever that property parses, whatever else is wrong, so the file is still attributed.
   */
  data class Unreadable(
      override val fileId: String,
      val reason: String,
      val kind: SyncFileKind? = null,
      override val debugPoison: Boolean = false,
      val datasetId: DatasetId? = null,
  ) : SyncFile

  /**
   * A readable erase marker: its owner erased [datasetIds] at [erasedAt]. It is never a base, a
   * change or a sign of a newer app.
   */
  data class EraseMarker(
      override val fileId: String,
      val datasetIds: Set<DatasetId>,
      val erasedAt: Instant,
      val device: String?,
      override val debugPoison: Boolean = false,
  ) : SyncFile {
    // The ids and the device name identify a person's data and must not reach logs.
    override fun toString(): String = "EraseMarker(ids=${datasetIds.size})"
  }

  /**
   * An erase marker that cannot be read. It names no dataset, so it never erases anything, and it
   * is not an [Unreadable] because that would read as an unreadable base. [reason] is a stable code
   * (`invalid:<key>`) that never carries a value.
   */
  data class UnreadableMarker(
      override val fileId: String,
      val reason: String,
      override val debugPoison: Boolean = false,
  ) : SyncFile
}
