package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeoutCapability
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.io.IOException

internal class GoogleApiTransportTest {
  private val grant = DriveAccessGrant(TOKEN, GoogleScopes.driveAccess)

  private suspend fun GoogleApiTransport.get(
      path: String = "/drive/v3/files",
      maxResponseBytes: Long = SMALL_CAP,
      query: Map<String, String> = emptyMap(),
      grant: DriveAccessGrant = this@GoogleApiTransportTest.grant,
  ) = call(grant, GoogleApiRequest(HttpMethod.Get, path, maxResponseBytes, query))

  private fun transport(engine: MockEngine) = GoogleApiTransport(createGoogleHttpClient(engine))

  @Test
  fun everyRequestGoesToTheFixedOriginWithTheBearerAndTheQuery() = runTest {
    var seen: HttpRequestData? = null
    val engine = MockEngine { request ->
      seen = request
      respond("{}", headers = jsonHeaders)
    }
    transport(engine).use { transport ->
      val result =
          transport.get(
              "/drive/v3/files/abc",
              query = mapOf("fields" to "id,size", "q" to "name = 'x y'"),
          )
      assertIs<GoogleApiResult.Success<ByteArray>>(result)
    }
    val request = assertNotNull(seen)
    assertEquals("https", request.url.protocol.name)
    assertEquals("www.googleapis.com", request.url.host)
    assertEquals("/drive/v3/files/abc", request.url.encodedPath)
    assertEquals("id,size", request.url.parameters["fields"])
    assertEquals("name = 'x y'", request.url.parameters["q"])
    assertEquals("Bearer $TOKEN", request.headers[HttpHeaders.Authorization])
  }

  @Test
  fun aCallerCannotPickAnotherHostOrSmuggleAQuery() = runTest {
    var requests = 0
    val engine = MockEngine {
      requests++
      respond("{}", headers = jsonHeaders)
    }
    transport(engine).use { transport ->
      for (path in
          listOf(
              "https://evil.example/steal",
              "//evil.example/steal",
              "@evil.example",
              "drive/v3/files",
              "/drive/v3/files?alt=media",
              "/drive/v3/files#frag",
              "/drive\\evil",
              "/drive /v3",
          )) {
        assertFailsWith<IllegalArgumentException>(path) { transport.get(path) }
      }
    }
    assertEquals(0, requests)
  }

  @Test
  fun blankTokenIsRejectedWithoutSendingARequest() = runTest {
    var requests = 0
    val engine = MockEngine {
      requests++
      respond("{}", headers = jsonHeaders)
    }
    transport(engine).use { transport ->
      val result = transport.get(grant = DriveAccessGrant(" ", GoogleScopes.driveAccess))
      assertEquals(GoogleApiResult.Failure(GoogleApiError.Unauthorized), result)
    }
    assertEquals(0, requests)
  }

  @Test
  fun redirectIsNotFollowedAndNeverCarriesTheBearerElsewhere() = runTest {
    val hosts = mutableListOf<String>()
    val engine = MockEngine { request ->
      hosts += request.url.host
      respond(
          "",
          HttpStatusCode.Found,
          headersOf(HttpHeaders.Location, "https://example.com/steal"),
      )
    }
    transport(engine).use { transport ->
      assertEquals(GoogleApiResult.Failure(GoogleApiError.Configuration), transport.get())
    }
    assertEquals(listOf("www.googleapis.com"), hosts)
  }

  @Test
  fun responseAtTheCapIsReturnedAndOneByteMoreIsInvalid() = runTest {
    val engine = MockEngine { request ->
      val size = request.url.parameters["size"]!!.toInt()
      respond(ByteArray(size) { 7 }, headers = jsonHeaders)
    }
    transport(engine).use { transport ->
      val atCap = transport.get(maxResponseBytes = 100, query = mapOf("size" to "100"))
      assertEquals(100, assertIs<GoogleApiResult.Success<ByteArray>>(atCap).value.size)
      val over = transport.get(maxResponseBytes = 100, query = mapOf("size" to "101"))
      assertEquals(GoogleApiResult.Failure(GoogleApiError.InvalidResponse), over)
    }
  }

