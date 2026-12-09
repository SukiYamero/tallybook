package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.sync.ERASE_MARKER_KIND
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.SyncFile
import io.ktor.client.HttpClient
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import kotlin.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val FILES_PATH = "/drive/v3/files"
internal const val UPLOAD_PATH = "/upload/drive/v3/files"
internal const val APP_DATA_FOLDER = "appDataFolder"
private const val LIST_PAGE_SIZE = 1000
private const val MAX_GENERATED_IDS = 1000
private const val LIST_FIELDS =
    "nextPageToken,files(id,appProperties,size,md5Checksum,sha256Checksum,trashed)"
private const val LIST_PAGE_MAX_BYTES = 8L * 1024 * 1024
internal const val FILE_MAX_BYTES = 64L * 1024
private const val IDS_MAX_BYTES = 256L * 1024
// An empty body risks Drive answering without an `md5Checksum`.
private val ERASE_MARKER_BODY = "{}".encodeToByteArray()
private val driveJson = Json {
  ignoreUnknownKeys = true
  encodeDefaults = true
}

/**
 * [SyncRemote] over Drive v3 in `appDataFolder`. File IDs are validated before they reach a path,
 * and nothing here logs an ID, a property or a token.
 *
 * [supportedFormatVersion] is the newest `formatVersion` a listed file may have to be recognized.
 */
internal class DriveSyncRemote(client: HttpClient, private val supportedFormatVersion: Int) :
    SyncRemote, AutoCloseable {
  private val transport = GoogleApiTransport(client)

  /**
   * Lists without a `q`: Drive rejects the key-only `appProperties has` form, so files are filtered
   * here. A file without `tallybookKind` is not Tallybook's (for example Moneta's) and is dropped.
   */
  override suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing> {
    val files = mutableListOf<SyncFile>()
    val seenTokens = mutableSetOf<String>()
    var serverTime: Instant? = null
    var pageToken: String? = null
    var error: GoogleApiError? = null
    do {
      when (val page = listPage(grant, pageToken)) {
        is GoogleApiResult.Failure -> error = page.error
        is GoogleApiResult.Success -> {
          serverTime = page.serverTime ?: serverTime
          pageToken = page.value.nextPageToken
          // A repeated token would page forever.
          val usable =
              collect(page.value.files, files) && (pageToken == null || seenTokens.add(pageToken))
          if (!usable) error = GoogleApiError.InvalidResponse
        }
      }
    } while (error == null && pageToken != null)
    return error?.let { GoogleApiResult.Failure(it) }
        ?: GoogleApiResult.Success(Listing(files, serverTime), serverTime)
  }

  override suspend fun generateIds(
      grant: DriveAccessGrant,
      count: Int,
  ): GoogleApiResult<List<String>> {
    require(count in 1..MAX_GENERATED_IDS) { "Drive generates 1..$MAX_GENERATED_IDS IDs" }
    val request =
        GoogleApiRequest(
            HttpMethod.Get,
            "$FILES_PATH/generateIds",
            IDS_MAX_BYTES,
            mapOf("space" to APP_DATA_FOLDER, "count" to count.toString(), "type" to "files"),
        )
    return transport.call(grant, request).decode<GeneratedIdsDto>().flatMap { generated ->
      val ids = generated.ids
      val valid =
          generated.space == APP_DATA_FOLDER &&
              ids.size == count &&
              ids.toSet().size == count &&
              ids.all(driveFileIdPattern::matches)
      if (valid) GoogleApiResult.Success(ids, null) else invalidResponse()
    }
  }

  override suspend fun create(
      grant: DriveAccessGrant,
      id: String,
      properties: SyncFileProperties,
      bytes: ByteArray,
  ): GoogleApiResult<SyncFile.Recognized> =
      transport
          .createFile(grant, id, properties.kind.wireName, properties.toDriveProperties(), bytes)
          .flatMap { created ->
            // The recognized descriptor comes from what was sent, so it does not depend on Drive
            // echoing the properties back.
            if (created.id != id) invalidResponse()
            else GoogleApiResult.Success(created.describe(id, properties), null)
          }

  override suspend fun createEraseMarker(
      grant: DriveAccessGrant,
      id: String,
      data: EraseMarkerData,
  ): GoogleApiResult<SyncFile.EraseMarker> =
      transport
          .createFile(grant, id, ERASE_MARKER_KIND, data.toDriveProperties(), ERASE_MARKER_BODY)
          .flatMap { created ->
            // A marker that Drive answers with properties that do not parse is not proof of an
            // erase, so it is a failure rather than a descriptor built from what was sent.
            val marker = created.toSyncFile(supportedFormatVersion)
            if (created.id == id && marker is SyncFile.EraseMarker) {
              GoogleApiResult.Success(marker, null)
            } else {
              invalidResponse()
            }
          }

  override suspend fun metadata(grant: DriveAccessGrant, id: String): GoogleApiResult<SyncFile?> {
    require(driveFileIdPattern.matches(id)) { "Not a Drive file ID" }
    val request =
        GoogleApiRequest(
            HttpMethod.Get,
            "$FILES_PATH/$id",
            FILE_MAX_BYTES,
            mapOf("fields" to DRIVE_FILE_FIELDS),
        )
    return when (val result = transport.call(grant, request)) {
      is GoogleApiResult.Failure ->
          if (result.error == GoogleApiError.NotFound) {
            GoogleApiResult.Success(null, null)
          } else {
            result
          }
      is GoogleApiResult.Success ->
          result.decode<DriveFileDto>().flatMap { file ->
            if (file.id != id) {
              invalidResponse()
            } else if (file.trashed) {
              GoogleApiResult.Success(null, null)
            } else {
              // Asked for by ID, so a file without a kind is reported rather than treated as
              // absent.
              GoogleApiResult.Success(
                  file.toSyncFile(supportedFormatVersion)
                      ?: file.unreadable("missing:tallybookKind"),
                  null,
              )
            }
          }
    }
  }

  override suspend fun download(
      grant: DriveAccessGrant,
      id: String,
      maxBytes: Long,
  ): GoogleApiResult<ByteArray> {
    require(driveFileIdPattern.matches(id)) { "Not a Drive file ID" }
    require(maxBytes > 0) { "maxBytes must be positive" }
    return transport.call(
        grant,
        GoogleApiRequest(HttpMethod.Get, "$FILES_PATH/$id", maxBytes, mapOf("alt" to "media")),
    )
  }

  override suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> {
    require(driveFileIdPattern.matches(id)) { "Not a Drive file ID" }
    return when (
        val result =
            transport.call(
                grant,
                GoogleApiRequest(HttpMethod.Delete, "$FILES_PATH/$id", FILE_MAX_BYTES),
            )
    ) {
      is GoogleApiResult.Success -> GoogleApiResult.Success(Unit, result.serverTime)
      is GoogleApiResult.Failure ->
          if (result.error == GoogleApiError.NotFound) GoogleApiResult.Success(Unit, null)
          else result
    }
  }

  override fun close() {
    transport.close()
  }

  private suspend fun listPage(
      grant: DriveAccessGrant,
      pageToken: String?,
  ): GoogleApiResult<FileListDto> {
    val query = buildMap {
      put("spaces", APP_DATA_FOLDER)
      put("pageSize", LIST_PAGE_SIZE.toString())
      put("fields", LIST_FIELDS)
      pageToken?.let { put("pageToken", it) }
    }
    return transport
        .call(grant, GoogleApiRequest(HttpMethod.Get, FILES_PATH, LIST_PAGE_MAX_BYTES, query))
        .decode()
  }

  /** Adds the Tallybook files of a page to [into]; `false` when a file's ID is not a Drive ID. */
  private fun collect(page: List<DriveFileDto>, into: MutableList<SyncFile>): Boolean {
    if (!page.all { driveFileIdPattern.matches(it.id) }) return false
    page.filterNot(DriveFileDto::trashed).mapNotNullTo(into) {
      it.toSyncFile(supportedFormatVersion)
    }
    return true
  }
}

