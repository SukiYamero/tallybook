package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.data.sync.FetchOutcome
import com.kurobello.tallybook.core.data.sync.FetchResult
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncCodec
import com.kurobello.tallybook.core.data.sync.SyncDecodeResult
import com.kurobello.tallybook.core.data.sync.SyncExpectation
import com.kurobello.tallybook.core.data.sync.SyncFileFetcher
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.hidingErased
import com.kurobello.tallybook.core.data.sync.unsupportedMarkerCreate
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.ACCESS_CHECK_KIND
import com.kurobello.tallybook.core.model.sync.ChoiceReason
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.ListingDecision
import com.kurobello.tallybook.core.model.sync.ListingInput
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.analyze
import com.kurobello.tallybook.core.network.google.DriveFileDto
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import com.kurobello.tallybook.core.network.google.createRaw
import com.kurobello.tallybook.core.network.google.toSyncFile
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.ByteArrayContent
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private val OWN = checkNotNull(DatasetId.parse("own-dataset"))
private val SERVER_TIME = Instant.fromEpochMilliseconds(1_767_261_600_000)
private const val OWN_NODE = "aaaaaaaaaaaaaaaa"

private class Planted(val id: String, val properties: Map<String, String>, val bytes: ByteArray)

private class InMemoryRemote : SyncRemote {
  val files = mutableListOf<SyncFile>()
  val planted = mutableListOf<Planted>()
  val deleted = mutableListOf<String>()
  var serverTime: Instant? = SERVER_TIME
  var failDeleteOf: String? = null
  private var generated = 0

  override suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing> =
      GoogleApiResult.Success(Listing(files.toList(), serverTime), serverTime)

  override suspend fun generateIds(grant: DriveAccessGrant, count: Int) =
      GoogleApiResult.Success(List(count) { "poisonId${++generated}" }, null)

  override suspend fun create(
      grant: DriveAccessGrant,
      id: String,
      properties: SyncFileProperties,
      bytes: ByteArray,
  ): GoogleApiResult<SyncFile.Recognized> = error("the debug tool plants through the raw create")

  override suspend fun download(grant: DriveAccessGrant, id: String, maxBytes: Long) =
      planted.firstOrNull { it.id == id }?.bytes?.let { GoogleApiResult.Success(it, null) }
          ?: GoogleApiResult.Failure(GoogleApiError.NotFound)

  override suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> {
    deleted += id
    return if (id == failDeleteOf) GoogleApiResult.Failure(GoogleApiError.PermissionDenied)
    else GoogleApiResult.Success(Unit, null)
  }

  override suspend fun createEraseMarker(
      grant: DriveAccessGrant,
      id: String,
      data: EraseMarkerData,
  ): GoogleApiResult<SyncFile.EraseMarker> = unsupportedMarkerCreate()

  override suspend fun metadata(grant: DriveAccessGrant, id: String) = error("not used")

  /** What the production listing makes of a file with these `appProperties`. */
  fun describe(id: String, properties: Map<String, String>, bytes: ByteArray): SyncFile =
      checkNotNull(
          DriveFileDto(id = id, appProperties = properties, size = bytes.size.toString())
              .toSyncFile(supportedFormatVersion = 1)
      )
}

private class PoisonFixture {
  val remote = InMemoryRemote()
  val owner = Dataset.Google(OWN, TEST_GOOGLE_ACCOUNT.subject)
  val codec = SyncCodec()
  var rawResult: GoogleApiResult<Unit> = GoogleApiResult.Success(Unit, null)
  var token: GoogleAccessResult<DriveAccessGrant> =
      GoogleAccessResult.Success(DriveAccessGrant("token", GoogleScopes.driveAccess))

  val drive: OwnerDrive = OwnerDrive(owner, tokens(), remote, pause = {})

  val poison =
      PoisonFiles(
          drive = drive,
          codec = codec,
          rawCreate = { _, id, properties, bytes ->
            remote.planted += Planted(id, properties, bytes)
            remote.files += remote.describe(id, properties, bytes)
            rawResult
          },
          now = { SERVER_TIME },
      )