  @Test
  fun capIsPerCall() = runTest {
    val engine = MockEngine { respond(ByteArray(2_000), headers = jsonHeaders) }
    transport(engine).use { transport ->
      assertIs<GoogleApiResult.Failure>(transport.get(maxResponseBytes = 1_000))
      assertIs<GoogleApiResult.Success<ByteArray>>(transport.get(maxResponseBytes = 2_000))
    }
  }

  @Test
  fun oversizedErrorBodyStillMapsTheStatus() = runTest {
    val engine = MockEngine {
      respond(ByteArray(200_000) { '{'.code.toByte() }, HttpStatusCode.ServiceUnavailable)
    }
    transport(engine).use { transport ->
      assertEquals(GoogleApiResult.Failure(GoogleApiError.Transient), transport.get())
    }
  }

  @Test
  fun timeoutScalesOneSecondPerFull64KiBAndIsCapped() {
    val kib = 1_024L
    val expected =
        mapOf(
            0L to 15,
            1L to 15,
            64 * kib - 1 to 15,
            64 * kib to 16,
            128 * kib to 17,
            5_000_000L to 91,
            10 * 1_024 * kib to 175,
            165 * 64 * kib to 180,
            Long.MAX_VALUE to 180,
        )
    for ((bytes, seconds) in expected) {
      assertEquals(seconds.seconds, timeoutFor(bytes), "bytes=$bytes")
    }
    assertEquals(15.seconds, timeoutFor(-1))
  }

  @Test
  fun requestCarriesTheTimeoutOfTheLargerOfBodyAndResponseCap() = runTest {
    val requestTimeouts = mutableListOf<Long?>()
    val socketTimeouts = mutableListOf<Long?>()
    val engine = MockEngine { request ->
      val config = request.getCapabilityOrNull(HttpTimeoutCapability)
      requestTimeouts += config?.requestTimeoutMillis
      socketTimeouts += config?.socketTimeoutMillis
      respond("{}", headers = jsonHeaders)
    }
    transport(engine).use { transport ->
      transport.get(maxResponseBytes = SMALL_CAP)
      transport.get(maxResponseBytes = 5_000_000)
      transport.get(maxResponseBytes = Long.MAX_VALUE / 2)
      val upload = GoogleApiBody.Bytes(ContentType.Application.OctetStream, ByteArray(640 * 1_024))
      transport.call(
          grant,
          GoogleApiRequest(HttpMethod.Post, "/upload/drive/v3/files", SMALL_CAP, body = upload),
      )
    }
    assertEquals(listOf<Long?>(15_000, 91_000, 180_000, 25_000), requestTimeouts)
    assertEquals(requestTimeouts, socketTimeouts)
  }

  @Test
  fun everyReasonMapsToItsErrorKind() = runTest {
    val cases =
        listOf(
            Case(401, null, GoogleApiError.Unauthorized),
            Case(401, "authError", GoogleApiError.Unauthorized),
            Case(403, null, GoogleApiError.PermissionDenied),
            Case(403, "forbidden", GoogleApiError.PermissionDenied),
            Case(403, "insufficientFilePermissions", GoogleApiError.PermissionDenied),
            Case(403, "appNotAuthorizedToFile", GoogleApiError.PermissionDenied),
            Case(403, "storageQuotaExceeded", GoogleApiError.StorageFull),
            Case(403, "rateLimitExceeded", GoogleApiError.RateLimited),
            Case(403, "userRateLimitExceeded", GoogleApiError.RateLimited),
            Case(403, "sharingRateLimitExceeded", GoogleApiError.RateLimited),
            Case(403, "dailyLimitExceeded", GoogleApiError.Configuration),
            Case(403, "accessNotConfigured", GoogleApiError.Configuration),
            Case(429, null, GoogleApiError.RateLimited),
            Case(429, "rateLimitExceeded", GoogleApiError.RateLimited),
            Case(408, null, GoogleApiError.Transient),
            Case(500, null, GoogleApiError.Transient),
            Case(500, "backendError", GoogleApiError.Transient),
            Case(502, null, GoogleApiError.Transient),
            Case(503, null, GoogleApiError.Transient),
            Case(504, null, GoogleApiError.Transient),
            Case(404, null, GoogleApiError.NotFound),
            Case(404, "notFound", GoogleApiError.NotFound),
            Case(409, null, GoogleApiError.Conflict),
            Case(400, null, GoogleApiError.Configuration),
            Case(400, "badRequest", GoogleApiError.Configuration),
            Case(405, null, GoogleApiError.Configuration),
            Case(302, null, GoogleApiError.Configuration),
        )
    for (case in cases) {
      val engine = MockEngine {
        respond(case.body(), HttpStatusCode.fromValue(case.status), jsonHeaders)
      }
      transport(engine).use { transport ->
        assertEquals(GoogleApiResult.Failure(case.expected), transport.get(), case.toString())
      }
    }
  }

