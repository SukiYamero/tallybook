package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest

internal class GoogleDriveAccessVerifierTest {
  private val account = GoogleAccount("subject-A", "a@example.com", "A")
  private val grant = DriveAccessGrant("token", GoogleScopes.driveAccess)

  @Test
  fun mismatchedSubjectCannotCreateAFile() = runTest {
    var requests = 0
    val engine = MockEngine {
      requests++
      respond("""{"sub":"subject-B"}""", headers = jsonHeaders)
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      val failure = assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessError.IdentityMismatch, failure.error)
      assertEquals(1, requests)
    }
  }

  @Test
  fun missingScopeDoesNotSendCredentials() = runTest {
    var requests = 0
    val engine = MockEngine {
      requests++
      respond("{}", headers = jsonHeaders)
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      val failure =
          assertIs<GoogleAccessResult.Failure>(
              client.verify(account, DriveAccessGrant("token", setOf(GoogleScopes.OPEN_ID)))
          )
      assertEquals(GoogleAccessError.PermissionDenied, failure.error)
      assertEquals(0, requests)
    }
  }

  @Test
  fun successfulCheckVerifiesBytesAndDeletesExactGeneratedId() = runTest {
    val paths = mutableListOf<String>()
    val engine = MockEngine { request ->
      assertEquals("https", request.url.protocol.name)
      assertEquals("www.googleapis.com", request.url.host)
      assertEquals("Bearer token", request.headers[HttpHeaders.Authorization])
      paths += request.method.value + " " + request.url.encodedPath
      when (paths.size) {
        1 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
        2 -> {
          assertEquals("appDataFolder", request.url.parameters["space"])
          respond(
              """{"ids":["isolated-check-id"],"space":"appDataFolder"}""",
              headers = jsonHeaders,
          )
        }
        3 -> {
          val upload = assertIs<TextContent>(request.body).text
          assertTrue(upload.contains("\"parents\":[\"appDataFolder\"]"))
          assertTrue(upload.contains("\"tallybookKind\":\"access-check\""))
          assertTrue(upload.contains(DRIVE_CHECK_CONTENT))
          respond("""{"id":"isolated-check-id"}""", headers = jsonHeaders)
        }
        4 -> respond(DRIVE_CHECK_CONTENT, headers = jsonHeaders)
        else -> respond("", HttpStatusCode.NoContent)
      }
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      assertEquals(GoogleAccessResult.Success(Unit), client.verify(account, grant))
      assertEquals(
          listOf(
              "GET /oauth2/v3/userinfo",
              "GET /drive/v3/files/generateIds",
              "POST /upload/drive/v3/files",
              "GET /drive/v3/files/isolated-check-id",
              "DELETE /drive/v3/files/isolated-check-id",
          ),
          paths,
      )
    }
  }

  @Test
  fun conflictRequiresComparingRemoteContent() = runTest {
    var requests = 0
    val engine = MockEngine {
      requests++
      when (requests) {
        1 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
        2 -> respond("""{"ids":["check-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
        3 -> respond("{}", HttpStatusCode.Conflict, jsonHeaders)
        4 -> respond("wrong bytes", headers = jsonHeaders)
        else -> respond("", HttpStatusCode.NoContent)
      }
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      val failure = assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessError.InvalidResponse, failure.error)
      assertEquals(5, requests)
    }
  }

  @Test
  fun failedCleanupRetainsExactIdWithoutReportingSuccess() = runTest {
    var requests = 0
    val engine = MockEngine {
      requests++
      when (requests) {
        1 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
        2 -> respond("""{"ids":["check-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
        3 -> respond("""{"id":"check-id"}""", headers = jsonHeaders)
        4 -> respond(DRIVE_CHECK_CONTENT, headers = jsonHeaders)
        else -> respond("{}", HttpStatusCode.ServiceUnavailable, jsonHeaders)
      }
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      val failure = assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessError.CleanupPending, failure.error)
    }
  }

  @Test
  fun redirectDoesNotSendBearerToAnotherHost() = runTest {
    var requests = 0
    val engine = MockEngine {
      requests++
      respond(
          "",
          HttpStatusCode.Found,
          headersOf(HttpHeaders.Location, "https://example.com/steal"),
      )
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(1, requests)
    }
  }

  @Test
  fun cancellationPropagatesWithoutReportingRemoteSuccess() = runTest {
    val engine = MockEngine { throw CancellationException("cancelled") }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      assertFailsWith<CancellationException> { client.verify(account, grant) }
    }
  }

  @Test
  fun malformedGeneratedIdCannotChooseCredentialDestination() = runTest {
    var requests = 0
    val engine = MockEngine {
      requests++
      if (requests == 1) respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
      else
          respond(
              """{"ids":["https://example.com/steal"],"space":"appDataFolder"}""",
              headers = jsonHeaders,
          )
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      val failure = assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessError.InvalidResponse, failure.error)
      assertEquals(2, requests)
    }
  }

  @Test
  fun uncertainUploadRetainsGeneratedIdForReconciliation() = runTest {
    var requests = 0
    val engine = MockEngine {
      requests++
      when (requests) {
        1 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
        2 -> respond("""{"ids":["pending-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
        else -> respond("{}", HttpStatusCode.ServiceUnavailable, jsonHeaders)
      }
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      val failure = assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessError.RemoteFailure, failure.error)
      assertEquals(3, requests)
    }
  }

  @Test
  fun retryCleansPreviousExactIdBeforeCreatingAnotherFile() = runTest {
    val requests = mutableListOf<String>()
    val engine = MockEngine { request ->
      requests += request.method.value + " " + request.url.encodedPath
      when (requests.size) {
        1,
        6 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
        2 -> respond("""{"ids":["pending-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
        3 -> respond("""{"id":"pending-id"}""", headers = jsonHeaders)
        4,
        10 -> respond(DRIVE_CHECK_CONTENT, headers = jsonHeaders)
        5 -> respond("{}", HttpStatusCode.ServiceUnavailable, jsonHeaders)
        7,
        11 -> respond("", HttpStatusCode.NoContent)
        8 -> respond("""{"ids":["new-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
        else -> respond("""{"id":"new-id"}""", headers = jsonHeaders)
      }
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessResult.Success(Unit), client.verify(account, grant))
      assertEquals("DELETE /drive/v3/files/pending-id", requests[6])
      assertEquals("GET /drive/v3/files/generateIds", requests[7])
      assertEquals("DELETE /drive/v3/files/new-id", requests[10])
    }
  }

  @Test
  fun cancellationAfterVerifiedCreationAttemptsExactIdCleanup() = runTest {
    val requests = mutableListOf<String>()
    val engine = MockEngine { request ->
      requests += request.method.value + " " + request.url.encodedPath
      when (requests.size) {
        1 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
        2 -> respond("""{"ids":["cancelled-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
        3 -> respond("""{"id":"cancelled-id"}""", headers = jsonHeaders)
        4 -> throw CancellationException("cancelled during download")
        else -> respond("", HttpStatusCode.NoContent)
      }
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      assertFailsWith<CancellationException> { client.verify(account, grant) }
      assertEquals("DELETE /drive/v3/files/cancelled-id", requests.last())
    }
  }

  @Test
  fun missingUncertainUploadIsForgottenAndAFreshCheckRuns() = runTest {
    val requests = mutableListOf<String>()
    val engine = MockEngine { request ->
      requests += request.method.value + " " + request.url.encodedPath
      when (requests.size) {
        1,
        4 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
        2 -> respond("""{"ids":["uncertain-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
        3 -> respond("{}", HttpStatusCode.ServiceUnavailable, jsonHeaders)
        5 -> respond("{}", HttpStatusCode.NotFound, jsonHeaders)
        6 -> respond("""{"ids":["fresh-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
        7 -> respond("""{"id":"fresh-id"}""", headers = jsonHeaders)
        8 -> respond(DRIVE_CHECK_CONTENT, headers = jsonHeaders)
        else -> respond("", HttpStatusCode.NoContent)
      }
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessResult.Success(Unit), client.verify(account, grant))
      assertEquals("GET /drive/v3/files/uncertain-id", requests[4])
      assertEquals("DELETE /drive/v3/files/fresh-id", requests.last())
      assertEquals(9, requests.size)
    }
  }

  @Test
  fun pendingCheckOfAnotherAccountDoesNotBlockLinking() = runTest {
    val other = GoogleAccount("subject-B", "b@example.com", "B")
    val requests = mutableListOf<String>()
    val engine = MockEngine { request ->
      requests += request.method.value + " " + request.url.encodedPath
      when (requests.size) {
        1 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
        2 -> respond("""{"ids":["pending-a"],"space":"appDataFolder"}""", headers = jsonHeaders)
        3 -> respond("{}", HttpStatusCode.ServiceUnavailable, jsonHeaders)
        4 -> respond("""{"sub":"subject-B"}""", headers = jsonHeaders)
        5 -> respond("""{"ids":["check-b"],"space":"appDataFolder"}""", headers = jsonHeaders)
        6 -> respond("""{"id":"check-b"}""", headers = jsonHeaders)
        7 -> respond(DRIVE_CHECK_CONTENT, headers = jsonHeaders)
        else -> respond("", HttpStatusCode.NoContent)
      }
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessResult.Success(Unit), client.verify(other, grant))
      assertTrue(requests.none { it.endsWith("pending-a") })
      assertEquals("DELETE /drive/v3/files/check-b", requests.last())
    }
  }

  @Test
  fun definitiveCreateRejectionDoesNotBlockAFreshRetry() = runTest {
    for (rejection in listOf(HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden)) {
      val requests = mutableListOf<String>()
      val engine = MockEngine { request ->
        requests += request.method.value + " " + request.url.encodedPath
        when (requests.size) {
          1,
          4 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
          2 -> respond("""{"ids":["rejected-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
          3 -> respond("{}", rejection, jsonHeaders)
          5 -> respond("""{"ids":["retry-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
          6 -> respond("""{"id":"retry-id"}""", headers = jsonHeaders)
          7 -> respond(DRIVE_CHECK_CONTENT, headers = jsonHeaders)
          else -> respond("", HttpStatusCode.NoContent)
        }
      }
      GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
        val failure = assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
        val expected =
            if (rejection == HttpStatusCode.Unauthorized) GoogleAccessError.Unauthorized
            else GoogleAccessError.PermissionDenied
        assertEquals(expected, failure.error)
        assertEquals(
            GoogleAccessResult.Success(Unit),
            client.verify(account, DriveAccessGrant("fresh-token", GoogleScopes.driveAccess)),
        )
        assertEquals("GET /drive/v3/files/generateIds", requests[4])
        assertEquals("DELETE /drive/v3/files/retry-id", requests.last())
        assertEquals(8, requests.size)
      }
    }
  }

  @Test
  fun fullDriveIsReportedAsPermissionDeniedAndDoesNotBlockARetry() = runTest {
    val requests = mutableListOf<String>()
    val engine = MockEngine { request ->
      requests += request.method.value + " " + request.url.encodedPath
      when (requests.size) {
        1,
        4 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
        2 -> respond("""{"ids":["full-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
        3 ->
            respond(
                """{"error":{"errors":[{"reason":"storageQuotaExceeded"}]}}""",
                HttpStatusCode.Forbidden,
                jsonHeaders,
            )
        else -> respond("{}", HttpStatusCode.ServiceUnavailable, jsonHeaders)
      }
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      val failure = assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessError.PermissionDenied, failure.error)
      assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals("GET /drive/v3/files/generateIds", requests[4])
    }
  }

  @Test
  fun rateLimitedUploadIsReportedAndRetainsTheGeneratedId() = runTest {
    val requests = mutableListOf<String>()
    val engine = MockEngine { request ->
      requests += request.method.value + " " + request.url.encodedPath
      when (requests.size) {
        1,
        4 -> respond("""{"sub":"subject-A"}""", headers = jsonHeaders)
        2 -> respond("""{"ids":["limited-id"],"space":"appDataFolder"}""", headers = jsonHeaders)
        3 ->
            respond(
                """{"error":{"errors":[{"reason":"userRateLimitExceeded"}]}}""",
                HttpStatusCode.Forbidden,
                jsonHeaders,
            )
        else -> respond("{}", HttpStatusCode.NotFound, jsonHeaders)
      }
    }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      val failure = assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessError.RateLimited, failure.error)
      assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals("GET /drive/v3/files/limited-id", requests[4])
    }
  }

  @Test
  fun transportFailureIsReportedAsNetwork() = runTest {
    val engine = MockEngine { throw HttpRequestTimeoutException("https://x", 1L) }
    GoogleDriveAccessVerifier(createGoogleHttpClient(engine)).use { client ->
      val failure = assertIs<GoogleAccessResult.Failure>(client.verify(account, grant))
      assertEquals(GoogleAccessError.Network, failure.error)
    }
  }

  private companion object {
    val jsonHeaders = headersOf(HttpHeaders.ContentType, "application/json")
  }
}
