package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import io.ktor.http.HttpMethod
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private const val USER_INFO_PATH = "/oauth2/v3/userinfo"
private const val USER_INFO_MAX_BYTES = 16_384L
private val userInfoJson = Json { ignoreUnknownKeys = true }

@Serializable private class GoogleUserInfo(val sub: String)

/** The stable account subject the bearer of [grant] belongs to, from the same-bearer UserInfo. */
internal suspend fun GoogleApiTransport.userInfoSubject(
    grant: DriveAccessGrant
): GoogleAccessResult<String> =
    when (
        val response =
            call(grant, GoogleApiRequest(HttpMethod.Get, USER_INFO_PATH, USER_INFO_MAX_BYTES))
    ) {
      is GoogleApiResult.Failure -> GoogleAccessResult.Failure(response.error.toAccessError())
      is GoogleApiResult.Success -> decodeSubject(response.value)
    }

private fun decodeSubject(body: ByteArray): GoogleAccessResult<String> =
    try {
      val subject = userInfoJson.decodeFromString<GoogleUserInfo>(body.decodeToString()).sub
      if (subject.isBlank()) {
        GoogleAccessResult.Failure(GoogleAccessError.InvalidResponse)
      } else {
        GoogleAccessResult.Success(subject)
      }
    } catch (_: SerializationException) {
      GoogleAccessResult.Failure(GoogleAccessError.InvalidResponse)
    }

private val accessErrors =
    mapOf(
        GoogleApiError.Unauthorized to GoogleAccessError.Unauthorized,
        GoogleApiError.PermissionDenied to GoogleAccessError.PermissionDenied,
        GoogleApiError.StorageFull to GoogleAccessError.PermissionDenied,
        GoogleApiError.RateLimited to GoogleAccessError.RateLimited,
        GoogleApiError.InvalidResponse to GoogleAccessError.InvalidResponse,
        GoogleApiError.Network to GoogleAccessError.Network,
    )

internal fun GoogleApiError.toAccessError(): GoogleAccessError =
    accessErrors[this] ?: GoogleAccessError.RemoteFailure