  @Test
  fun forbiddenReasonIsFoundAmongSeveralAndInTheDetailsList() = runTest {
    val bodies =
        mapOf(
            """{"error":{"errors":[{"reason":"other"},{"reason":"storageQuotaExceeded"}]}}""" to
                GoogleApiError.StorageFull,
            """{"error":{"details":[{"@type":"x","reason":"userRateLimitExceeded"}]}}""" to
                GoogleApiError.RateLimited,
            """{"error":"invalid_token"}""" to GoogleApiError.PermissionDenied,
            "not json" to GoogleApiError.PermissionDenied,
            "" to GoogleApiError.PermissionDenied,
            """{"error":{"errors":[{"reason":"storageQuotaExceeded"""" to
                GoogleApiError.PermissionDenied,
        )
    for ((body, expected) in bodies) {
      val engine = MockEngine { respond(body, HttpStatusCode.Forbidden, jsonHeaders) }
      transport(engine).use { transport ->
        assertEquals(GoogleApiResult.Failure(expected), transport.get(), body)
      }
    }
  }

  @Test
  fun ioAndTimeoutFailuresAreNetworkErrors() = runTest {
    for (failure in
        listOf<Throwable>(IOException("down"), HttpRequestTimeoutException("https://x", 1L))) {
      val engine = MockEngine { throw failure }
      transport(engine).use { transport ->
        assertEquals(GoogleApiResult.Failure(GoogleApiError.Network), transport.get())
      }
    }
  }

  @Test
  fun cancellationIsNotSwallowed() = runTest {
    val engine = MockEngine { throw CancellationException("cancelled") }
    transport(engine).use { transport ->
      assertFailsWith<CancellationException> { transport.get() }
    }
  }

  @Test
  fun dateHeaderIsParsedOnSuccess() = runTest {
    val engine = MockEngine {
      respond(
          "{}",
          headers =
              headersOf(
                  HttpHeaders.ContentType to listOf("application/json"),
                  HttpHeaders.Date to listOf("Tue, 08 Dec 2026 10:00:05 GMT"),
              ),
      )
    }
    transport(engine).use { transport ->
      val result = assertIs<GoogleApiResult.Success<ByteArray>>(transport.get())
      assertEquals(Instant.parse("2026-12-08T10:00:05Z"), result.serverTime)
    }
  }

  @Test
  fun missingOrMalformedDateGivesNullServerTime() = runTest {
    val dates =
        listOf(
            null,
            "",
            "yesterday",
            "Tue, 32 Dec 2026 10:00:05 GMT",
            "Tue, 08 Foo 2026 10:00:05 GMT",
            "Tue, 08 Dec 2026 25:00:05 GMT",
            "2026-12-08T10:00:05Z",
        )
    for (date in dates) {
      val engine = MockEngine {
        val headers =
            if (date == null) jsonHeaders
            else
                headersOf(
                    HttpHeaders.ContentType to listOf("json"),
                    HttpHeaders.Date to listOf(date),
                )
        respond("{}", headers = headers)
      }
      transport(engine).use { transport ->
        val result = assertIs<GoogleApiResult.Success<ByteArray>>(transport.get())
        assertNull(result.serverTime, date)
        assertEquals("{}", result.value.decodeToString())
      }
    }
  }

