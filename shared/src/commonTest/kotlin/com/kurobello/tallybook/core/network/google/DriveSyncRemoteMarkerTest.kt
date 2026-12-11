package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.SyncFile
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal class DriveSyncRemoteMarkerTest {
  private val grant = DriveAccessGrant(TOKEN, GoogleScopes.driveAccess)
  private val requests = mutableListOf<HttpRequestData>()
  private val data =
      EraseMarkerData(
          datasetIds = setOf(DatasetId.parse("ds-1")!!, DatasetId.parse("ds-2")!!),
          erasedAt = Instant.fromEpochMilliseconds(1_800_000_000_123),
          device = "Pixel 8",
      )

  private fun remote(handler: MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
      DriveSyncRemote(
          createGoogleHttpClient(
              MockEngine { request ->
                requests += request
                this.handler(request)
              }
          ),
          supportedFormatVersion = 1,
      )

  @Test
  fun createEraseMarkerSendsTheExactPropertiesAndAnEmptyJsonObjectBody() = runTest {
    val remote = remote { respondJson(driveFile("marker-id", data.toDriveProperties())) }

    val result = remote.use { it.createEraseMarker(grant, "marker-id", data) }

    val created = assertIs<GoogleApiResult.Success<SyncFile.EraseMarker>>(result).value
    assertEquals("marker-id", created.fileId)
    assertEquals(data.datasetIds, created.datasetIds)
    assertEquals(data.erasedAt, created.erasedAt)
    assertEquals("Pixel 8", created.device)

    val request = requests.single()
    assertEquals(HttpMethod.Post, request.method)
    assertEquals("/upload/drive/v3/files", request.url.encodedPath)
    assertEquals("multipart", request.url.parameters["uploadType"])
    assertEquals("Bearer $TOKEN", request.headers[HttpHeaders.Authorization])
    val body = assertIs<ByteArrayContent>(request.body)
    val boundary = assertNotNull(body.contentType?.parameter("boundary"))
    val text = body.bytes().decodeToString()
    assertTrue(
        text.contains(
            "\r\n--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n{}\r\n--$boundary--"
        )
    )
    val metadata =
        Json.parseToJsonElement(text.substringAfter("\r\n\r\n").substringBefore("\r\n--"))
            .jsonObject
    assertEquals("marker-id", metadata.getValue("id").jsonPrimitive.content)
    assertEquals(
        listOf("appDataFolder"),
        metadata.getValue("parents").jsonArray.map { it.jsonPrimitive.content },
    )
    assertEquals(
        mapOf(
            "tallybookKind" to "erase-marker",
            "format" to "tallybook.sync",
            "formatVersion" to "1",
            "erasedAt" to "1800000000123",
            "idCount" to "2",
            "i0" to "ds-1,ds-2",
            "device" to "Pixel 8",
        ),
        metadata.getValue("appProperties").jsonObject.mapValues { it.value.jsonPrimitive.content },
    )
  }

  @Test
  fun aRetriedCreateOfAnExistingIdSurfacesAsConflict() = runTest {
    val remote = remote { respond("{}", HttpStatusCode.Conflict) }

    val result = remote.use { it.createEraseMarker(grant, "marker-id", data) }

    assertEquals(GoogleApiResult.Failure(GoogleApiError.Conflict), result)
  }

  @Test
  fun aFullDriveSurfacesAsStorageFull() = runTest {
    val remote = remote {
      respondJson(
          """{"error":{"errors":[{"reason":"storageQuotaExceeded"}],"code":403}}""",
          HttpStatusCode.Forbidden,
      )
    }

    val result = remote.use { it.createEraseMarker(grant, "marker-id", data) }

    assertEquals(GoogleApiResult.Failure(GoogleApiError.StorageFull), result)
  }

  @Test
  fun aReplyWhosePropertiesDoNotParseIsAFailure() = runTest {
    val corrupt = data.toDriveProperties() + ("idCount" to "9")
    val newer = data.toDriveProperties() + ("formatVersion" to "2")
    val bodies =
        listOf(
            """{"id":"marker-id"}""",
            driveFile("marker-id", corrupt).toString(),
            driveFile("marker-id", newer).toString(),
            driveFile("other-id", data.toDriveProperties()).toString(),
            driveFile("marker-id", mapOf("tallybookKind" to "base")).toString(),
        )
    bodies.forEach { reply ->
      val remote = remote { respondJson(reply) }

      val result = remote.use { it.createEraseMarker(grant, "marker-id", data) }

      assertEquals(GoogleApiResult.Failure(GoogleApiError.InvalidResponse), result, reply)
    }
  }

  @Test
  fun idsThatDoNotFitAreRefusedBeforeAnyRequest() = runTest {
    val tooMany =
        EraseMarkerData(
            (1..61).map { DatasetId.parse(it.toString().padStart(36, '0'))!! }.toSet(),
            data.erasedAt,
            null,
        )
    val remote = remote { respondJson("{}") }

    remote.use {
      assertFailsWith<IllegalArgumentException> {
        it.createEraseMarker(grant, "marker-id", tooMany)
      }
      assertFailsWith<IllegalArgumentException> { it.createEraseMarker(grant, "a/b", data) }
    }

    assertEquals(emptyList(), requests)
  }

  @Test
  fun aListingClassifiesReadableCorruptAndNewerMarkers() = runTest {
    val corrupt = data.toDriveProperties() + ("idCount" to "9")
    val remote = remote {
      respondJson(
          buildJsonObject {
            put(
                "files",
                JsonArray(
                    listOf(
                        driveFile("m-good", data.toDriveProperties()),
                        driveFile("m-bad", corrupt),
                        driveFile("m-new", data.toDriveProperties() + ("formatVersion" to "2")),
                    )
                ),
            )
            put("nextPageToken", JsonNull)
          }
      )
    }

    val listing = assertIs<GoogleApiResult.Success<Listing>>(remote.use { it.list(grant) }).value

    val (good, bad, newer) = listing.files
    assertEquals(data.datasetIds, assertIs<SyncFile.EraseMarker>(good).datasetIds)
    assertEquals("invalid:idCount", assertIs<SyncFile.UnreadableMarker>(bad).reason)
    assertEquals("erase-marker", assertIs<SyncFile.Unrecognized>(newer).kindValue)
  }

  private companion object {
    const val TOKEN = "ya29.secret-token-value"

    fun driveFile(id: String, properties: Map<String, String>): JsonObject = buildJsonObject {
      put("id", id)
      put("appProperties", JsonObject(properties.mapValues { (_, v) -> JsonPrimitive(v) }))
      put("size", "2")
      put("md5Checksum", "md5value")
    }

    fun MockRequestHandleScope.respondJson(
        body: JsonObject,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) = respondJson(body.toString(), status)

    fun MockRequestHandleScope.respondJson(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
    ) =
        respond(
            body,
            status,
            headersOf(HttpHeaders.ContentType to listOf("application/json")),
        )
  }
}
