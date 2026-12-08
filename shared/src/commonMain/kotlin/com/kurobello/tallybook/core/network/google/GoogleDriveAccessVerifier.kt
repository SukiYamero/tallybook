package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.data.auth.DriveAccessVerifier
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal const val DRIVE_CHECK_CONTENT =
    "{\"tallybookAccessCheck\":1,\"containsFinancialData\":false}"
private const val GOOGLE_API_ORIGIN = "https://www.googleapis.com"
private const val MAX_RESPONSE_BYTES = 16_384L
private const val REQUEST_TIMEOUT_MILLIS = 15_000L
private const val CONNECTION_TIMEOUT_MILLIS = 10_000L
private val driveIdPattern = Regex("[A-Za-z0-9_-]{1,256}")
private val driveJson = Json {
  ignoreUnknownKeys = true
  encodeDefaults = true
}

internal fun createGoogleHttpClient(engine: HttpClientEngine): HttpClient =
    HttpClient(engine) {
      expectSuccess = false
      followRedirects = false
      install(HttpTimeout) {
        requestTimeoutMillis = REQUEST_TIMEOUT_MILLIS
        connectTimeoutMillis = CONNECTION_TIMEOUT_MILLIS
        socketTimeoutMillis = CONNECTION_TIMEOUT_MILLIS
      }
    }

/**
 * Checks that a Drive grant belongs to the selected account (same-bearer UserInfo `sub`) and that
 * it can create, read and delete a non-financial file in `appDataFolder`. An unconfirmed cleanup is
 * remembered per account and retried before that account's next check, so a stray file is deleted
 * without blocking other accounts.
 */