  @Test
  fun mapKeepsTheServerTimeAndPassesFailuresThrough() {
    val time = Instant.parse("2026-12-08T10:00:05Z")
    val success: GoogleApiResult<Int> = GoogleApiResult.Success(2, time)
    assertEquals<Any>(GoogleApiResult.Success("22", time), success.map { "$it$it" })
    val failure: GoogleApiResult<Int> = GoogleApiResult.Failure(GoogleApiError.NotFound)
    assertEquals<Any>(failure, failure.map { "$it" })
  }

  @Test
  fun multipartBodyIsBinarySafeAndDeclaresItsBoundary() = runTest {
    var seen: HttpRequestData? = null
    val engine = MockEngine { request ->
      seen = request
      respond("{}", headers = jsonHeaders)
    }
    val media = ByteArray(256) { it.toByte() }
    transport(engine).use { transport ->
      val body =
          GoogleApiBody.MultipartRelated(
              """{"name":"x"}""",
              ContentType.Application.OctetStream,
              media,
              boundary = "b0undary",
          )
      transport.call(
          grant,
          GoogleApiRequest(HttpMethod.Post, "/upload/drive/v3/files", SMALL_CAP, body = body),
      )
    }
    val request = assertNotNull(seen)
    assertEquals("multipart/related; boundary=b0undary", request.body.contentType.toString())
    val bytes = assertIs<ByteArrayContent>(request.body).bytes()
    val head =
        "--b0undary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n{\"name\":\"x\"}\r\n" +
            "--b0undary\r\nContent-Type: application/octet-stream\r\n\r\n"
    val tail = "\r\n--b0undary--\r\n"
    val expected = head.encodeToByteArray() + media + tail.encodeToByteArray()
    assertContentEquals(expected, bytes)
  }

  @Test
  fun generatedBoundariesDifferBetweenBodies() {
    val first = GoogleApiBody.MultipartRelated("{}", ContentType.Application.Json, ByteArray(0))
    val second = GoogleApiBody.MultipartRelated("{}", ContentType.Application.Json, ByteArray(0))
    assertTrue(first.contentType != second.contentType)
  }

  @Test
  fun tokenNeverAppearsInErrorsOrToString() = runTest {
    val echo =
        """{"error":{"message":"Bearer $TOKEN rejected","errors":[{"reason":"authError"}]}}"""
    val outcomes = mutableListOf<GoogleApiResult<ByteArray>>()
    val engines =
        listOf(
            MockEngine { respond(echo, HttpStatusCode.Unauthorized, jsonHeaders) },
            MockEngine { respond(echo, HttpStatusCode.Forbidden, jsonHeaders) },
            MockEngine { respond(echo, HttpStatusCode.OK, jsonHeaders) },
            MockEngine { throw IOException("connection to $TOKEN failed") },
        )
    for (engine in engines) {
      transport(engine).use { transport -> outcomes += transport.get() }
    }
    val rendered = outcomes.joinToString { it.toString() }
    assertFalse(TOKEN in rendered)
    assertFalse(TOKEN in transport(engines.first()).toString())
    assertFalse(TOKEN in grant.toString())
    assertEquals(
        listOf(GoogleApiError.Unauthorized, GoogleApiError.PermissionDenied, null),
        outcomes.take(3).map { (it as? GoogleApiResult.Failure)?.error },
    )
  }

  private class Case(val status: Int, val reason: String?, val expected: GoogleApiError) {
    fun body(): String =
        if (reason == null) "{}"
        else """{"error":{"errors":[{"reason":"$reason"}],"code":$status}}"""

    override fun toString() = "$status/$reason"
  }

  private companion object {
    const val TOKEN = "ya29.secret-token-value"
    const val SMALL_CAP = 16_384L
    val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
  }
}
