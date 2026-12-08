package com.kurobello.tallybook.core.network.google

import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import okio.ByteString.Companion.encodeUtf8

private const val PROBE_BYTES = "{\"tallybookProbe\":1,\"containsFinancialData\":false}"
private const val SERVER_DATE = "Tue, 08 Dec 2026 10:00:00 GMT"
private const val FILE_ID = "generated-probe-id"
private const val FIRST_TOKEN = "first-secret-token"
private const val SECOND_TOKEN = "second-secret-token"

internal class DriveContractProbeTest {
  private val account = GoogleAccount("subject-A", "a@example.com", "A")

  private fun verdicts(report: DriveProbeReport): Map<DriveProbeBehavior, DriveProbeVerdict> =
      report.results.associate { it.behavior to it.verdict }

  @Test
  fun healthyDriveConfirmsEveryBehaviorAndCleansUp() = runTest {
    val drive = FakeDrive()
    val access = FakeAccess()
    val logs = mutableListOf<String>()

    val report = runProbe(drive, access, logs)

    assertEquals(
        DriveProbeBehavior.entries.associateWith { DriveProbeVerdict.Confirmed },
        verdicts(report),
    )
    assertEquals(0, report.leftoverFiles)
    assertEquals(listOf(FILE_ID), drive.deleted)
    assertEquals(1, access.clearedTokens.size)
    assertEquals(
        listOf(
            "GET /drive/v3/files",
            "GET /drive/v3/files/generateIds",
            "POST /upload/drive/v3/files",
            "GET /drive/v3/files",
            "POST /upload/drive/v3/files",
            "GET /drive/v3/files",
            "GET /drive/v3/files",
            "GET /drive/v3/files",
            "DELETE /drive/v3/files/$FILE_ID",
            "GET /drive/v3/files",
            "GET /drive/v3/files",
        ),
        drive.requests.map { "${it.method.value} ${it.url.encodedPath}" },
    )
  }

  @Test
  fun createRequestUsesTheAppDataFolderContract() = runTest {
    val drive = FakeDrive()

    runProbe(drive, FakeAccess())

    val generate = drive.requests.first { it.url.encodedPath.endsWith("generateIds") }
    assertEquals("appDataFolder", generate.url.parameters["space"])
    val create = drive.requests.first { it.method == HttpMethod.Post }
    assertEquals("multipart", create.url.parameters["uploadType"])
    assertEquals(
        "id,md5Checksum,sha256Checksum,size,appProperties",
        create.url.parameters["fields"],
    )
    val body = assertIs<TextContent>(create.body).text
    assertTrue(body.contains("\"id\":\"$FILE_ID\""))
    assertTrue(body.contains("\"parents\":[\"appDataFolder\"]"))
    assertTrue(body.contains("\"tallybookKind\":\"probe\""))
    assertTrue(body.contains(PROBE_BYTES))
    val lists =
        drive.requests.filter { it.method == HttpMethod.Get && it.url.parameters["q"] != null }
    assertTrue(lists.all { it.url.parameters["spaces"] == "appDataFolder" })
    assertEquals(
        listOf(
            "appProperties has { key='tallybookKind' and value='probe' }",
            "appProperties has { key='tallybookKind' and value='probe' }",
            "appProperties has { key='tallybookKind' and value='probe' }",
            "appProperties has { key='tallybookKind' }",
            "appProperties has { key='tallybookKind' and value='probe' } or " +
                "appProperties has { key='tallybookKind' and value='probe-other' }",
        ),
        lists.map { it.url.parameters["q"] },
    )
  }

  @Test
  fun staleAndRenewedTokensAreUsedForTheTokenBehavior() = runTest {
    val drive = FakeDrive()

    runProbe(drive, FakeAccess())

    val bearers = drive.requests.map { it.headers[HttpHeaders.Authorization] }
    assertTrue(bearers.dropLast(2).all { it == "Bearer $FIRST_TOKEN" })
    assertEquals(listOf("Bearer $FIRST_TOKEN", "Bearer $SECOND_TOKEN"), bearers.takeLast(2))
  }

