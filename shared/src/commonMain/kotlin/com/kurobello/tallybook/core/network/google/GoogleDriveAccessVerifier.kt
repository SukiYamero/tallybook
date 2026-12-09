package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.data.auth.DriveAccessVerifier
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal const val DRIVE_CHECK_CONTENT =
    "{\"tallybookAccessCheck\":1,\"containsFinancialData\":false}"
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
class GoogleDriveAccessVerifier internal constructor(client: HttpClient) :
    DriveAccessVerifier, AutoCloseable {
  private val transport = GoogleApiTransport(client)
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
    return try {
      verifySubject(account, grant)
      reconcilePending(account, grant) ?: performCheck(account, grant)
    } catch (failure: DriveCheckException) {
      GoogleAccessResult.Failure(failure.error)
    } catch (_: SerializationException) {
      GoogleAccessResult.Failure(GoogleAccessError.InvalidResponse)
    }
  }

  private suspend fun reconcilePending(
      account: GoogleAccount,
      grant: DriveAccessGrant,
  ): GoogleAccessResult.Failure? {
    val unfinished = pending[account.subject] ?: return null
    // A 404 for an unconfirmed upload means it never landed, so there is nothing left to delete.
    val exists = unfinished.confirmedCreated || confirmCreated(grant, unfinished.fileId)
    val cleaned = !exists || deleteFile(grant, unfinished.fileId)
    if (cleaned) pending.remove(account.subject)
    return if (cleaned) null else GoogleAccessResult.Failure(GoogleAccessError.CleanupPending)
  }

  private suspend fun verifySubject(account: GoogleAccount, grant: DriveAccessGrant) {
    val response = request(HttpMethod.Get, "/oauth2/v3/userinfo", grant).orThrow()
    val identity = driveJson.decodeFromString<GoogleUserInfo>(response)
    if (identity.sub.isBlank()) throw DriveCheckException(GoogleAccessError.InvalidResponse)
    if (identity.sub != account.subject) {
      throw DriveCheckException(GoogleAccessError.IdentityMismatch)
    }
  }

  private suspend fun performCheck(
      account: GoogleAccount,
      grant: DriveAccessGrant,
  ): GoogleAccessResult<Unit> {
    val subject = account.subject
    val fileId = generateId(grant)
    pending[subject] = PendingCheck(fileId)
    var created = false
    var cleanupAttempted = false
    return try {
      val upload =
          request(
              HttpMethod.Post,
              "/upload/drive/v3/files",
              grant,
              mapOf("uploadType" to "multipart", "fields" to "id"),
              multipart(fileId),
          )
      if (upload is GoogleApiResult.Failure && upload.error in definitiveRejections) {
        pending.remove(subject)
      }
      // Conflict means the generated ID already exists; the download below checks it holds our
      // bytes.
      if (upload !is GoogleApiResult.Failure || upload.error != GoogleApiError.Conflict) {
        val result = driveJson.decodeFromString<CreatedFile>(upload.orThrow())
        if (result.id != fileId) throw DriveCheckException(GoogleAccessError.InvalidResponse)
      }
      created = true
      pending[subject] = PendingCheck(fileId, confirmedCreated = true)
      val downloaded =
          request(HttpMethod.Get, "/drive/v3/files/$fileId", grant, mapOf("alt" to "media"))
      if (downloaded.orThrow() != DRIVE_CHECK_CONTENT) {
        throw DriveCheckException(GoogleAccessError.InvalidResponse)
      }
      cleanupAttempted = true
      if (!deleteFile(grant, fileId)) {
        GoogleAccessResult.Failure(GoogleAccessError.CleanupPending)
      } else {
        pending.remove(subject)
        GoogleAccessResult.Success(Unit)
      }
    } finally {
      if (created && !cleanupAttempted && subject in pending) {
        withContext(NonCancellable) { if (deleteFile(grant, fileId)) pending.remove(subject) }
      }
    }
  }

  private suspend fun generateId(grant: DriveAccessGrant): String {
    val response =
        request(
            HttpMethod.Get,
            "/drive/v3/files/generateIds",
            grant,
            mapOf("space" to "appDataFolder", "count" to "1", "type" to "files"),
        )
    val generated = driveJson.decodeFromString<GeneratedIds>(response.orThrow())
    val id = generated.ids.singleOrNull()
    if (generated.space != "appDataFolder" || id == null || !driveIdPattern.matches(id)) {
      throw DriveCheckException(GoogleAccessError.InvalidResponse)
    }
    return id
  }

  private suspend fun confirmCreated(grant: DriveAccessGrant, fileId: String): Boolean {
    val response =
        request(HttpMethod.Get, "/drive/v3/files/$fileId", grant, mapOf("fields" to "id"))
    if (response is GoogleApiResult.Failure && response.error == GoogleApiError.NotFound) {
      return false
    }
    return driveJson.decodeFromString<CreatedFile>(response.orThrow()).id == fileId
  }

  private suspend fun deleteFile(grant: DriveAccessGrant, fileId: String): Boolean =
      when (val response = request(HttpMethod.Delete, "/drive/v3/files/$fileId", grant)) {
        is GoogleApiResult.Success -> true
        is GoogleApiResult.Failure -> response.error == GoogleApiError.NotFound
      }

  private suspend fun request(
      method: HttpMethod,
      path: String,
      grant: DriveAccessGrant,
      query: Map<String, String> = emptyMap(),
      body: GoogleApiBody? = null,
  ): GoogleApiResult<ByteArray> =
      transport.call(grant, GoogleApiRequest(method, path, MAX_RESPONSE_BYTES, query, body))

  override fun close() {
    transport.close()
  }
}

private fun multipart(fileId: String): GoogleApiBody {
  val metadata =
      driveJson.encodeToString(CheckFileMetadata(fileId, "tallybook-access-check-$fileId.json"))
  return GoogleApiBody.Text(
      ContentType.parse("multipart/related; boundary=tallybook_access_check"),
      "--tallybook_access_check\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
          "--tallybook_access_check\r\nContent-Type: application/json\r\n\r\n$DRIVE_CHECK_CONTENT\r\n" +
          "--tallybook_access_check--\r\n",
  )
}

private data class PendingCheck(val fileId: String, val confirmedCreated: Boolean = false)

private val definitiveRejections =
    setOf(GoogleApiError.Unauthorized, GoogleApiError.PermissionDenied, GoogleApiError.StorageFull)

private val accessErrors =
    mapOf(
        GoogleApiError.Unauthorized to GoogleAccessError.Unauthorized,
        GoogleApiError.PermissionDenied to GoogleAccessError.PermissionDenied,
        GoogleApiError.StorageFull to GoogleAccessError.PermissionDenied,
        GoogleApiError.RateLimited to GoogleAccessError.RateLimited,
        GoogleApiError.InvalidResponse to GoogleAccessError.InvalidResponse,
        GoogleApiError.Network to GoogleAccessError.Network,
    )

private fun GoogleApiResult<ByteArray>.orThrow(): String =
    when (this) {
      is GoogleApiResult.Success -> value.decodeToString()
      is GoogleApiResult.Failure ->
          throw DriveCheckException(accessErrors[error] ?: GoogleAccessError.RemoteFailure)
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
