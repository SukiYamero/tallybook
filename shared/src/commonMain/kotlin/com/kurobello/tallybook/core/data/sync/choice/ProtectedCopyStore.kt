package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.data.sync.sha256Digest
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime

/** What the protected-copies folder holds, as [ProtectedCopyStore.list] reads the names back. */
sealed interface ProtectedCopy {
  /** [ownerTag] is a hash of the account's subject, never the subject; see [ProtectedCopyName]. */
  data class Owned(val ownerTag: String, val datasetId: DatasetId, val timestamp: Instant) :
      ProtectedCopy

  /**
   * A copy named `<datasetId>-<timestamp>`, as a development build wrote it before the tag existed.
   * It is attributed to an account only through a record that names [datasetId].
   */
  data class PreTag(val datasetId: DatasetId, val timestamp: Instant) : ProtectedCopy

  /** A file whose name this app did not write: it is listed, and nothing deletes it by name. */
  data object Unrecognized : ProtectedCopy
}

/**
 * The copies of this phone that a whole-copy replacement kept before it replaced them. They are
 * internal: nothing opens, shares or restores them, and the app's backup never copies them. The
 * interface has no bulk delete on purpose: the copies are the only record of rows a replacement
 * overwrote, so a removal must name one owner.
 */
interface ProtectedCopyStore {
  /** Writes [bytes], an encoded base of [owner]'s dataset, named after [owner] and [at]. */
  suspend fun save(
      owner: Dataset.Google,
      bytes: ByteArray,
      at: Instant,
  ): DataOutcome<ProtectedCopy.Owned>

  suspend fun list(): DataOutcome<List<ProtectedCopy>>

  /**
   * Deletes every copy tagged with [subject]'s tag, whatever its dataset ID, and the unfinished
   * write of one. A [ProtectedCopy.PreTag] copy goes only when its dataset ID is in
   * [legacyDatasetIds], the IDs that a record or a proven orphan of [subject] names; any other file
   * stays. A failure is returned after every deletable file was tried, so a retry finishes it.
   */
  suspend fun deleteFor(
      subject: String,
      legacyDatasetIds: Set<DatasetId> = emptySet(),
  ): DataOutcome<Unit>

  /** Whether [deleteFor] with the same arguments would delete anything. */
  suspend fun hasAny(
      subject: String,
      legacyDatasetIds: Set<DatasetId> = emptySet(),
  ): DataOutcome<Boolean>
}

/**
 * `<ownerTag>-<datasetId>-<yyyyMMdd'T'HHmmss>.tallybook.gz`, the time in UTC. The tag is the first
 * 16 hex characters of SHA-256 of the UTF-8 subject, so a copy stays attributable to its account
 * after the dataset converged or its record was cleared, without the name carrying the subject.
 */
internal object ProtectedCopyName {
  const val DIRECTORY = "protected-copies"
  private const val TAG_LENGTH = 16
  private const val SUFFIX = ".tallybook.gz"
  private const val FIELD_WIDTH = 2
  private const val YEAR_WIDTH = 4
  private const val TEMP_SUFFIX = ".tmp"
  private val FORMAT = Regex("""^([0-9a-f]{16})-(.+)-(\d{8})T(\d{6})\.tallybook\.gz$""")
  private val PRE_TAG_FORMAT = Regex("""^(.+)-(\d{8})T(\d{6})\.tallybook\.gz$""")

  fun ownerTag(subject: String): String =
      sha256Digest().also { it.update(subject.encodeToByteArray()) }.hex().take(TAG_LENGTH)

  fun format(owner: Dataset.Google, at: Instant): String {
    val time = at.toLocalDateTime(TimeZone.UTC)
    val date = "${time.year.pad(YEAR_WIDTH)}${(time.month.ordinal + 1).pad()}${time.day.pad()}"
    val clock = "${time.hour.pad()}${time.minute.pad()}${time.second.pad()}"
    return "${ownerTag(owner.subject)}-${owner.id}-${date}T$clock$SUFFIX"
  }

  /** `null` for any name [format] could not have produced. */
  fun parse(name: String): ProtectedCopy.Owned? {
    val fields = FORMAT.matchEntire(name)?.groupValues ?: return null
    val id = DatasetId.parse(fields[2])
    val timestamp = instantOf(date = fields[3], clock = fields[4])
    return if (id == null || timestamp == null) null
    else ProtectedCopy.Owned(fields[1], id, timestamp)
  }

  /** A name written before the owner tag existed; `null` for any other. */
  fun parsePreTag(name: String): ProtectedCopy.PreTag? {
    val fields = PRE_TAG_FORMAT.matchEntire(name)?.groupValues ?: return null
    val id = DatasetId.parse(fields[1])
    val timestamp = instantOf(date = fields[2], clock = fields[3])
    return if (id == null || timestamp == null) null else ProtectedCopy.PreTag(id, timestamp)
  }

  fun classify(name: String): ProtectedCopy =
      parse(name) ?: parsePreTag(name) ?: ProtectedCopy.Unrecognized

  /**
   * Whether the file [name] belongs to the account whose tag is [tag]: a copy it tagged, a pre-tag
   * copy of one of [legacyDatasetIds], or the unfinished write of either (the store writes
   * `<name>.tmp` and renames it).
   */
  fun isOwnedBy(name: String, tag: String, legacyDatasetIds: Set<DatasetId>): Boolean =
      when (val copy = classify(name.removeSuffix(TEMP_SUFFIX))) {
        is ProtectedCopy.Owned -> copy.ownerTag == tag
        is ProtectedCopy.PreTag -> copy.datasetId in legacyDatasetIds
        ProtectedCopy.Unrecognized -> false
      }

  // An impossible date such as month 13 is a name this app did not write.
  private fun instantOf(date: String, clock: String): Instant? =
      runCatching {
            LocalDateTime(
                    year = date.take(YEAR_WIDTH).toInt(),
                    month = date.substring(YEAR_WIDTH, YEAR_WIDTH + FIELD_WIDTH).toInt(),
                    day = date.takeLast(FIELD_WIDTH).toInt(),
                    hour = clock.take(FIELD_WIDTH).toInt(),
                    minute = clock.substring(FIELD_WIDTH, FIELD_WIDTH + FIELD_WIDTH).toInt(),
                    second = clock.takeLast(FIELD_WIDTH).toInt(),
                )
                .toInstant(TimeZone.UTC)
          }
          .getOrNull()

  private fun Int.pad(width: Int = FIELD_WIDTH): String = toString().padStart(width, '0')
}