  @Test
  fun resultsAndLogsNeverCarryTokensIdsOrEmails() = runTest {
    val logs = mutableListOf<String>()

    val report = runProbe(FakeDrive(), FakeAccess(), logs)

    val shown = report.results.map { it.observation } + logs
    val secrets = listOf(FIRST_TOKEN, SECOND_TOKEN, FILE_ID, account.email, account.subject)
    assertTrue(shown.none { line -> secrets.any(line::contains) }, shown.toString())
    assertEquals(DriveProbeBehavior.entries.size + 1, logs.size)
    DriveProbeBehavior.entries.forEachIndexed { index, behavior ->
      assertTrue(logs[index].startsWith(behavior.name))
    }
    assertEquals("Cleanup leftoverFiles=0", logs.last())
  }

  @Test
  fun observationsRecordTheObservedFacts() = runTest {
    val report = runProbe(FakeDrive(), FakeAccess())

    val observed = report.results.associate { it.behavior to it.observation }
    assertEquals(
        "status=200 md5=match sha256=match size=match appProperties=echoed",
        observed[DriveProbeBehavior.CreateChecksums],
    )
    assertEquals("status=409 probeFilesListed=1", observed[DriveProbeBehavior.DuplicateId])
    assertEquals(
        "valueRightAfterCreate=found valueAfterDuplicate=found keyOnly=found orOfTwo=found",
        observed[DriveProbeBehavior.ListByAppProperties],
    )
    assertEquals(
        "clearToken=ok requestWithClearedToken=200 reauthorize=ok tokenChanged=true " +
            "requestWithNewToken=200",
        observed[DriveProbeBehavior.ClearToken],
    )
    assertEquals(
        "repliesWithDate=11/11 deviceMinusServerSeconds=3",
        observed[DriveProbeBehavior.DateHeader],
    )
  }

  @Test
  fun missingChecksumsAreNotConfirmed() = runTest {
    val drive = FakeDrive().apply { checksums = false }

    val report = runProbe(drive, FakeAccess())

    assertEquals(
        DriveProbeVerdict.NotConfirmed,
        verdicts(report)[DriveProbeBehavior.CreateChecksums],
    )
    assertTrue(
        report.results
            .first { it.behavior == DriveProbeBehavior.CreateChecksums }
            .observation
            .contains("md5=absent sha256=absent size=absent")
    )
  }

  @Test
  fun aWrongDigestIsNotConfirmed() = runTest {
    val drive = FakeDrive().apply { md5 = "0".repeat(32) }

    val report = runProbe(drive, FakeAccess())

    assertEquals(
        DriveProbeVerdict.NotConfirmed,
        verdicts(report)[DriveProbeBehavior.CreateChecksums],
    )
  }

  @Test
  fun aSecondCreateThatSucceedsIsNotConfirmedAsConflict() = runTest {
    val drive = FakeDrive().apply { duplicateStatus = HttpStatusCode.OK }

    val report = runProbe(drive, FakeAccess())

    assertEquals(DriveProbeVerdict.NotConfirmed, verdicts(report)[DriveProbeBehavior.DuplicateId])
  }

  @Test
  fun rejectedKeyOnlyFormIsRecordedWithoutFailingTheValueForm() = runTest {
    val drive = FakeDrive().apply { keyOnlyStatus = HttpStatusCode.BadRequest }

    val report = runProbe(drive, FakeAccess())

    val listing = report.results.first { it.behavior == DriveProbeBehavior.ListByAppProperties }
    assertEquals(DriveProbeVerdict.Confirmed, listing.verdict)
    assertTrue(listing.observation.contains("keyOnly=http400"))
  }

  @Test
  fun listingLagRightAfterCreateIsReportedButStillConfirmedOnceSettled() = runTest {
    val drive = FakeDrive().apply { hiddenFromFirstListing = true }

    val report = runProbe(drive, FakeAccess())

    val listing = report.results.first { it.behavior == DriveProbeBehavior.ListByAppProperties }
    assertEquals(DriveProbeVerdict.Confirmed, listing.verdict)
    assertTrue(listing.observation.startsWith("valueRightAfterCreate=missing"))
  }

