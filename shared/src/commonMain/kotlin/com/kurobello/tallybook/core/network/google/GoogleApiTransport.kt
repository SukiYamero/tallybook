package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLProtocol
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.encodedPath
import io.ktor.http.isSuccess
import io.ktor.utils.io.readBuffer
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.io.IOException
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private const val GOOGLE_API_HOST = "www.googleapis.com"
private const val ERROR_BODY_LIMIT_BYTES = 16_384L
private const val BASE_TIMEOUT_SECONDS = 15L
private const val BYTES_PER_EXTRA_SECOND = 65_536L
private const val MAX_TIMEOUT_SECONDS = 180L
private const val BOUNDARY_RANDOM_BYTES = 16
private const val SERVER_ERROR_FIRST = 500
private const val SERVER_ERROR_LAST = 599
private const val HEX_RADIX = 16
private const val HEX_PAD = 2
private val httpDatePattern =
    Regex(
        "[A-Za-z]{3}, (?<day>\\d{2}) (?<month>[A-Za-z]{3}) (?<year>\\d{4}) " +
            "(?<hour>\\d{2}):(?<minute>\\d{2}):(?<second>\\d{2}) GMT"
    )
private val monthNumbers =
    listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        .withIndex()
        .associate { (index, name) -> name to index + 1 }
private val errorJson = Json { ignoreUnknownKeys = true }

/** What a failed Google API call means to the caller; never carries a token or a server message. */
internal enum class GoogleApiError {
  Unauthorized,
  PermissionDenied,
  StorageFull,
  RateLimited,
  Transient,
  NotFound,
  Conflict,
  Configuration,
  InvalidResponse,
  Network,
}

internal sealed interface GoogleApiResult<out T> {
  /** [serverTime] is Google's `Date` header, `null` when absent or unparseable. */
  data class Success<out T>(val value: T, val serverTime: Instant?) : GoogleApiResult<T>

  data class Failure(val error: GoogleApiError) : GoogleApiResult<Nothing>
}

internal inline fun <T, R> GoogleApiResult<T>.map(transform: (T) -> R): GoogleApiResult<R> =
    when (this) {
      is GoogleApiResult.Success -> GoogleApiResult.Success(transform(value), serverTime)
      is GoogleApiResult.Failure -> this
    }

internal sealed class GoogleApiBody(val contentType: ContentType) {
  abstract val sizeBytes: Long

  abstract fun toContent(): OutgoingContent

  class Bytes(contentType: ContentType, private val bytes: ByteArray) : GoogleApiBody(contentType) {
    override val sizeBytes: Long
      get() = bytes.size.toLong()

    override fun toContent(): OutgoingContent = ByteArrayContent(bytes, contentType)
  }

  class Text(contentType: ContentType, private val text: String) : GoogleApiBody(contentType) {
    override val sizeBytes: Long
      get() = text.encodeToByteArray().size.toLong()

    override fun toContent(): OutgoingContent = TextContent(text, contentType)
  }

  /** Drive `multipart/related` upload: a JSON metadata part followed by the media part. */
  class MultipartRelated(
      metadataJson: String,
      mediaType: ContentType,
      media: ByteArray,
      boundary: String = randomBoundary(),
  ) : GoogleApiBody(ContentType.parse("multipart/related; boundary=$boundary")) {
    private val payload: ByteArray =
        ("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadataJson\r\n" +
                "--$boundary\r\nContent-Type: $mediaType\r\n\r\n")
            .encodeToByteArray() + media + "\r\n--$boundary--\r\n".encodeToByteArray()

    override val sizeBytes: Long
      get() = payload.size.toLong()

    override fun toContent(): OutgoingContent = ByteArrayContent(payload, contentType)
  }
}

private fun randomBoundary(): String =
    "tallybook_" +
        Random.nextBytes(BOUNDARY_RANDOM_BYTES).joinToString("") {
          it.toUByte().toString(HEX_RADIX).padStart(HEX_PAD, '0')
        }

/** 15 s plus 1 s per full 64 KiB, capped at 180 s. */
internal fun timeoutFor(bytes: Long): Duration =
    (BASE_TIMEOUT_SECONDS + bytes.coerceAtLeast(0) / BYTES_PER_EXTRA_SECOND)
        .coerceAtMost(MAX_TIMEOUT_SECONDS)
        .seconds

/** One call: [path] and [query] only, since the origin is fixed by [GoogleApiTransport]. */
internal class GoogleApiRequest(
    val method: HttpMethod,
    val path: String,
    val maxResponseBytes: Long,
    val query: Map<String, String> = emptyMap(),
    val body: GoogleApiBody? = null,
)

/**
 * The only HTTP path to Google APIs. The origin is fixed, so a caller supplies a path and query,
 * never a URL, and the bearer token can reach no other host (the client must not follow redirects,
 * as [createGoogleHttpClient] guarantees).
 */