  private fun tokens(): VerifiedDriveTokens {
    val userInfo =
        createGoogleHttpClient(
            MockEngine {
              respond(
                  """{"sub":"${owner.subject}"}""",
                  HttpStatusCode.OK,
                  headersOf(HttpHeaders.ContentType, "application/json"),
              )
            }
        )
    val client =
        object : GoogleAccessClient {
          override val isAvailable: Boolean = true

          override suspend fun signIn(): GoogleAccessResult<GoogleAccount> = error("not used")

          override suspend fun authorizeDrive(
              account: GoogleAccount
          ): GoogleAccessResult<DriveAccessGrant> = error("not used")

          override suspend fun driveToken(account: GoogleAccount) = token

          override suspend fun invalidate(grant: DriveAccessGrant) = Unit

          override suspend fun signOut(): GoogleAccessResult<Unit> = error("not used")
        }
    return VerifiedDriveTokens(
        client,
        FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT)),
        GoogleApiTransport(userInfo),
    )
  }

  fun input(files: List<SyncFile>) =
      ListingInput(
          files = files,
          datasetId = OWN,
          applied = emptySet(),
          quarantined = emptyMap(),
          knownManifests = emptyMap(),
          lastKnownBases = emptySet(),
          stagedFileId = null,
          maxFormatVersion = 1,
      )
}

private fun recognized(
    id: String,
    kind: SyncFileKind = SyncFileKind.Change,
    dataset: DatasetId = OWN,
): SyncFile.Recognized =
    SyncFile.Recognized(
        fileId = id,
        kind = kind,
        datasetId = dataset,
        node = OWN_NODE,
        formatVersion = 1,
        sha256 = "0".repeat(64),
        contentHash = "1".repeat(64).takeIf { kind == SyncFileKind.Base },
        manifestSha256 = "2".repeat(64).takeIf { kind == SyncFileKind.Base },
        supersedes = emptyList(),
        size = 10,
        md5Checksum = null,
        sha256Checksum = null,
    )

internal class PoisonFilesTest {
  private val fixture = PoisonFixture()

  @Test
  fun theFutureStampedFileIsQuarantinedByTheProductionFetcherAndReleasedAfterFifteenMinutes() =
      runTest {
        assertEquals(PoisonUpload.Uploaded, fixture.poison.upload(PoisonKind.FutureStamp))

        val planted = fixture.remote.planted.single()
        assertEquals("change", planted.properties["tallybookKind"])
        assertEquals(OWN.value, planted.properties["datasetId"])
        val stamps = decode(planted).aggregates.map { it.stamp.epochMillis }
        assertTrue(stamps.single() > StampBound.limit(SERVER_TIME).toEpochMilliseconds())
        assertEquals((SERVER_TIME + 30.minutes).toEpochMilliseconds(), stamps.single())

        val file =
            fixture.remote.describe(planted.id, planted.properties, planted.bytes)
                as SyncFile.Recognized
        assertTrue(file.debugPoison)
        val fetcher = SyncFileFetcher(fixture.drive, fixture.codec)
        val held = fetcher.fetch(listOf(file), SERVER_TIME)
        val result =
            assertIs<FetchResult.Unreadable>(assertIs<FetchOutcome.Fetched>(held).results.single())
        assertEquals(QuarantineReason.FutureStamp, result.reason)
        assertEquals(stamps.single(), result.maxStampMillis)

        val later = fetcher.fetch(listOf(file), SERVER_TIME + 16.minutes)
        assertIs<FetchResult.Ok>(assertIs<FetchOutcome.Fetched>(later).results.single())
      }

  @Test
  fun theFutureStampedFileComesFromARandomForeignNode() = runTest {
    fixture.poison.upload(PoisonKind.FutureStamp)
    fixture.poison.upload(PoisonKind.FutureStamp)

    val nodes = fixture.remote.planted.map { it.properties.getValue("node") }
    assertEquals(2, nodes.toSet().size)
    assertTrue(nodes.all { it != OWN_NODE && Regex("[0-9a-f]{16}").matches(it) })
    assertEquals(nodes, fixture.remote.planted.map { decode(it).node })
  }

