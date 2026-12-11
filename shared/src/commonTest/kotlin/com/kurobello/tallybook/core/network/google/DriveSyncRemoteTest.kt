package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

internal class DriveSyncRemoteTest {
  private val grant = DriveAccessGrant(TOKEN, GoogleScopes.driveAccess)
  private val requests = mutableListOf<HttpRequestData>()

  private fun remote(handler: MockEngine) =
      DriveSyncRemote(createGoogleHttpClient(handler), supportedFormatVersion = 1)

  private fun engine(handler: MockRequestHandleScope.(HttpRequestData) -> HttpResponseData) =
      MockEngine { request ->
        requests += request
        this.handler(request)
      }

  @Test
  fun listFollowsEveryPageWithTheExactQueryAndReturnsTheLastServerTime() = runTest {
    val engine = engine { request ->
      when (request.url.parameters["pageToken"]) {
        null ->
            respondJson(
                page(listOf(changeFile("a1")), "t2"),
                date = "Tue, 08 Dec 2026 10:00:01 GMT",
            )
        "t2" ->
            respondJson(
                page(listOf(changeFile("b2")), "t3"),
                date = "Tue, 08 Dec 2026 10:00:02 GMT",
            )
        else ->
            respondJson(page(listOf(baseFile("c3")), null), date = "Tue, 08 Dec 2026 10:00:03 GMT")
      }
    }
    val listing = assertIs<GoogleApiResult.Success<Listing>>(remote(engine).use { it.list(grant) })
    assertEquals(listOf("a1", "b2", "c3"), listing.value.files.map { it.fileId })
    assertEquals(Instant.parse("2026-12-08T10:00:03Z"), listing.value.serverTime)
    assertEquals(Instant.parse("2026-12-08T10:00:03Z"), listing.serverTime)
    assertEquals(3, requests.size)
    val first = requests.first()
    assertEquals(HttpMethod.Get, first.method)
    assertEquals("www.googleapis.com", first.url.host)
    assertEquals("/drive/v3/files", first.url.encodedPath)
    assertEquals("Bearer $TOKEN", first.headers[HttpHeaders.Authorization])
    assertEquals(
        setOf("spaces", "pageSize", "fields"),
        first.url.parameters.names(),
    )
    assertEquals("appDataFolder", first.url.parameters["spaces"])
    assertEquals("1000", first.url.parameters["pageSize"])
    assertEquals(
        "nextPageToken,files(id,appProperties,size,md5Checksum,sha256Checksum,trashed)",
        first.url.parameters["fields"],
    )
    assertEquals("t2", requests[1].url.parameters["pageToken"])
    assertEquals("t3", requests[2].url.parameters["pageToken"])
  }

