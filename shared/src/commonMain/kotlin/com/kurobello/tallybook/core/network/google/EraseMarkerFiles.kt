package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.data.sync.SyncFileFormat
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_KIND
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.MAX_ID_PROPERTIES
import com.kurobello.tallybook.core.model.sync.MAX_MARKER_IDS
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.sanitizeDeviceName
import kotlin.time.Instant

private const val ERASED_AT_KEY = "erasedAt"
private const val ID_COUNT_KEY = "idCount"
private const val ID_CHUNK_KEY_PREFIX = "i"
private const val DEVICE_KEY = "device"
private const val ID_SEPARATOR = ","
private const val IDS_REASON_KEY = "ids"

/**
 * The `appProperties` of an erase marker: the ids sorted and packed greedily, comma-separated, so
 * that each `i<k>` property fits Drive's byte limit. Throws [IllegalArgumentException] when the ids
 * are not 1 to [MAX_MARKER_IDS], include the guest, do not pack into [MAX_ID_PROPERTIES]
 * properties, or break Drive's limits, before any request is made.
 */
internal fun EraseMarkerData.toDriveProperties(): Map<String, String> {
  require(datasetIds.size in 1..MAX_MARKER_IDS) { "A marker names 1 to $MAX_MARKER_IDS datasets" }
  require(DatasetId.GUEST !in datasetIds) { "A marker never names the guest" }
  val epochMillis = erasedAt.toEpochMilliseconds()
  require(epochMillis > 0) { "A marker needs a positive erasure time" }
  val chunks = packIds(datasetIds.map(DatasetId::value).sorted())
  require(chunks.size <= MAX_ID_PROPERTIES) {
    "The ids need more than $MAX_ID_PROPERTIES properties"
  }
  return buildMap {
        put(KIND_KEY, ERASE_MARKER_KIND)
        put(FORMAT_KEY, SyncFileFormat.NAME)
        put(FORMAT_VERSION_KEY, ERASE_MARKER_FORMAT_VERSION.toString())
        put(ERASED_AT_KEY, epochMillis.toString())
        put(ID_COUNT_KEY, datasetIds.size.toString())
        chunks.forEachIndexed { index, chunk -> put("$ID_CHUNK_KEY_PREFIX$index", chunk) }
        sanitizeDeviceName(device)?.let { put(DEVICE_KEY, it) }
      }
      .also(::requireWithinDriveLimits)
}

private fun packIds(sortedIds: List<String>): List<String> {
  val chunks = mutableListOf<String>()
  var current = ""
  for (id in sortedIds) {
    val key = "$ID_CHUNK_KEY_PREFIX${chunks.size}"
    val joined = if (current.isEmpty()) id else "$current$ID_SEPARATOR$id"
    if (current.isEmpty() || (key + joined).encodeToByteArray().size <= MAX_PROPERTY_BYTES) {
      current = joined
    } else {
      chunks += current
      current = id
    }
  }
  if (current.isNotEmpty()) chunks += current
  return chunks
}

/**
 * Reads a file whose kind is `erase-marker`. A newer format is unrecognized, so an old app pauses
 * instead of guessing; anything else that does not parse is an [SyncFile.UnreadableMarker] with a
 * reason that never carries a value.
 */
internal fun DriveFileDto.readMarker(
    formatVersion: Int?,
    supportedFormatVersion: Int,
    properties: Map<String, String>,
): SyncFile {
  if (formatVersion != null && formatVersion > supportedFormatVersion) {
    return SyncFile.Unrecognized(id, ERASE_MARKER_KIND, formatVersion, datasetId = namedDatasetId())
  }
  val rawIds = markerRawIds(properties)
  val ids = rawIds?.map(DatasetId::parse)
  val erasedAt = properties[ERASED_AT_KEY]?.toLongOrNull()?.takeIf { it > 0 }
  return when {
    formatVersion == null || formatVersion < 1 -> unreadableMarker(FORMAT_VERSION_KEY)
    rawIds == null || ids == null -> unreadableMarker(ID_COUNT_KEY)
    !ids.areNamedOnce() -> unreadableMarker(IDS_REASON_KEY)
    erasedAt == null -> unreadableMarker(ERASED_AT_KEY)
    else ->
        SyncFile.EraseMarker(
            fileId = id,
            datasetIds = ids.filterNotNull().toSet(),
            erasedAt = Instant.fromEpochMilliseconds(erasedAt),
            device = sanitizeDeviceName(properties[DEVICE_KEY]),
        )
  }
}

private fun DriveFileDto.unreadableMarker(key: String) =
    SyncFile.UnreadableMarker(id, "invalid:$key")

/** Every id parsed, none is the guest, and none repeats. */
private fun List<DatasetId?>.areNamedOnce(): Boolean =
    none { it == null || it == DatasetId.GUEST } && toSet().size == size

/** The ids of the chunks; `null` when the count or the chunks do not describe the same ids. */
private fun markerRawIds(properties: Map<String, String>): List<String>? {
  val idCount = properties[ID_COUNT_KEY]?.toIntOrNull()?.takeIf { it in 1..MAX_MARKER_IDS }
  val rawIds = markerChunks(properties)?.flatMap { it.split(ID_SEPARATOR) }
  return rawIds?.takeIf { it.size == idCount && it.none(String::isEmpty) }
}

private val idChunkKey = Regex("$ID_CHUNK_KEY_PREFIX\\d+")

/** The consecutive `i0..` values; `null` when another `i<k>` property sits beyond them. */
private fun markerChunks(properties: Map<String, String>): List<String>? {
  val chunks =
      generateSequence(0) { it + 1 }
          .take(MAX_ID_PROPERTIES)
          .map { properties["$ID_CHUNK_KEY_PREFIX$it"] }
          .takeWhile { it != null }
          .filterNotNull()
          .toList()
  val extra = properties.keys.count { idChunkKey.matches(it) } != chunks.size
  return chunks.takeUnless { extra || it.isEmpty() }
}