  @Test
  fun failedCreateStillDeletesTheGeneratedFileAndRunsTheTokenCheck() = runTest {
    val drive = FakeDrive().apply { createStatus = HttpStatusCode.Forbidden }

    val report = runProbe(drive, FakeAccess())

    val byBehavior = verdicts(report)
    assertEquals(DriveProbeVerdict.Inconclusive, byBehavior[DriveProbeBehavior.CreateChecksums])
    assertEquals(DriveProbeVerdict.Inconclusive, byBehavior[DriveProbeBehavior.DuplicateId])
    assertEquals(DriveProbeVerdict.Inconclusive, byBehavior[DriveProbeBehavior.ListByAppProperties])
    assertEquals(DriveProbeVerdict.Confirmed, byBehavior[DriveProbeBehavior.ClearToken])
    assertEquals(listOf(FILE_ID), drive.deleted)
  }

  @Test
  fun leftoverFilesFromAnEarlierRunAreDeletedFirst() = runTest {
    val drive = FakeDrive().apply { leftovers = listOf("old-1", "old-2") }

    val report = runProbe(drive, FakeAccess())

    assertEquals(listOf("old-1", "old-2", FILE_ID), drive.deleted)
    assertEquals(0, report.leftoverFiles)
    assertEquals(
        "GET /drive/v3/files/generateIds",
        drive.requests[3].let { "${it.method.value} ${it.url.encodedPath}" },
    )
  }

  @Test
  fun undeletableFilesAreCounted() = runTest {
    val drive = FakeDrive().apply { deleteStatus = HttpStatusCode.InternalServerError }

    val report = runProbe(drive, FakeAccess())

    assertEquals(1, report.leftoverFiles)
  }

  @Test
  fun missingDateHeaderIsNotConfirmed() = runTest {
    val drive = FakeDrive().apply { date = null }

    val report = runProbe(drive, FakeAccess())

    val result = report.results.first { it.behavior == DriveProbeBehavior.DateHeader }
    assertEquals(DriveProbeVerdict.NotConfirmed, result.verdict)
    assertTrue(result.observation.startsWith("repliesWithDate=0/"))
  }

  @Test
  fun clearedTokenThatCannotBeRenewedIsNotConfirmed() = runTest {
    val access = FakeAccess().apply { renewal = GoogleAccessError.Cancelled }

    val report = runProbe(FakeDrive(), access)

    val result = report.results.first { it.behavior == DriveProbeBehavior.ClearToken }
    assertEquals(DriveProbeVerdict.NotConfirmed, result.verdict)
    assertTrue(result.observation.endsWith("reauthorize=Cancelled"))
  }

  @Test
  fun authorizationFailureSendsNoRequests() = runTest {
    val drive = FakeDrive()
    val access = FakeAccess().apply { firstAuthorization = GoogleAccessError.Cancelled }

    val result = probe(drive, access).run(account)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.Cancelled), result)
    assertTrue(drive.requests.isEmpty())
  }

  @Test
  fun grantWithoutDriveScopeSendsNoRequests() = runTest {
    val drive = FakeDrive()
    val access = FakeAccess().apply { scopes = setOf(GoogleScopes.OPEN_ID) }

    val result = probe(drive, access).run(account)

    assertEquals(GoogleAccessResult.Failure(GoogleAccessError.PermissionDenied), result)
    assertTrue(drive.requests.isEmpty())
  }

  private suspend fun runProbe(
      drive: FakeDrive,
      access: FakeAccess,
      logs: MutableList<String> = mutableListOf(),
  ): DriveProbeReport {
    val result = probe(drive, access, logs).run(account)
    return assertIs<GoogleAccessResult.Success<DriveProbeReport>>(result).value
  }

  private fun probe(
      drive: FakeDrive,
      access: FakeAccess,
      logs: MutableList<String> = mutableListOf(),
  ) =
      DriveContractProbe(
          client = createGoogleHttpClient(MockEngine { request -> drive.handle(request, this) }),
          access = access,
          clock =
              object : Clock {
                override fun now(): Instant = Instant.parse("2026-12-08T10:00:03Z")
              },
          log = DriveProbeLog { logs += it },
      )
}

private class FakeAccess : GoogleAccessClient {
  var firstAuthorization: GoogleAccessError? = null
  var renewal: GoogleAccessError? = null
  var scopes: Set<String> = GoogleScopes.driveAccess
  val clearedTokens = mutableListOf<String>()
  private var authorizations = 0

