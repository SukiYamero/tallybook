package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.data.sync.SyncFileFormat
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_KIND
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import kotlinx.serialization.Serializable

internal const val DRIVE_FILE_FIELDS = "id,appProperties,size,md5Checksum,sha256Checksum,trashed"
internal val driveFileIdPattern = Regex("[A-Za-z0-9_-]{1,256}")

internal const val MAX_PROPERTIES = 30
internal const val MAX_PROPERTY_BYTES = 124
private const val MAX_SUPERSEDES = 8

internal const val KIND_KEY = "tallybookKind"
internal const val FORMAT_KEY = "format"
internal const val FORMAT_VERSION_KEY = "formatVersion"
internal const val DATASET_ID_KEY = "datasetId"
private const val NODE_KEY = "node"
private const val SHA256_KEY = "sha256"
private const val CONTENT_HASH_KEY = "contentHash"
private const val MANIFEST_SHA256_KEY = "manifestSha256"
private const val SUPERSEDES_KEY_PREFIX = "sup"
private const val DEBUG_POISON_VALUE = "1"

/** Set only by the debug Sync tools on the files they plant, so they can delete just those. */
internal const val DEBUG_POISON_KEY = "tallybookDebugPoison"

internal val debugPoisonProperties: Map<String, String> =
    mapOf(DEBUG_POISON_KEY to DEBUG_POISON_VALUE)

/** The fields of a Drive file this client requests; Drive sends `size` as a decimal string. */
@Serializable
internal class DriveFileDto(
    val id: String,
    val appProperties: Map<String, String>? = null,
    val size: String? = null,
    val md5Checksum: String? = null,
    val sha256Checksum: String? = null,
    val trashed: Boolean = false,
)

/**
 * The `appProperties` of [SyncFileProperties]. Throws [IllegalArgumentException] when they do not
 * fit Drive's limits, before any request is made.
 */
internal fun SyncFileProperties.toDriveProperties(): Map<String, String> {
  require(supersedes.size <= MAX_SUPERSEDES) { "At most $MAX_SUPERSEDES superseded bases fit" }
  require(kind != SyncFileKind.Base || (contentHash != null && manifestSha256 != null)) {
    "A base carries its contentHash and manifestSha256"
  }
  return buildMap {
        put(KIND_KEY, kind.wireName)
        put(FORMAT_KEY, SyncFileFormat.NAME)
        put(FORMAT_VERSION_KEY, formatVersion.toString())
        put(DATASET_ID_KEY, datasetId.value)
        put(NODE_KEY, node)
        put(SHA256_KEY, sha256)
        contentHash?.let { put(CONTENT_HASH_KEY, it) }
        manifestSha256?.let { put(MANIFEST_SHA256_KEY, it) }
        supersedes.forEachIndexed { index, id -> put("$SUPERSEDES_KEY_PREFIX$index", id) }
      }
      .also(::requireWithinDriveLimits)
}

internal fun requireWithinDriveLimits(properties: Map<String, String>) {
  require(properties.size <= MAX_PROPERTIES) { "At most $MAX_PROPERTIES properties fit" }
  properties.forEach { (key, value) ->
    require(value.isNotBlank()) { "Property $key is blank" }
    require((key + value).encodeToByteArray().size <= MAX_PROPERTY_BYTES) {
      "Property $key exceeds $MAX_PROPERTY_BYTES bytes"
    }
  }
}

/** `null` for a file that is not Tallybook's: it has no `tallybookKind`. */
internal fun DriveFileDto.toSyncFile(
    supportedFormatVersion: Int,
    supportedMarkerVersion: Int = ERASE_MARKER_FORMAT_VERSION,
): SyncFile? {
  val properties = appProperties.orEmpty()
  val kindValue = properties[KIND_KEY] ?: return null
  val formatVersion = properties[FORMAT_VERSION_KEY]?.toIntOrNull()
  val kind = SyncFileKind.fromWireName(kindValue)
  val datasetId = namedDatasetId()
  val file =
      when {
        kindValue == ERASE_MARKER_KIND ->
            readMarker(formatVersion, supportedMarkerVersion, properties)
        kind == null -> SyncFile.Unrecognized(id, kindValue, formatVersion, datasetId = datasetId)
        formatVersion == null || formatVersion < 1 ->
            unreadable("invalid:$FORMAT_VERSION_KEY", kind)
        formatVersion > supportedFormatVersion ->
            SyncFile.Unrecognized(id, kindValue, formatVersion, datasetId = datasetId)
        else -> readRecognized(kind, formatVersion, properties)
      }
  return if (properties[DEBUG_POISON_KEY] == DEBUG_POISON_VALUE) file.markedDebugPoison() else file
}

private fun SyncFile.markedDebugPoison(): SyncFile =
    when (this) {
      is SyncFile.Recognized -> copy(debugPoison = true)
      is SyncFile.Unrecognized -> copy(debugPoison = true)
      is SyncFile.Unreadable -> copy(debugPoison = true)
      is SyncFile.EraseMarker -> copy(debugPoison = true)
      is SyncFile.UnreadableMarker -> copy(debugPoison = true)
    }

internal fun DriveFileDto.unreadable(reason: String, kind: SyncFileKind? = null) =
    SyncFile.Unreadable(id, reason, kind, datasetId = namedDatasetId())

/**
 * The dataset the file names, parsed leniently: it survives whatever else is wrong with the file.
 */
internal fun DriveFileDto.namedDatasetId(): DatasetId? =
    appProperties?.get(DATASET_ID_KEY)?.let(DatasetId::parse)

private fun DriveFileDto.readRecognized(
    kind: SyncFileKind,
    formatVersion: Int,
    properties: Map<String, String>,
): SyncFile {
  val required = buildList {
    addAll(listOf(DATASET_ID_KEY, NODE_KEY, SHA256_KEY))
    if (kind == SyncFileKind.Base) addAll(listOf(CONTENT_HASH_KEY, MANIFEST_SHA256_KEY))
  }
  val missing = required.firstOrNull { properties[it].isNullOrBlank() }
  val datasetId = properties[DATASET_ID_KEY]?.let(DatasetId::parse)
  val supersedes = (0 until MAX_SUPERSEDES).mapNotNull { properties["$SUPERSEDES_KEY_PREFIX$it"] }
  return when {
    missing != null -> unreadable("missing:$missing", kind)
    datasetId == null -> unreadable("invalid:$DATASET_ID_KEY", kind)
    supersedes.any(String::isBlank) -> unreadable("invalid:$SUPERSEDES_KEY_PREFIX", kind)
    else ->
        SyncFile.Recognized(
            fileId = id,
            kind = kind,
            datasetId = datasetId,
            node = checkNotNull(properties[NODE_KEY]),
            formatVersion = formatVersion,
            sha256 = checkNotNull(properties[SHA256_KEY]),
            contentHash = properties[CONTENT_HASH_KEY]?.takeIf(String::isNotBlank),
            manifestSha256 = properties[MANIFEST_SHA256_KEY]?.takeIf(String::isNotBlank),
            supersedes = supersedes,
            size = size?.toLongOrNull(),
            md5Checksum = md5Checksum,
            sha256Checksum = sha256Checksum,
        )
  }
}