  @Test
  fun withoutGoogleTimeTheFutureStampedFileIsNotUploaded() = runTest {
    fixture.remote.serverTime = null

    assertEquals(
        PoisonUpload.Failed("no_server_time"),
        fixture.poison.upload(PoisonKind.FutureStamp),
    )
    assertTrue(fixture.remote.planted.isEmpty())
  }

  @Test
  fun theNewerFormatFileMakesTheAnalysisRequireAnUpdate() = runTest {
    assertEquals(PoisonUpload.Uploaded, fixture.poison.upload(PoisonKind.NewerFormat))

    val planted = fixture.remote.planted.single()
    assertEquals("2", planted.properties["formatVersion"])
    val listed = fixture.remote.describe(planted.id, planted.properties, planted.bytes)
    assertTrue(assertIs<SyncFile.Unrecognized>(listed).debugPoison)

    val decision = analyze(fixture.input(listOf(listed, recognized("good-chg"))))

    assertEquals(listOf(planted.id), assertIs<ListingDecision.UpdateRequired>(decision).fileIds)
  }

  @Test
  fun theUnreadableBaseLacksSha256AndMakesTheAnalysisRequireAChoice() = runTest {
    assertEquals(PoisonUpload.Uploaded, fixture.poison.upload(PoisonKind.UnreadableBase))

    val planted = fixture.remote.planted.single()
    val properties = planted.properties
    assertFalse("sha256" in properties)
    assertEquals("base", properties["tallybookKind"])
    assertEquals(OWN.value, properties["datasetId"])
    val listed = fixture.remote.files.single()
    assertEquals(
        SyncFile.Unreadable(
            planted.id,
            "missing:sha256",
            SyncFileKind.Base,
            debugPoison = true,
            datasetId = OWN,
        ),
        listed,
    )

    val decision = analyze(fixture.input(listOf(listed)))

    assertEquals(
        ChoiceReason.UnreadableBase,
        assertIs<ListingDecision.ChoiceRequired>(decision).reason,
    )
  }

  @Test
  fun aFailedRawCreateIsReportedWithItsCode() = runTest {
    fixture.rawResult = GoogleApiResult.Failure(GoogleApiError.StorageFull)

    val result = fixture.poison.upload(PoisonKind.UnreadableBase)

    assertEquals(PoisonUpload.Failed("drive_full"), result)
  }

  @Test
  fun withoutATokenNothingIsUploaded() = runTest {
    fixture.token = GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)

