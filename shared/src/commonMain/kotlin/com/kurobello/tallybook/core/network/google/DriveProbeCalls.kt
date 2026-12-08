package com.kurobello.tallybook.core.network.google

import io.ktor.client.HttpClient
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.readBuffer
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val GOOGLE_API_ORIGIN = "https://www.googleapis.com"
private const val BOUNDARY = "tallybook_drive_probe"
private const val MAX_RESPONSE_BYTES = 65_536L
private const val MILLIS_PER_SECOND = 1_000
private val httpDatePattern =
    Regex(
        "[A-Za-z]{3}, (?<day>\\d{2}) (?<month>[A-Za-z]{3}) (?<year>\\d{4}) " +
            "(?<hour>\\d{2}):(?<minute>\\d{2}):(?<second>\\d{2}) GMT"
    )
private val monthNumbers =
    listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        .withIndex()
        .associate { (index, name) -> name to index + 1 }

internal val probeJson = Json {
  ignoreUnknownKeys = true
  encodeDefaults = true
}

internal object DriveProbeProtocol {
  const val KIND_KEY = "tallybookKind"
  const val KIND_VALUE = "probe"
  const val CONTENT = "{\"tallybookProbe\":1,\"containsFinancialData\":false}"
  const val FILES_PATH = "/drive/v3/files"
  const val UPLOAD_PATH = "/upload/drive/v3/files"
  const val VALUE_QUERY = "appProperties has { key='$KIND_KEY' and value='$KIND_VALUE' }"
  const val KEY_QUERY = "appProperties has { key='$KIND_KEY' }"
  const val OR_QUERY =
      "appProperties has { key='$KIND_KEY' and value='$KIND_VALUE' } or " +
          "appProperties has { key='$KIND_KEY' and value='probe-other' }"

  fun createQuery(): Map<String, String> =
      mapOf(
          "uploadType" to "multipart",
          "fields" to "id,md5Checksum,sha256Checksum,size,appProperties",
      )

  fun listQuery(query: String?): Map<String, String> = buildMap {
    put("spaces", "appDataFolder")
    put("fields", "files(id)")
    put("pageSize", "100")
    if (query != null) put("q", query)
  }

  fun createBody(fileId: String): String {
    val metadata =
        probeJson.encodeToString(ProbeFileMetadata(fileId, "tallybook-drive-probe-$fileId.json"))
    return "--$BOUNDARY\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
        "--$BOUNDARY\r\nContent-Type: application/json\r\n\r\n$CONTENT\r\n--$BOUNDARY--\r\n"
  }
}

private val driveIdPattern = Regex("[A-Za-z0-9_-]{1,256}")

internal class DriveReply(val status: HttpStatusCode, val body: String, val date: String?)

/** Sends the probe's requests and keeps the `Date` header of every reply for the clock check. */
internal class DriveCalls(private val client: HttpClient, private val clock: Clock) {
  private val dates = mutableListOf<DateObservation>()

  suspend fun call(
      method: HttpMethod,
      path: String,
      token: String,
      query: Map<String, String> = emptyMap(),
      body: String? = null,
  ): DriveReply {
    val reply =
        client
            .prepareRequest {
              this.method = method
              url("$GOOGLE_API_ORIGIN$path")
              query.forEach { (key, value) -> parameter(key, value) }
              bearerAuth(token)
              if (body != null) {
                contentType(ContentType.parse("multipart/related; boundary=$BOUNDARY"))
                setBody(body)
              }
            }
            .execute { response ->
              val bytes =
                  response.bodyAsChannel().readBuffer(MAX_RESPONSE_BYTES + 1).readByteArray()
              if (bytes.size > MAX_RESPONSE_BYTES) throw ProbeAbort("response too large")
              DriveReply(
                  response.status,
                  bytes.decodeToString(),
                  response.headers[HttpHeaders.Date],
              )
            }
    dates += DateObservation(reply.date, clock.now())
    return reply
  }

  suspend fun createFile(token: String, fileId: String): DriveReply =
      call(
          HttpMethod.Post,
          DriveProbeProtocol.UPLOAD_PATH,
          token,
          DriveProbeProtocol.createQuery(),
          DriveProbeProtocol.createBody(fileId),
      )

  suspend fun generateId(token: String): String {
    val reply =
        call(
            HttpMethod.Get,
            "${DriveProbeProtocol.FILES_PATH}/generateIds",
            token,
            mapOf("space" to "appDataFolder", "count" to "1", "type" to "files"),
        )
    if (reply.status != HttpStatusCode.OK) {
      throw ProbeAbort("generateIds http=${reply.status.value}")
    }
    val generated = probeJson.decodeFromString<ProbeGeneratedIds>(reply.body)
    val id = generated.ids.singleOrNull()
    if (generated.space != "appDataFolder" || id == null || !driveIdPattern.matches(id)) {
      throw ProbeAbort("generateIds invalid response")
    }
    return id
  }

  suspend fun listObservation(
      token: String,
      query: String,
      fileId: String,
  ): ListObservation {
    val reply =
        call(
            HttpMethod.Get,
            DriveProbeProtocol.FILES_PATH,
            token,
            DriveProbeProtocol.listQuery(query),
        )
    if (reply.status != HttpStatusCode.OK) return ListObservation(reply.status, false, 0)
    val files = probeJson.decodeFromString<ProbeFileList>(reply.body).files
    return ListObservation(reply.status, files.any { it.id == fileId }, files.size)
  }

  suspend fun deleteFile(token: String, id: String): Boolean {
    val status = call(HttpMethod.Delete, "${DriveProbeProtocol.FILES_PATH}/$id", token).status
    return status == HttpStatusCode.NoContent || status == HttpStatusCode.NotFound
  }

  fun dateResult(): DriveProbeResult {
    val parsed = dates.mapNotNull { it.skewMillis() }
    val skewSeconds = parsed.firstOrNull()?.div(MILLIS_PER_SECOND)
    val verdict =
        when {
          dates.isEmpty() -> DriveProbeVerdict.Inconclusive
          parsed.size == dates.size -> DriveProbeVerdict.Confirmed
          else -> DriveProbeVerdict.NotConfirmed
        }
    return DriveProbeResult(
        DriveProbeBehavior.DateHeader,
        verdict,
        "repliesWithDate=${parsed.size}/${dates.size} deviceMinusServerSeconds=${skewSeconds ?: "n/a"}",
    )
  }
}

internal class ProbeAbort(val reason: String) : Exception(reason)

private class DateObservation(val header: String?, val deviceNow: Instant) {
  fun skewMillis(): Long? =
      header?.let(::parseHttpDate)?.let { (deviceNow - it).inWholeMilliseconds }
}

/** Parses the IMF-fixdate form Google sends, e.g. `Tue, 08 Dec 2026 10:00:00 GMT`. */
private fun parseHttpDate(header: String): Instant? =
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

@Serializable internal class ProbeGeneratedIds(val ids: List<String>, val space: String)

@Serializable
internal class ProbeCreatedFile(
    val id: String,
    val md5Checksum: String? = null,
    val sha256Checksum: String? = null,
    val size: String? = null,
    val appProperties: Map<String, String>? = null,
)

@Serializable internal class ProbeFileList(val files: List<ProbeListedFile> = emptyList())

@Serializable internal class ProbeListedFile(val id: String)

@Serializable
private class ProbeFileMetadata(
    val id: String,
    val name: String,
    val parents: List<String> = listOf("appDataFolder"),
    val appProperties: Map<String, String> =
        mapOf(DriveProbeProtocol.KIND_KEY to DriveProbeProtocol.KIND_VALUE),
)