private fun invalidResponse() = GoogleApiResult.Failure(GoogleApiError.InvalidResponse)

/** The multipart upload shared by every kind of file this remote creates. */
private suspend fun GoogleApiTransport.createFile(
    grant: DriveAccessGrant,
    id: String,
    kindName: String,
    appProperties: Map<String, String>,
    bytes: ByteArray,
): GoogleApiResult<DriveFileDto> {
  require(driveFileIdPattern.matches(id)) { "Not a Drive file ID" }
  val metadata =
      driveJson.encodeToString(
          CreateMetadataDto(
              id = id,
              name = "tallybook-$kindName-$id",
              appProperties = appProperties,
          )
      )
  val request =
      GoogleApiRequest(
          method = HttpMethod.Post,
          path = UPLOAD_PATH,
          maxResponseBytes = FILE_MAX_BYTES,
          query = mapOf("uploadType" to "multipart", "fields" to DRIVE_FILE_FIELDS),
          body =
              GoogleApiBody.MultipartRelated(
                  metadata,
                  ContentType.Application.OctetStream,
                  bytes,
              ),
      )
  return call(grant, request).decode<DriveFileDto>()
}

private fun DriveFileDto.describe(id: String, properties: SyncFileProperties) =
    SyncFile.Recognized(
        fileId = id,
        kind = properties.kind,
        datasetId = properties.datasetId,
        node = properties.node,
        formatVersion = properties.formatVersion,
        sha256 = properties.sha256,
        contentHash = properties.contentHash,
        manifestSha256 = properties.manifestSha256,
        supersedes = properties.supersedes,
        size = size?.toLongOrNull(),
        md5Checksum = md5Checksum,
        sha256Checksum = sha256Checksum,
    )

private inline fun <reified T> GoogleApiResult<ByteArray>.decode(): GoogleApiResult<T> =
    when (this) {
      is GoogleApiResult.Failure -> this
      is GoogleApiResult.Success ->
          try {
            GoogleApiResult.Success(
                driveJson.decodeFromString<T>(value.decodeToString()),
                serverTime,
            )
          } catch (_: SerializationException) {
            GoogleApiResult.Failure(GoogleApiError.InvalidResponse)
          }
    }

private inline fun <T, R> GoogleApiResult<T>.flatMap(
    transform: (T) -> GoogleApiResult<R>
): GoogleApiResult<R> =
    when (this) {
      is GoogleApiResult.Failure -> this
      is GoogleApiResult.Success ->
          when (val next = transform(value)) {
            is GoogleApiResult.Failure -> next
            is GoogleApiResult.Success -> GoogleApiResult.Success(next.value, serverTime)
          }
    }

@Serializable private class GeneratedIdsDto(val ids: List<String>, val space: String)

@Serializable
private class FileListDto(
    val files: List<DriveFileDto> = emptyList(),
    val nextPageToken: String? = null,
)

@Serializable
private class CreateMetadataDto(
    val id: String,
    val name: String,
    val appProperties: Map<String, String>,
    val parents: List<String> = listOf(APP_DATA_FOLDER),
)