    assertEquals(
        PoisonUpload.Failed("consent_required"),
        fixture.poison.upload(PoisonKind.NewerFormat),
    )
    assertTrue(fixture.remote.planted.isEmpty())
  }

  @Test
  fun everyKindIsPlantedWithTheDebugMarkerAndNothingElseCarriesIt() = runTest {
    PoisonKind.entries.forEach { assertEquals(PoisonUpload.Uploaded, fixture.poison.upload(it)) }

    assertEquals(PoisonKind.entries.size, fixture.remote.planted.size)
    fixture.remote.planted.forEach { assertEquals("1", it.properties["tallybookDebugPoison"]) }
    assertTrue(fixture.remote.files.all { it.debugPoison })
    assertFalse(recognized("good-chg").debugPoison)
  }

  @Test
  fun theListingMappingKeepsTheMarkerOnEveryShapeOfFile() {
    fun listed(properties: Map<String, String>) =
        checkNotNull(
            DriveFileDto(id = "f", appProperties = properties)
                .toSyncFile(supportedFormatVersion = 1)
        )
    val change =
        mapOf(
            "tallybookKind" to "change",
            "formatVersion" to "1",
            "datasetId" to OWN.value,
            "node" to OWN_NODE,
            "sha256" to "0".repeat(64),
        )
    val marker = mapOf("tallybookDebugPoison" to "1")

    assertFalse(listed(change).debugPoison)
    assertTrue(assertIs<SyncFile.Recognized>(listed(change + marker)).debugPoison)
    val newer = change + marker + ("formatVersion" to "2")
    assertTrue(assertIs<SyncFile.Unrecognized>(listed(newer)).debugPoison)
    assertTrue(assertIs<SyncFile.Unreadable>(listed(change - "sha256" + marker)).debugPoison)
    assertFalse(listed(change + ("tallybookDebugPoison" to "0")).debugPoison)
  }

  @Test
  fun deletePoisonFilesRemovesOnlyTheMarkedFilesAndNeverAnotherInstallationsFile() = runTest {
    val planted =
        listOf(
            SyncFile.Unrecognized("planted-newer", "change", formatVersion = 2, debugPoison = true),
            SyncFile.Unreadable("planted-base", "missing:sha256", SyncFileKind.Base, true),
            recognized("planted-future").copy(debugPoison = true),
        )
    val foreign =
        listOf(
            SyncFile.Unrecognized("newer-app-file", "change", formatVersion = 2),
            SyncFile.Unrecognized("unknown-kind", "snapshot", formatVersion = null),
            SyncFile.Unreadable("bad-base", "missing:sha256", SyncFileKind.Base),
            SyncFile.Unreadable("bad-chg", "missing:sha256", SyncFileKind.Change),
            recognized("quarantined-future"),
            recognized("good-chg"),
            recognized("good-base", SyncFileKind.Base),
            recognized("other-dataset-chg", dataset = checkNotNull(DatasetId.parse("other-one"))),
            SyncFile.Unrecognized("check", ACCESS_CHECK_KIND, formatVersion = null),
        )
    fixture.remote.files += foreign + planted

    val result = fixture.poison.delete()

    assertEquals(DriveWipe.Deleted(3), result)
    assertEquals(planted.map { it.fileId }, fixture.remote.deleted)
  }

  @Test
  fun deletePoisonFilesWithNothingMarkedDeletesNothing() = runTest {
    fixture.remote.files +=
        listOf(
            recognized("good-chg"),
            recognized("good-base", SyncFileKind.Base),
            SyncFile.Unreadable("bad-base", "missing:sha256", SyncFileKind.Base),
        )

    assertEquals(DriveWipe.Deleted(0), fixture.poison.delete())
    assertTrue(fixture.remote.deleted.isEmpty())
  }

  @Test
  fun deletePoisonFilesStopsAtTheFirstFailureAndKeepsTheRest() = runTest {
    fixture.remote.files +=
        listOf("bad-1", "bad-2", "bad-3").map {
          SyncFile.Unreadable(it, "missing:sha256", SyncFileKind.Base, debugPoison = true)
        }
    fixture.remote.failDeleteOf = "bad-2"

    val result = fixture.poison.delete()

    assertEquals(DriveWipe.Failed("failed", 1), result)
    assertEquals(listOf("bad-1", "bad-2"), fixture.remote.deleted)
  }

  @Test
  fun everyPlantedFileIsRemovedByDeletePoisonFilesAndNothingElse() = runTest {
    PoisonKind.entries.forEach { fixture.poison.upload(it) }
    val unmarked = SyncFile.Unrecognized("newer-app-file", "change", formatVersion = 2)
    fixture.remote.files += listOf(recognized("good-chg"), unmarked)

    val result = fixture.poison.delete()

    assertEquals(DriveWipe.Deleted(PoisonKind.entries.size), result)
    assertEquals(fixture.remote.planted.map { it.id }.toSet(), fixture.remote.deleted.toSet())
    assertFalse("good-chg" in fixture.remote.deleted)
    assertFalse("newer-app-file" in fixture.remote.deleted)
  }

  @Test
  fun aPlantedEraseMarkerIsReadBackAsAValidMarkerNamingTheTypedDataset() = runTest {
    val named = "11111111-2222-3333-4444-555555555555"

    assertEquals(PoisonUpload.Uploaded, fixture.poison.plantEraseMarker("  $named "))

    val planted = fixture.remote.planted.single()
    assertEquals("{}", planted.bytes.decodeToString())
    assertEquals("1", planted.properties["tallybookDebugPoison"])
    val marker = assertIs<SyncFile.EraseMarker>(fixture.remote.files.single())
    assertEquals(setOf(checkNotNull(DatasetId.parse(named))), marker.datasetIds)
    assertEquals(SERVER_TIME, marker.erasedAt)
    assertTrue(marker.debugPoison)
    assertEquals(null, marker.device)
  }

  @Test
  fun aTextThatIsNotADatasetIdPlantsNothing() = runTest {
    listOf("", "   ", "Not An Id", "guest", "x".repeat(65)).forEach {
      assertEquals(PoisonUpload.Failed("invalid_dataset_id"), fixture.poison.plantEraseMarker(it))
    }

    assertTrue(fixture.remote.planted.isEmpty())
  }

  @Test
  fun theCorruptMarkerIsReadBackAsUnreadableAndNamesNothing() = runTest {
    assertEquals(PoisonUpload.Uploaded, fixture.poison.upload(PoisonKind.CorruptMarker))

    val planted = fixture.remote.planted.single()
    assertEquals("99", planted.properties["idCount"])
    assertEquals("erase-marker", planted.properties["tallybookKind"])
    val listed = assertIs<SyncFile.UnreadableMarker>(fixture.remote.files.single())
    assertEquals("invalid:idCount", listed.reason)
    assertTrue(listed.debugPoison)
    val hidden = Listing(fixture.remote.files, SERVER_TIME).hidingErased()
    assertTrue(hidden.erasure.erasedIds.isEmpty())
    assertEquals(1, hidden.erasure.unreadableMarkers.size)
  }

  @Test
  fun aPlantedMarkerHidesTheDatasetItNamesUntilItIsRemoved() = runTest {
    fixture.remote.files += recognized("own-chg")
    fixture.poison.plantEraseMarker(OWN.value)

    val hidden = Listing(fixture.remote.files, SERVER_TIME).hidingErased()
    assertTrue(hidden.files.isEmpty())
    assertEquals(listOf("own-chg"), hidden.erasure.strays.map { it.fileId })

    assertEquals(DriveWipe.Deleted(1), fixture.poison.delete())
    assertEquals(listOf(fixture.remote.planted.single().id), fixture.remote.deleted)
  }

  @Test
  fun createRawSendsExactlyTheGivenPropertiesAndNoSha256() = runTest {
    val requests = mutableListOf<Pair<HttpMethod, String>>()
    var body = ""
    val engine = MockEngine { request ->
      requests += request.method to request.url.encodedPath
      body = (request.body as ByteArrayContent).bytes().decodeToString()
      respond(
          """{"id":"abc"}""",
          HttpStatusCode.OK,
          headersOf(HttpHeaders.ContentType, "application/json"),
      )
    }
    val properties =
        mapOf(
            "tallybookKind" to "base",
            "format" to "tallybook.sync",
            "formatVersion" to "1",
            "datasetId" to OWN.value,
            "node" to OWN_NODE,
        )

    val result =
        GoogleApiTransport(createGoogleHttpClient(engine))
            .createRaw(
                DriveAccessGrant("token", GoogleScopes.driveAccess),
                "abc",
                properties,
                byteArrayOf(1, 2, 3),
            )

    assertIs<GoogleApiResult.Success<Unit>>(result)
    assertEquals(listOf(HttpMethod.Post to "/upload/drive/v3/files"), requests)
    val metadata =
        Json.parseToJsonElement(body.substringAfter("\r\n\r\n").substringBefore("\r\n--"))
            .jsonObject
    assertEquals(
        properties,
        metadata.getValue("appProperties").jsonObject.mapValues { it.value.jsonPrimitive.content },
    )
    assertEquals("abc", metadata.getValue("id").jsonPrimitive.content)
    assertFalse("sha256" in body.lowercase())
  }

  @Test
  fun createRawRejectsAnIdThatIsNotADriveId() = runTest {
    val transport =
        GoogleApiTransport(createGoogleHttpClient(MockEngine { error("no request must be sent") }))

    val failure = runCatching {
      transport.createRaw(
          DriveAccessGrant("token", GoogleScopes.driveAccess),
          "../x",
          emptyMap(),
          byteArrayOf(),
      )
    }

    assertIs<IllegalArgumentException>(failure.exceptionOrNull())
  }

  private fun decode(planted: Planted): SyncEnvelope {
    val sha256 = planted.properties.getValue("sha256")
    val expectation = SyncExpectation(fixture.owner.subject, OWN, sha256)
    return assertIs<SyncDecodeResult.Decoded>(fixture.codec.decode(planted.bytes, expectation))
        .envelope
  }
}