  override val isAvailable: Boolean = true

  override suspend fun signIn(): GoogleAccessResult<GoogleAccount> =
      GoogleAccessResult.Failure(GoogleAccessError.Unavailable)

  override suspend fun authorizeDrive(
      account: GoogleAccount
  ): GoogleAccessResult<DriveAccessGrant> {
    authorizations++
    val failure = if (authorizations == 1) firstAuthorization else renewal
    if (failure != null) return GoogleAccessResult.Failure(failure)
    val token = if (authorizations == 1) FIRST_TOKEN else SECOND_TOKEN
    return GoogleAccessResult.Success(DriveAccessGrant(token, scopes))
  }

  override suspend fun signOut(): GoogleAccessResult<Unit> = GoogleAccessResult.Success(Unit)

  override suspend fun clearToken(grant: DriveAccessGrant): GoogleAccessResult<Unit> {
    clearedTokens += grant.accessToken
    return GoogleAccessResult.Success(Unit)
  }
}

private class FakeDrive {
  var checksums = true
  var md5 = PROBE_BYTES.encodeUtf8().md5().hex()
  var date: String? = SERVER_DATE
  var createStatus = HttpStatusCode.OK
  var duplicateStatus = HttpStatusCode.Conflict
  var keyOnlyStatus = HttpStatusCode.OK
  var deleteStatus = HttpStatusCode.NoContent
  var hiddenFromFirstListing = false
  var leftovers: List<String> = emptyList()
  val requests = mutableListOf<HttpRequestData>()
  val deleted = mutableListOf<String>()
  private var created = false
  private var listingsAfterCreate = 0

  fun handle(request: HttpRequestData, scope: MockRequestHandleScope): HttpResponseData {
    requests += request
    val path = request.url.encodedPath
    val query = request.url.parameters["q"]
    val (status, body) =
        when {
          request.method == HttpMethod.Post -> create()
          request.method == HttpMethod.Delete -> delete(path.substringAfterLast('/'))
          path.endsWith("generateIds") ->
              HttpStatusCode.OK to """{"ids":["$FILE_ID"],"space":"appDataFolder"}"""
          query == null -> HttpStatusCode.OK to """{"files":[]}"""
          query.contains(" or ") -> HttpStatusCode.OK to listing(visible = created)
          query.endsWith("'tallybookKind' }") -> keyOnlyStatus to listing(visible = created)
          else -> HttpStatusCode.OK to valueListing()
        }
    val serverDate = date
    val headers =
        if (serverDate == null) headersOf(HttpHeaders.ContentType, "application/json")
        else
            headersOf(
                HttpHeaders.ContentType to listOf("application/json"),
                HttpHeaders.Date to listOf(serverDate),
            )
    return scope.respond(body, status, headers)
  }

  private fun create(): Pair<HttpStatusCode, String> {
    if (created) return duplicateStatus to "{}"
    if (createStatus != HttpStatusCode.OK) return createStatus to "{}"
    created = true
    val bytes = PROBE_BYTES.encodeUtf8()
    val checksumFields =
        if (checksums) {
          ",\"md5Checksum\":\"$md5\",\"sha256Checksum\":\"${bytes.sha256().hex()}\"," +
              "\"size\":\"${bytes.size}\""
        } else {
          ""
        }
    return HttpStatusCode.OK to
        """{"id":"$FILE_ID"$checksumFields,"appProperties":{"tallybookKind":"probe"}}"""
  }

  private fun delete(id: String): Pair<HttpStatusCode, String> {
    if (deleteStatus == HttpStatusCode.NoContent) deleted += id
    return deleteStatus to ""
  }

  private fun valueListing(): String {
    if (!created) return listing(extra = leftovers)
    listingsAfterCreate++
    return listing(visible = !(hiddenFromFirstListing && listingsAfterCreate == 1))
  }

  private fun listing(visible: Boolean = false, extra: List<String> = emptyList()): String {
    val ids = extra + if (visible) listOf(FILE_ID) else emptyList()
    return """{"files":[${ids.joinToString(",") { """{"id":"$it"}""" }}]}"""
  }
}