  @Test
  fun aFailedSecondPageFailsTheWholeListing() = runTest {
    val engine = engine { request ->
      if (request.url.parameters["pageToken"] == null) {
        respondJson(page(listOf(changeFile("a1")), "t2"))
      } else {
        respond("", HttpStatusCode.InternalServerError)
      }
    }
    val result = remote(engine).use { it.list(grant) }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.Transient), result)
    assertEquals(2, requests.size)
  }

  @Test
  fun aMalformedPageFailsTheWholeListing() = runTest {
    val engine = engine { respondJson("""{"files":"not a list"}""") }
    val result = remote(engine).use { it.list(grant) }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.InvalidResponse), result)
  }

  @Test
  fun aRepeatedPageTokenIsAnInvalidResponseInsteadOfAnEndlessLoop() = runTest {
    val engine = engine { respondJson(page(listOf(changeFile("a1")), "same")) }
    val result = remote(engine).use { it.list(grant) }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.InvalidResponse), result)
  }

  @Test
  fun filesWithoutTallybookKindAreDroppedAndEveryKindValueIsKept() = runTest {
    val files =
        listOf(
            changeFile("keep1"),
            driveFile("moneta1", mapOf("moneta" to "backup")),
            driveFile("plain", null),
            driveFile("trashed1", changeProperties(), trashed = true),
            driveFile("future", mapOf("tallybookKind" to "snapshot", "formatVersion" to "2")),
            driveFile("nofmt", mapOf("tallybookKind" to "mystery")),
        )
    val listing = listed(files)
    assertEquals(
        listOf(
            "keep1",
            "future",
            "nofmt",
        ),
        listing.files.map { it.fileId },
    )
    assertEquals(SyncFile.Unrecognized("future", "snapshot", 2), listing.files[1])
    assertEquals(SyncFile.Unrecognized("nofmt", "mystery", null), listing.files[2])
  }

  @Test
  fun aKnownKindInANewerFormatIsUnrecognized() = runTest {
    val listing = listed(listOf(driveFile("new", changeProperties() + ("formatVersion" to "2"))))
    assertEquals(
        SyncFile.Unrecognized("new", "change", 2, datasetId = DatasetId.parse("ds-1")),
        listing.files.single(),
    )
  }

  @Test
  fun aBaseIsRecognizedWithAllItsProperties() = runTest {
    val listing =
        listed(listOf(baseFile("base1", size = "123", md5 = "md5value", sha = "shavalue")))
    assertEquals(
        SyncFile.Recognized(
            fileId = "base1",
            kind = SyncFileKind.Base,
            datasetId = DatasetId.parse("ds-1")!!,
            node = "node-1",
            formatVersion = 1,
            sha256 = SHA,
            contentHash = "content-hash",
            manifestSha256 = "manifest-hash",
            supersedes = listOf("old0", "old1"),
            size = 123,
            md5Checksum = "md5value",
            sha256Checksum = "shavalue",
        ),
        listing.files.single(),
    )
  }

  @Test
  fun aChangeIsRecognizedWithoutBaseOnlyProperties() = runTest {
    val change = assertIs<SyncFile.Recognized>(listed(listOf(changeFile("c1"))).files.single())
    assertEquals(SyncFileKind.Change, change.kind)
    assertNull(change.contentHash)
    assertNull(change.manifestSha256)
    assertEquals(emptyList(), change.supersedes)
    assertNull(change.size)
  }

  @Test
  fun missingOrInvalidPropertiesOfAKnownKindAreUnreadable() = runTest {
    val base = baseProperties()
    val cases =
        mapOf(
            "missing:datasetId" to (base - "datasetId"),
            "missing:node" to (base + ("node" to " ")),
            "missing:sha256" to (base - "sha256"),
            "missing:contentHash" to (base - "contentHash"),
            "missing:manifestSha256" to (base - "manifestSha256"),
            "invalid:datasetId" to (base + ("datasetId" to "Not Valid!")),
            "invalid:formatVersion" to (base + ("formatVersion" to "one")),
            "invalid:sup" to (base + ("sup2" to "")),
        )
    val listing =
        listed(cases.values.mapIndexed { index, properties -> driveFile("f$index", properties) })
    assertEquals(
        cases.keys.toList(),
        listing.files.map { assertIs<SyncFile.Unreadable>(it).reason },
    )
    assertEquals(cases.keys.indices.map { "f$it" }, listing.files.map { it.fileId })
    assertEquals(
        List(cases.size) { SyncFileKind.Base },
        listing.files.map { assertIs<SyncFile.Unreadable>(it).kind },
    )
  }

  @Test
  fun anUnreadableChangeKeepsItsKind() = runTest {
    val listing = listed(listOf(driveFile("c", changeProperties() - "sha256")))
    assertEquals(
        SyncFile.Unreadable(
            "c",
            "missing:sha256",
            SyncFileKind.Change,
            datasetId = DatasetId.parse("ds-1"),
        ),
        listing.files.single(),
    )
  }

  @Test
  fun aChangeDoesNotNeedTheBaseOnlyProperties() = runTest {
    val properties = changeProperties() - "contentHash" - "manifestSha256"
    assertIs<SyncFile.Recognized>(listed(listOf(driveFile("c", properties))).files.single())
  }

  @Test
  fun aListedFileWithAnInvalidIdFailsTheListing() = runTest {
    val engine = engine { respondJson(page(listOf(changeFile("../etc")), null)) }
    assertEquals(
        GoogleApiResult.Failure(GoogleApiError.InvalidResponse),
        remote(engine).use { it.list(grant) },
    )
  }

  @Test
  fun createSendsAMultipartRelatedUploadWithTheAppPropertiesAndFields() = runTest {
    val engine = engine {
      respondJson(
          driveFile("new-id", null, size = "5", md5 = "md5value", sha = "shavalue"),
          date = "Tue, 08 Dec 2026 10:00:05 GMT",
      )
    }
    val bytes = "gzipped".encodeToByteArray()
    val result =
        remote(engine).use { it.create(grant, "new-id", properties(SyncFileKind.Base), bytes) }
    val success = assertIs<GoogleApiResult.Success<SyncFile.Recognized>>(result)
    assertEquals(Instant.parse("2026-12-08T10:00:05Z"), success.serverTime)
    assertEquals(
        SyncFile.Recognized(
            fileId = "new-id",
            kind = SyncFileKind.Base,
            datasetId = DatasetId.parse("ds-1")!!,
            node = "node-1",
            formatVersion = 1,
            sha256 = SHA,
            contentHash = "content-hash",
            manifestSha256 = "manifest-hash",
            supersedes = listOf("old0", "old1"),
            size = 5,
            md5Checksum = "md5value",
            sha256Checksum = "shavalue",
        ),
        success.value,
    )

    val request = requests.single()
    assertEquals(HttpMethod.Post, request.method)
    assertEquals("/upload/drive/v3/files", request.url.encodedPath)
    assertEquals("multipart", request.url.parameters["uploadType"])
    assertEquals(
        "id,appProperties,size,md5Checksum,sha256Checksum,trashed",
        request.url.parameters["fields"],
    )
    assertEquals("Bearer $TOKEN", request.headers[HttpHeaders.Authorization])
    val body = assertIs<ByteArrayContent>(request.body)
    assertEquals(
        "multipart/related",
        "${body.contentType?.contentType}/${body.contentType?.contentSubtype}",
    )
    val boundary = assertNotNull(body.contentType?.parameter("boundary"))
    val text = body.bytes().decodeToString()
    assertTrue(
        text.startsWith("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n")
    )
    assertTrue(text.endsWith("\r\n--$boundary--\r\n"))
    assertTrue(
        text.contains(
            "\r\n--$boundary\r\nContent-Type: application/octet-stream\r\n\r\ngzipped\r\n"
        )
    )

    val metadata =
        Json.parseToJsonElement(text.substringAfter("\r\n\r\n").substringBefore("\r\n--"))
            .jsonObject
    assertEquals("new-id", metadata.getValue("id").jsonPrimitive.content)
    assertEquals(
        listOf("appDataFolder"),
        metadata.getValue("parents").jsonArray.map { it.jsonPrimitive.content },
    )
    assertEquals(
        mapOf(
            "tallybookKind" to "base",
            "format" to "tallybook.sync",
            "formatVersion" to "1",
            "datasetId" to "ds-1",
            "node" to "node-1",
            "sha256" to SHA,
            "contentHash" to "content-hash",
            "manifestSha256" to "manifest-hash",
            "sup0" to "old0",
            "sup1" to "old1",
        ),
        metadata.getValue("appProperties").jsonObject.mapValues { it.value.jsonPrimitive.content },
    )
  }

  @Test
  fun createDoesNotDependOnDriveEchoingTheProperties() = runTest {
    val engine = engine { respondJson("""{"id":"new-id","size":"7"}""") }
    val result =
        remote(engine).use {
          it.create(grant, "new-id", properties(SyncFileKind.Change), byteArrayOf(1))
        }
    val created = assertIs<GoogleApiResult.Success<SyncFile.Recognized>>(result).value
    assertEquals(SyncFileKind.Change, created.kind)
    assertEquals(7, created.size)
    assertNull(created.md5Checksum)
  }

  @Test
  fun createWithAnIdDriveDidNotEchoIsAnInvalidResponse() = runTest {
    val engine = engine { respondJson("""{"id":"other-id"}""") }
    val result =
        remote(engine).use {
          it.create(grant, "new-id", properties(SyncFileKind.Change), byteArrayOf(1))
        }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.InvalidResponse), result)
  }

  @Test
  fun createSurfacesAConflictForARetriedId() = runTest {
    val engine = engine { respond("{}", HttpStatusCode.Conflict) }
    val result =
        remote(engine).use {
          it.create(grant, "new-id", properties(SyncFileKind.Change), byteArrayOf(1))
        }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.Conflict), result)
  }

  @Test
  fun createSurfacesStorageFull() = runTest {
    val engine = engine {
      respondJson(
          """{"error":{"errors":[{"reason":"storageQuotaExceeded"}],"code":403}}""",
          HttpStatusCode.Forbidden,
      )
    }
    val result =
        remote(engine).use {
          it.create(grant, "new-id", properties(SyncFileKind.Change), byteArrayOf(1))
        }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.StorageFull), result)
  }

  @Test
  fun createRejectsPropertiesOutsideDriveLimitsBeforeAnyRequest() = runTest {
    val engine = engine { respondOk() }
    val base = properties(SyncFileKind.Base)
    val invalid =
        listOf(
            base.copy(supersedes = List(9) { "old$it" }),
            base.copy(node = "n".repeat(121)),
            base.copy(node = "é".repeat(61)),
            base.copy(contentHash = null),
            base.copy(manifestSha256 = null),
            base.copy(sha256 = " "),
        )
    remote(engine).use { remote ->
      invalid.forEach { properties ->
        assertFailsWith<IllegalArgumentException> {
          remote.create(grant, "new-id", properties, byteArrayOf(1))
        }
      }
      assertFailsWith<IllegalArgumentException> {
        remote.create(grant, "bad/id", base, byteArrayOf(1))
      }
    }
    assertEquals(emptyList(), requests)
  }

  @Test
  fun createAcceptsAPropertyOfExactlyTheByteLimitAndEightSupersedes() = runTest {
    val engine = engine { respondJson("""{"id":"new-id"}""") }
    val node = "n".repeat(124 - "node".length)
    val properties =
        properties(SyncFileKind.Base).copy(node = node, supersedes = List(8) { "base-$it" })
    val result = remote(engine).use { it.create(grant, "new-id", properties, byteArrayOf(1)) }
    assertIs<GoogleApiResult.Success<SyncFile.Recognized>>(result)
  }

  @Test
  fun generateIdsRequestsTheCountInAppDataFolderAndValidatesTheReply() = runTest {
    val engine = engine { respondJson("""{"ids":["id-1","id_2"],"space":"appDataFolder"}""") }
    val result = remote(engine).use { it.generateIds(grant, 2) }
    assertEquals(
        listOf("id-1", "id_2"),
        assertIs<GoogleApiResult.Success<List<String>>>(result).value,
    )
    val request = requests.single()
    assertEquals("/drive/v3/files/generateIds", request.url.encodedPath)
    assertEquals("appDataFolder", request.url.parameters["space"])
    assertEquals("2", request.url.parameters["count"])
    assertEquals("files", request.url.parameters["type"])
  }

  @Test
  fun generateIdsRejectsRepliesThatCannotBeUsed() = runTest {
    val replies =
        listOf(
            """{"ids":["a/b","c"],"space":"appDataFolder"}""",
            """{"ids":["a"],"space":"appDataFolder"}""",
            """{"ids":["a","a"],"space":"appDataFolder"}""",
            """{"ids":["a","b"],"space":"drive"}""",
            """{"ids":"a"}""",
        )
    replies.forEach { reply ->
      val result = remote(engine { respondJson(reply) }).use { it.generateIds(grant, 2) }
      assertEquals(GoogleApiResult.Failure(GoogleApiError.InvalidResponse), result, reply)
    }
    remote(engine { respondOk() }).use { remote ->
      assertFailsWith<IllegalArgumentException> { remote.generateIds(grant, 0) }
      assertFailsWith<IllegalArgumentException> { remote.generateIds(grant, 1001) }
    }
  }

  @Test
  fun metadataReadsTheFileByIdWithTheExplicitFields() = runTest {
    val engine = engine {
      respondJson(
          driveFile("file-1", changeProperties(), size = "9", md5 = "m"),
          date = "Tue, 08 Dec 2026 10:00:09 GMT",
      )
    }
    val result = remote(engine).use { it.metadata(grant, "file-1") }
    val success = assertIs<GoogleApiResult.Success<SyncFile?>>(result)
    val file = assertIs<SyncFile.Recognized>(success.value)
    assertEquals(9, file.size)
    assertEquals(Instant.parse("2026-12-08T10:00:09Z"), success.serverTime)
    val request = requests.single()
    assertEquals(HttpMethod.Get, request.method)
    assertEquals("/drive/v3/files/file-1", request.url.encodedPath)
    assertEquals(
        "id,appProperties,size,md5Checksum,sha256Checksum,trashed",
        request.url.parameters["fields"],
    )
  }

  @Test
  fun metadataOfAMissingFileIsNull() = runTest {
    val result =
        remote(engine { respond("{}", HttpStatusCode.NotFound) }).use { it.metadata(grant, "gone") }
    assertEquals(GoogleApiResult.Success(null, null), result)
  }

  @Test
  fun metadataOfATrashedFileIsNull() = runTest {
    val engine = engine { respondJson(driveFile("file-1", changeProperties(), trashed = true)) }
    val result = remote(engine).use { it.metadata(grant, "file-1") }
    assertEquals(GoogleApiResult.Success(null, null), result)
  }

  @Test
  fun metadataOfAFileWithoutKindIsUnreadableNotAbsent() = runTest {
    val engine = engine { respondJson(driveFile("file-1", null)) }
    val result =
        assertIs<GoogleApiResult.Success<SyncFile?>>(
            remote(engine).use { it.metadata(grant, "file-1") }
        )
    assertEquals(SyncFile.Unreadable("file-1", "missing:tallybookKind"), result.value)
  }

  @Test
  fun metadataSurfacesOtherFailures() = runTest {
    val result =
        remote(engine { respond("{}", HttpStatusCode.Unauthorized) }).use {
          it.metadata(grant, "file-1")
        }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.Unauthorized), result)
  }

  @Test
  fun downloadReadsTheMediaCappedAtMaxBytes() = runTest {
    val engine = engine { respond(ByteArray(10) { it.toByte() }) }
    val result = remote(engine).use { it.download(grant, "file-1", maxBytes = 10) }
    assertContentEquals(
        ByteArray(10) { it.toByte() },
        assertIs<GoogleApiResult.Success<ByteArray>>(result).value,
    )
    val request = requests.single()
    assertEquals("/drive/v3/files/file-1", request.url.encodedPath)
    assertEquals("media", request.url.parameters["alt"])
    assertEquals(setOf("alt"), request.url.parameters.names())
  }

  @Test
  fun downloadOverTheCapIsAnInvalidResponse() = runTest {
    val result =
        remote(engine { respond(ByteArray(11)) }).use {
          it.download(grant, "file-1", maxBytes = 10)
        }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.InvalidResponse), result)
  }

  @Test
  fun downloadOfAMissingFileIsNotFound() = runTest {
    val result =
        remote(engine { respond("{}", HttpStatusCode.NotFound) }).use {
          it.download(grant, "file-1", 10)
        }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.NotFound), result)
  }

  @Test
  fun deleteCountsAnAlreadyMissingFileAsDeleted() = runTest {
    val missing =
        remote(engine { respond("{}", HttpStatusCode.NotFound) }).use { it.delete(grant, "gone") }
    assertEquals(GoogleApiResult.Success(Unit, null), missing)
    val deleted =
        remote(
                engine {
                  respond(
                      "",
                      HttpStatusCode.NoContent,
                      headersOf(HttpHeaders.Date, "Tue, 08 Dec 2026 10:00:07 GMT"),
                  )
                }
            )
            .use { it.delete(grant, "file-1") }
    assertEquals(GoogleApiResult.Success(Unit, Instant.parse("2026-12-08T10:00:07Z")), deleted)
    assertEquals(HttpMethod.Delete, requests.last().method)
    assertEquals("/drive/v3/files/file-1", requests.last().url.encodedPath)
  }

  @Test
  fun deleteSurfacesOtherFailures() = runTest {
    val forbidden =
        remote(engine { respond("{}", HttpStatusCode.Forbidden) }).use {
          it.delete(grant, "file-1")
        }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.PermissionDenied), forbidden)
    val limited =
        remote(engine { respond("{}", HttpStatusCode.TooManyRequests) }).use {
          it.delete(grant, "file-1")
        }
    assertEquals(GoogleApiResult.Failure(GoogleApiError.RateLimited), limited)
  }

  @Test
  fun anIdThatIsNotADriveIdNeverReachesAPath() = runTest {
    remote(engine { respondOk() }).use { remote ->
      listOf("", "a/b", "a?b", "..", "a b", "x".repeat(257)).forEach { id ->
        assertFailsWith<IllegalArgumentException> { remote.metadata(grant, id) }
        assertFailsWith<IllegalArgumentException> { remote.download(grant, id, 1) }
        assertFailsWith<IllegalArgumentException> { remote.delete(grant, id) }
      }
    }
    assertEquals(emptyList(), requests)
  }

  private suspend fun listed(files: List<JsonObject>): Listing {
    val engine = engine { respondJson(page(files, null)) }
    val result = remote(engine).use { it.list(grant) }
    return assertIs<GoogleApiResult.Success<Listing>>(result).value
  }

  private fun properties(kind: SyncFileKind) =
      SyncFileProperties(
          kind = kind,
          datasetId = DatasetId.parse("ds-1")!!,
          node = "node-1",
          formatVersion = 1,
          sha256 = SHA,
          contentHash = "content-hash".takeIf { kind == SyncFileKind.Base },
          manifestSha256 = "manifest-hash".takeIf { kind == SyncFileKind.Base },
          supersedes = if (kind == SyncFileKind.Base) listOf("old0", "old1") else emptyList(),
      )

  private companion object {
    const val TOKEN = "ya29.secret-token-value"
    const val SHA = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

    fun changeProperties(): Map<String, String> =
        mapOf(
            "tallybookKind" to "change",
            "format" to "tallybook.sync",
            "formatVersion" to "1",
            "datasetId" to "ds-1",
            "node" to "node-1",
            "sha256" to SHA,
        )

    fun baseProperties(): Map<String, String> =
        changeProperties() +
            mapOf(
                "tallybookKind" to "base",
                "contentHash" to "content-hash",
                "manifestSha256" to "manifest-hash",
                "sup0" to "old0",
                "sup1" to "old1",
            )

    fun driveFile(
        id: String,
        properties: Map<String, String>?,
        size: String? = null,
        md5: String? = null,
        sha: String? = null,
        trashed: Boolean = false,
    ): JsonObject = buildJsonObject {
      put("id", id)
      properties?.let {
        put("appProperties", JsonObject(it.mapValues { (_, v) -> JsonPrimitive(v) }))
      }
      size?.let { put("size", it) }
      md5?.let { put("md5Checksum", it) }
      sha?.let { put("sha256Checksum", it) }
      if (trashed) put("trashed", true)
    }

    fun changeFile(id: String) = driveFile(id, changeProperties())

    fun baseFile(id: String, size: String? = null, md5: String? = null, sha: String? = null) =
        driveFile(id, baseProperties(), size, md5, sha)

    fun page(files: List<JsonObject>, next: String?): JsonObject = buildJsonObject {
      put("files", JsonArray(files))
      put("nextPageToken", next?.let(::JsonPrimitive) ?: JsonNull)
    }

    fun MockRequestHandleScope.respondJson(
        body: JsonObject,
        status: HttpStatusCode = HttpStatusCode.OK,
        date: String? = null,
    ) = respondJson(body.toString(), status, date)

    fun MockRequestHandleScope.respondJson(
        body: String,
        status: HttpStatusCode = HttpStatusCode.OK,
        date: String? = null,
    ) =
        respond(
            body,
            status,
            headersOf(
                HttpHeaders.ContentType to listOf("application/json"),
                *listOfNotNull(date?.let { HttpHeaders.Date to listOf(it) }).toTypedArray(),
            ),
        )
  }
}
