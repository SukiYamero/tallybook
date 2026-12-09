package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Creates a file in `appDataFolder` with exactly [properties] as its `appProperties`.
 * [DriveSyncRemote.create] takes a typed property set that cannot omit a key, so the debug Sync
 * tools use this to plant a file no production writer can produce. Nothing outside the debug sync
 * code may call it; a source test enforces that.
 */
internal suspend fun GoogleApiTransport.createRaw(
    grant: DriveAccessGrant,
    id: String,
    properties: Map<String, String>,
    bytes: ByteArray,
): GoogleApiResult<Unit> {
  require(driveFileIdPattern.matches(id)) { "Not a Drive file ID" }
  val metadata =
      JsonObject(
              mapOf(
                  "id" to JsonPrimitive(id),
                  "name" to JsonPrimitive("tallybook-debug-$id"),
                  "appProperties" to JsonObject(properties.mapValues { JsonPrimitive(it.value) }),
                  "parents" to JsonArray(listOf(JsonPrimitive(APP_DATA_FOLDER))),
              )
          )
          .toString()
  val request =
      GoogleApiRequest(
          method = HttpMethod.Post,
          path = UPLOAD_PATH,
          maxResponseBytes = FILE_MAX_BYTES,
          query = mapOf("uploadType" to "multipart", "fields" to "id"),
          body =
              GoogleApiBody.MultipartRelated(metadata, ContentType.Application.OctetStream, bytes),
      )
  return call(grant, request).map {}
}