class GoogleDriveAccessVerifier internal constructor(private val client: HttpClient) :
    DriveAccessVerifier, AutoCloseable {
  private val pending = mutableMapOf<String, PendingCheck>()

  override suspend fun verify(
      account: GoogleAccount,
      grant: DriveAccessGrant,
  ): GoogleAccessResult<Unit> {
    val grantError =
        when {
          !grant.grantedScopes.containsAll(GoogleScopes.driveAccess) ->
              GoogleAccessError.PermissionDenied
          grant.accessToken.isBlank() -> GoogleAccessError.Unauthorized
          else -> null
        }
    if (grantError != null) return GoogleAccessResult.Failure(grantError)
    val token = grant.accessToken
    return try {
      verifySubject(account, token)
      reconcilePending(account, token) ?: performCheck(account, token)
    } catch (failure: DriveCheckException) {
      GoogleAccessResult.Failure(failure.error)
    } catch (_: SerializationException) {
      GoogleAccessResult.Failure(GoogleAccessError.InvalidResponse)
    } catch (_: HttpRequestTimeoutException) {
      GoogleAccessResult.Failure(GoogleAccessError.Network)
    } catch (_: IOException) {
      GoogleAccessResult.Failure(GoogleAccessError.Network)
    }
  }

  private suspend fun reconcilePending(
      account: GoogleAccount,
      token: String,
  ): GoogleAccessResult.Failure? {
    val unfinished = pending[account.subject] ?: return null
    // A 404 for an unconfirmed upload means it never landed, so there is nothing left to delete.
    val exists = unfinished.confirmedCreated || confirmCreated(token, unfinished.fileId)
    val cleaned = !exists || deleteFile(token, unfinished.fileId)
    if (cleaned) pending.remove(account.subject)
    return if (cleaned) null else GoogleAccessResult.Failure(GoogleAccessError.CleanupPending)
  }

  private suspend fun verifySubject(account: GoogleAccount, token: String) {
    val response = request(HttpMethod.Get, "/oauth2/v3/userinfo", token)
    response.requireSuccess()
    val identity = driveJson.decodeFromString<GoogleUserInfo>(response.body)
    if (identity.sub.isBlank()) throw DriveCheckException(GoogleAccessError.InvalidResponse)
    if (identity.sub != account.subject) {
      throw DriveCheckException(GoogleAccessError.IdentityMismatch)
    }
  }

  private suspend fun performCheck(
      account: GoogleAccount,
      token: String,
  ): GoogleAccessResult<Unit> {
    val subject = account.subject
    val fileId = generateId(token)
    pending[subject] = PendingCheck(fileId)
    var created = false
    var cleanupAttempted = false
    return try {
      val upload =
          request(
              HttpMethod.Post,
              "/upload/drive/v3/files?uploadType=multipart&fields=id",
              token,
              multipart(fileId),
          )
      if (
          upload.status == HttpStatusCode.Unauthorized || upload.status == HttpStatusCode.Forbidden
      ) {
        pending.remove(subject)
      }
      // 409 means the generated ID already exists; the download below checks it holds our bytes.
      if (upload.status != HttpStatusCode.Conflict) {
        upload.requireSuccess()
        val result = driveJson.decodeFromString<CreatedFile>(upload.body)
        if (result.id != fileId) throw DriveCheckException(GoogleAccessError.InvalidResponse)
      }
      created = true
      pending[subject] = PendingCheck(fileId, confirmedCreated = true)
      val downloaded = request(HttpMethod.Get, "/drive/v3/files/$fileId?alt=media", token)
      downloaded.requireSuccess()
      if (downloaded.body != DRIVE_CHECK_CONTENT) {
        throw DriveCheckException(GoogleAccessError.InvalidResponse)
      }
      cleanupAttempted = true
      if (!deleteFile(token, fileId)) {
        GoogleAccessResult.Failure(GoogleAccessError.CleanupPending)
      } else {
        pending.remove(subject)
        GoogleAccessResult.Success(Unit)
      }
    } finally {
      if (created && !cleanupAttempted && subject in pending) {
        withContext(NonCancellable) { if (deleteFile(token, fileId)) pending.remove(subject) }
      }
    }
  }

  private suspend fun generateId(token: String): String {
    val response =
        request(
            HttpMethod.Get,
            "/drive/v3/files/generateIds?space=appDataFolder&count=1&type=files",
            token,
        )
    response.requireSuccess()
    val generated = driveJson.decodeFromString<GeneratedIds>(response.body)
    val id = generated.ids.singleOrNull()
    if (generated.space != "appDataFolder" || id == null || !driveIdPattern.matches(id)) {
      throw DriveCheckException(GoogleAccessError.InvalidResponse)
    }
    return id
  }

  private suspend fun confirmCreated(token: String, fileId: String): Boolean {
    val response = request(HttpMethod.Get, "/drive/v3/files/$fileId?fields=id", token)
    if (response.status == HttpStatusCode.NotFound) return false
    response.requireSuccess()
    return driveJson.decodeFromString<CreatedFile>(response.body).id == fileId
  }

  private suspend fun deleteFile(token: String, fileId: String): Boolean =
      try {
        val response = request(HttpMethod.Delete, "/drive/v3/files/$fileId", token)
        response.status == HttpStatusCode.NoContent || response.status == HttpStatusCode.NotFound
      } catch (_: HttpRequestTimeoutException) {
        false
      } catch (_: IOException) {
        false
      }

  private suspend fun request(
      method: HttpMethod,
      path: String,
      token: String,
      body: String? = null,
  ): DriveResponse =
      client
          .prepareRequest("$GOOGLE_API_ORIGIN$path") {
            this.method = method
            bearerAuth(token)
            if (body != null) {
              contentType(ContentType.parse("multipart/related; boundary=tallybook_access_check"))
              setBody(body)
            }
          }
          .execute { response ->
            val bytes = response.bodyAsChannel().readBuffer(MAX_RESPONSE_BYTES + 1).readByteArray()
            if (bytes.size > MAX_RESPONSE_BYTES)
                throw DriveCheckException(GoogleAccessError.InvalidResponse)
            DriveResponse(response.status, bytes.decodeToString())
          }

  override fun close() {
    client.close()
  }
}

private fun multipart(fileId: String): String {
  val metadata =
      driveJson.encodeToString(CheckFileMetadata(fileId, "tallybook-access-check-$fileId.json"))
  return "--tallybook_access_check\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
      "--tallybook_access_check\r\nContent-Type: application/json\r\n\r\n$DRIVE_CHECK_CONTENT\r\n" +
      "--tallybook_access_check--\r\n"
}

private data class PendingCheck(val fileId: String, val confirmedCreated: Boolean = false)

private data class DriveResponse(val status: HttpStatusCode, val body: String) {
  fun requireSuccess() {
    if (status.isSuccess()) return
    val error =
        when (status) {
          HttpStatusCode.Unauthorized -> GoogleAccessError.Unauthorized
          HttpStatusCode.Forbidden -> GoogleAccessError.PermissionDenied
          HttpStatusCode.TooManyRequests -> GoogleAccessError.RateLimited
          else -> GoogleAccessError.RemoteFailure
        }
    throw DriveCheckException(error)
  }
}

private class DriveCheckException(val error: GoogleAccessError) : Exception()

@Serializable private data class GoogleUserInfo(val sub: String)

@Serializable private data class GeneratedIds(val ids: List<String>, val space: String)

@Serializable private data class CreatedFile(val id: String)

@Serializable
private data class CheckFileMetadata(
    val id: String,
    val name: String,
    val parents: List<String> = listOf("appDataFolder"),
    val appProperties: Map<String, String> = mapOf("tallybookKind" to "access-check"),
)
