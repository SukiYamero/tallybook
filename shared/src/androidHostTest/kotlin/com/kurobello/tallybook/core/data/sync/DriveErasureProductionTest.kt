package com.kurobello.tallybook.core.data.sync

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
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val SHA = "0000000000000000000000000000000000000000000000000000000000000000"
internal const val MONETA_ID = "monetaFile1"

/**
 * A Drive `appDataFolder` behind the production [DriveSyncRemote]: files are plain `appProperties`
 * maps, so a file without `tallybookKind` (Moneta's) exists here as it does on a real account.
 */
internal class ProductionDrive(private val pageSize: Int = 1000) {
  val files = linkedMapOf<String, Map<String, String>>()
  val requests = mutableListOf<String>()
  var failListing: () -> Boolean = { false }
  var deletes = 0
    private set

  val engine = MockEngine { request ->
    requests += "${request.method.value} ${request.url.encodedPath}"
    handle(request)
  }

  fun remote() = DriveSyncRemote(createGoogleHttpClient(engine), supportedFormatVersion = 1)

  fun addChange(id: String, dataset: String = "dataset-a") {
    files[id] = common("change", dataset)
  }

  fun addBase(id: String, dataset: String = "dataset-a", supersedes: List<String> = emptyList()) {
    files[id] =
        common("base", dataset) +
            mapOf("contentHash" to "content", "manifestSha256" to "manifest") +
            supersedes.mapIndexed { index, old -> "sup$index" to old }
  }

  fun addNewerFormat(id: String) {
    files[id] = common("change", "dataset-a") + mapOf("formatVersion" to "2")
  }

  fun addUnreadable(id: String) {
    files[id] = mapOf("tallybookKind" to "change", "formatVersion" to "1")
  }

  fun addMoneta(id: String) {
    files[id] = mapOf("monetaVersion" to "3")
  }

  private fun common(kind: String, dataset: String) =
      mapOf(
          "tallybookKind" to kind,
          "formatVersion" to "1",
          "datasetId" to dataset,
          "node" to "node-1",
          "sha256" to SHA,
      )

  private fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
    val path = request.url.encodedPath
    val id = path.removePrefix("/drive/v3/files/").takeIf { path.startsWith("/drive/v3/files/") }
    return when {
      path == "/oauth2/v3/userinfo" -> json("""{"sub":"${ERASE_OWNER.subject}"}""")
      id == null && request.method == HttpMethod.Get -> listPage(request)
      id != null && request.method == HttpMethod.Delete -> delete(id)
      id != null -> metadata(id)
      else -> respond("", HttpStatusCode.BadRequest)
    }
  }

  private fun MockRequestHandleScope.listPage(request: HttpRequestData): HttpResponseData {
    if (failListing()) return respond("{}", HttpStatusCode.Forbidden)
    val start = request.url.parameters["pageToken"]?.removePrefix("p")?.toInt() ?: 0
    val page = files.entries.toList().drop(start).take(pageSize)
    val next = (start + pageSize).takeIf { it < files.size }?.let { "p$it" }
    return json(
        buildJsonObject {
              put("files", JsonArray(page.map { describe(it.key, it.value) }))
              next?.let { put("nextPageToken", it) }
            }
            .toString()
    )
  }

  private fun MockRequestHandleScope.delete(id: String): HttpResponseData {
    deletes++
    return if (files.remove(id) == null) {
      respond("{}", HttpStatusCode.NotFound)
    } else {
      respond("", HttpStatusCode.NoContent)
    }
  }

  private fun MockRequestHandleScope.metadata(id: String): HttpResponseData =
      files[id]?.let { json(describe(id, it).toString()) } ?: respond("{}", HttpStatusCode.NotFound)

  private fun describe(id: String, properties: Map<String, String>): JsonObject = buildJsonObject {
    put("id", id)
    put("appProperties", JsonObject(properties.mapValues { JsonPrimitive(it.value) }))
  }

  private fun MockRequestHandleScope.json(body: String): HttpResponseData =
      respond(body, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
}

class DriveErasureProductionTest {

  @Test
  fun `every Tallybook file goes and a file without a kind is never touched`() = runTest {
    val drive = ProductionDrive()
    drive.addBase("b1", "dataset-a", supersedes = listOf("p1"))
    drive.addBase("p1", "dataset-a")
    drive.addBase("b2", "dataset-b")
    listOf("c1", "c2", "c3", "c4").forEach { drive.addChange(it, "dataset-a") }
    listOf("c5", "c6", "c7").forEach { drive.addChange(it, "dataset-b") }
    drive.addNewerFormat("n1")
    drive.addUnreadable("u1")
    drive.addMoneta(MONETA_ID)
    val rig = ErasureRig(drive.remote())

    val result = rig.erase()

    assertEquals(DriveErasureResult.Erased(deleted = 12), result)
    assertEquals(setOf(MONETA_ID), drive.files.keys)
    assertEquals(12, drive.deletes)
    assertTrue(drive.requests.none { it.endsWith("/$MONETA_ID") }, drive.requests.toString())
  }

  @Test
  fun `a listing over several pages is listed and deleted whole`() = runTest {
    val drive = ProductionDrive(pageSize = 2)
    repeat(5) { drive.addChange("c$it") }
    drive.addMoneta(MONETA_ID)

    val result = ErasureRig(drive.remote()).erase()

    assertEquals(DriveErasureResult.Erased(deleted = 5), result)
    assertEquals(setOf(MONETA_ID), drive.files.keys)
    assertTrue(drive.requests.count { it == "GET /drive/v3/files" } >= 3 + 1 + 1)
  }

  @Test
  fun `a failed first listing deletes nothing and is never empty`() = runTest {
    val drive = ProductionDrive(pageSize = 2)
    repeat(5) { drive.addChange("c$it") }
    drive.failListing = { true }

    val result = ErasureRig(drive.remote()).erase()

    assertEquals(DriveErasureResult.Incomplete(DriveErasureReason.PermissionDenied, 0, 0), result)
    assertEquals(0, drive.deletes)
    assertEquals(5, drive.files.size)
  }

  @Test
  fun `a failed verification listing is incomplete even after every delete`() = runTest {
    val drive = ProductionDrive(pageSize = 2)
    repeat(5) { drive.addChange("c$it") }
    drive.failListing = { drive.deletes > 0 }

    val result = ErasureRig(drive.remote()).erase()

    assertEquals(DriveErasureResult.Incomplete(DriveErasureReason.PermissionDenied, 5, 0), result)
    assertEquals(emptyMap(), drive.files)
  }
}