internal class GoogleApiTransport(private val client: HttpClient) : AutoCloseable {
  /**
   * Sends [request] with the bearer of [grant]. A response body above
   * [GoogleApiRequest.maxResponseBytes] is [GoogleApiError.InvalidResponse]; the timeout scales
   * with the larger of the request body and that cap.
   */
  suspend fun call(grant: DriveAccessGrant, request: GoogleApiRequest): GoogleApiResult<ByteArray> {
    require(isPathOnly(request.path)) {
      "Google API calls take a path, never a URL: ${request.path}"
    }
    val token = grant.accessToken
    if (token.isBlank()) return GoogleApiResult.Failure(GoogleApiError.Unauthorized)
    val timeout = timeoutFor(maxOf(request.body?.sizeBytes ?: 0L, request.maxResponseBytes))
    return try {
      client
          .prepareRequest {
            method = request.method
            url {
              protocol = URLProtocol.HTTPS
              host = GOOGLE_API_HOST
              encodedPath = request.path
              request.query.forEach { (name, value) -> parameters.append(name, value) }
            }
            bearerAuth(token)
            timeout {
              requestTimeoutMillis = timeout.inWholeMilliseconds
              socketTimeoutMillis = timeout.inWholeMilliseconds
            }
            request.body?.let { setBody(it.toContent()) }
          }
          .execute { response -> readResponse(response, request.maxResponseBytes) }
    } catch (_: HttpRequestTimeoutException) {
      GoogleApiResult.Failure(GoogleApiError.Network)
    } catch (_: IOException) {
      GoogleApiResult.Failure(GoogleApiError.Network)
    }
  }

  override fun close() {
    client.close()
  }

  private suspend fun readResponse(
      response: HttpResponse,
      maxResponseBytes: Long,
  ): GoogleApiResult<ByteArray> =
      if (response.status.isSuccess()) {
        val bytes = response.bodyAsChannel().readBuffer(maxResponseBytes + 1).readByteArray()
        if (bytes.size > maxResponseBytes) {
          GoogleApiResult.Failure(GoogleApiError.InvalidResponse)
        } else {
          GoogleApiResult.Success(bytes, response.headers[HttpHeaders.Date]?.let(::parseServerDate))
        }
      } else {
        val bytes = response.bodyAsChannel().readBuffer(ERROR_BODY_LIMIT_BYTES).readByteArray()
        GoogleApiResult.Failure(classify(response.status, errorReasons(bytes)))
      }
}

private fun isPathOnly(path: String): Boolean =
    path.startsWith("/") &&
        !path.startsWith("//") &&
        path.none { it == '?' || it == '#' || it == '\\' || it.isWhitespace() }

private val statusErrors =
    mapOf(
        HttpStatusCode.Unauthorized to GoogleApiError.Unauthorized,
        HttpStatusCode.NotFound to GoogleApiError.NotFound,
        HttpStatusCode.RequestTimeout to GoogleApiError.Transient,
        HttpStatusCode.Conflict to GoogleApiError.Conflict,
        HttpStatusCode.TooManyRequests to GoogleApiError.RateLimited,
    )

// Drive reports quota, storage and permission problems all as 403; only the reason tells them
// apart.
private val forbiddenReasonErrors =
    mapOf(
        "rateLimitExceeded" to GoogleApiError.RateLimited,
        "userRateLimitExceeded" to GoogleApiError.RateLimited,
        "sharingRateLimitExceeded" to GoogleApiError.RateLimited,
        "storageQuotaExceeded" to GoogleApiError.StorageFull,
        "dailyLimitExceeded" to GoogleApiError.Configuration,
        "accessNotConfigured" to GoogleApiError.Configuration,
        "keyInvalid" to GoogleApiError.Configuration,
        "ipRefererBlocked" to GoogleApiError.Configuration,
    )

private fun classify(status: HttpStatusCode, reasons: List<String>): GoogleApiError =
    statusErrors[status]
        ?: when {
          status == HttpStatusCode.Forbidden ->
              reasons.firstNotNullOfOrNull(forbiddenReasonErrors::get)
                  ?: GoogleApiError.PermissionDenied
          status.value in SERVER_ERROR_FIRST..SERVER_ERROR_LAST -> GoogleApiError.Transient
          else -> GoogleApiError.Configuration
        }

@Serializable private class ErrorEnvelope(val error: ErrorBody? = null)

@Serializable
private class ErrorBody(
    val errors: List<ErrorItem> = emptyList(),
    val details: List<ErrorItem> = emptyList(),
)

@Serializable private class ErrorItem(val reason: String? = null)

private fun errorReasons(body: ByteArray): List<String> =
    try {
      val error = errorJson.decodeFromString<ErrorEnvelope>(body.decodeToString()).error
      (error?.errors.orEmpty() + error?.details.orEmpty()).mapNotNull { it.reason }
    } catch (_: SerializationException) {
      emptyList()
    }

/** Parses the IMF-fixdate form Google sends, e.g. `Tue, 08 Dec 2026 10:00:00 GMT`. */
private fun parseServerDate(header: String): Instant? =
    httpDatePattern.matchEntire(header.trim())?.groups?.let(::toInstant)

private fun toInstant(groups: MatchGroupCollection): Instant? {
  val month = groups["month"]?.value?.let(monthNumbers::get) ?: return null
  return runCatching {
        LocalDateTime(
                year = groups.number("year"),
                month = month,
                day = groups.number("day"),
                hour = groups.number("hour"),
                minute = groups.number("minute"),
                second = groups.number("second"),
            )
            .toInstant(TimeZone.UTC)
      }
      .getOrNull()
}

private fun MatchGroupCollection.number(name: String): Int = checkNotNull(get(name)).value.toInt()
