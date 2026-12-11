package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncStatus
import com.kurobello.tallybook.core.network.google.DriveSyncRemote
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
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
import kotlin.test.assertIs
import kotlin.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

private const val DATE_HEADER = "Tue, 08 Dec 2026 10:00:00 GMT"
private val SERVER_NOW = Instant.parse("2026-12-08T10:00:00Z")
private const val OCTET_PART = "Content-Type: application/octet-stream\r\n\r\n"

/** A just-enough Drive: userinfo, list, generateIds and a multipart create, with a request log. */
private class DriveSimulator {
  val requests = mutableListOf<String>()
  val files = linkedMapOf<String, Pair<Map<String, String>, ByteArray>>()
  private var generated = 0

  val engine = MockEngine { request ->
    requests += "${request.method.value} ${request.url.encodedPath}"
    handle(request)
  }

  private fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData =
      when {
        request.url.encodedPath == "/oauth2/v3/userinfo" -> json("""{"sub":"subject-A"}""")
        request.url.encodedPath.endsWith("/generateIds") ->
            json(
                """{"kind":"drive#generatedIds","space":"appDataFolder","ids":["driveId${++generated}"]}"""
            )
        request.method == HttpMethod.Post -> create(request)
        else -> listing()
      }

  private fun MockRequestHandleScope.listing(): HttpResponseData =
      json(
          buildJsonObject {
                put(
                    "files",
                    kotlinx.serialization.json.JsonArray(
                        files.map { (id, file) -> describe(id, file.first, file.second) }
                    ),
                )
              }
              .toString()
      )

  private fun MockRequestHandleScope.create(request: HttpRequestData): HttpResponseData {
    val body = (request.body as ByteArrayContent).bytes()
    val text = String(body, Charsets.ISO_8859_1)
    val metadata =
        Json.parseToJsonElement(text.substringAfter("\r\n\r\n").substringBefore("\r\n--"))
            .jsonObject
    val payload = text.substringAfter(OCTET_PART).substringBeforeLast("\r\n--")
    val id = metadata.getValue("id").jsonPrimitive.content
    val properties =
        metadata.getValue("appProperties").jsonObject.mapValues { it.value.jsonPrimitive.content }
    val bytes = payload.toByteArray(Charsets.ISO_8859_1)
    files[id] = properties to bytes
    return json(describe(id, properties, bytes).toString())
  }

  private fun describe(id: String, properties: Map<String, String>, bytes: ByteArray): JsonObject {
    val digests = cycleDigestsOf(bytes)
    return buildJsonObject {
      put("id", id)
      put("appProperties", JsonObject(properties.mapValues { JsonPrimitive(it.value) }))
      put("size", digests.size.toString())
      put("md5Checksum", digests.md5)
      put("sha256Checksum", digests.sha256)
    }
  }

  private fun MockRequestHandleScope.json(body: String): HttpResponseData =
      respond(
          body,
          HttpStatusCode.OK,
          headersOf(
              HttpHeaders.ContentType to listOf("application/json"),
              HttpHeaders.Date to listOf(DATE_HEADER),
          ),
      )
}

class SyncCycleDriveTest {

  @Test
  fun `the production Drive remote carries a first base then a change end to end`() =
      withLocalStore { fixture ->
        val drive = DriveSimulator()
        val remote =
            DriveSyncRemote(createGoogleHttpClient(drive.engine), supportedFormatVersion = 1)
        val h = CycleHarness(fixture, remote = remote, userInfoEngine = drive.engine)
        h.wall.instant = SERVER_NOW
        h.associate()
        fixture.write(movimientoAggregate("mov-1", ownStamp(1)))

        val first = h.run()

        assertIs<SyncStatus.UpToDate>(first)
        assertEquals(
            listOf(
                "GET /oauth2/v3/userinfo",
                "GET /drive/v3/files",
                "GET /drive/v3/files/generateIds",
                "POST /upload/drive/v3/files",
                "GET /drive/v3/files",
            ),
            drive.requests,
        )
        val (properties, bytes) = drive.files.getValue("driveId1")
        assertEquals("base", properties["tallybookKind"])
        assertEquals(SyncFileKind.Base.wireName, properties["tallybookKind"])
        assertEquals("subject-A", fixtureOwner(bytes, properties))

        drive.requests.clear()
        fixture.write(movimientoAggregate("mov-2", ownStamp(10)))
        assertIs<SyncStatus.UpToDate>(h.run())
        assertEquals(
            listOf(
                "GET /drive/v3/files",
                "GET /drive/v3/files/generateIds",
                "POST /upload/drive/v3/files",
                "GET /drive/v3/files",
            ),
            drive.requests,
        )
        assertEquals("change", drive.files.getValue("driveId2").first["tallybookKind"])

        drive.requests.clear()
        assertIs<SyncStatus.UpToDate>(h.run(CycleMode.CheckOnly))
        assertEquals(listOf("GET /drive/v3/files"), drive.requests)
      }

  private fun fixtureOwner(bytes: ByteArray, properties: Map<String, String>): String {
    val expectation =
        SyncExpectation(CYCLE_OWNER.subject, CYCLE_OWNER.id, properties.getValue("sha256"))
    val decoded = assertIs<SyncDecodeResult.Decoded>(SyncCodec().decode(bytes, expectation))
    return decoded.envelope.ownerSubject
  }
}
