package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.AppPreferencesRepository
import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.AppPreferences
import com.kurobello.tallybook.core.model.AppPreferencesState
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.ProblemReport
import com.kurobello.tallybook.core.model.ThemeMode
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCountKey
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import com.kurobello.tallybook.core.reporting.ErrorReportSink
import com.kurobello.tallybook.core.reporting.ErrorReporting
import com.kurobello.tallybook.core.reporting.ReportedFailure
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

private val OWN = checkNotNull(DatasetId.parse("own-dataset"))
private val ERASED = checkNotNull(DatasetId.parse("erased-dataset"))
private val SERVER_TIME = Instant.fromEpochMilliseconds(1_767_261_600_000)

private fun recognized(id: String, dataset: DatasetId) =
    SyncFile.Recognized(
        fileId = id,
        kind = SyncFileKind.Change,
        datasetId = dataset,
        node = "node",
        formatVersion = 1,
        sha256 = "0".repeat(64),
        contentHash = null,
        manifestSha256 = null,
        supersedes = emptyList(),
        size = 1,
        md5Checksum = null,
        sha256Checksum = null,
    )

private class ListedRemote : SyncRemote {
  var files = emptyList<SyncFile>()
  var error: GoogleApiError? = null

  override suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing> =
      error?.let { GoogleApiResult.Failure(it) }
          ?: GoogleApiResult.Success(Listing(files, SERVER_TIME), SERVER_TIME)

  override suspend fun generateIds(grant: DriveAccessGrant, count: Int) = error("not used")

  override suspend fun create(
      grant: DriveAccessGrant,
      id: String,
      properties: SyncFileProperties,
      bytes: ByteArray,
  ) = error("not used")

  override suspend fun createEraseMarker(
      grant: DriveAccessGrant,
      id: String,
      data: EraseMarkerData,
  ): GoogleApiResult<SyncFile.EraseMarker> = unsupportedMarkerCreate()

  override suspend fun metadata(grant: DriveAccessGrant, id: String) = error("not used")

  override suspend fun download(grant: DriveAccessGrant, id: String, maxBytes: Long) =
      error("not used")

  override suspend fun delete(grant: DriveAccessGrant, id: String) = error("not used")
}

private class ListingTelemetry : SyncTelemetry {
  val events = mutableListOf<SyncReport>()

  override fun event(report: SyncReport) {
    events += report
  }

  override fun breadcrumb(crumb: SyncBreadcrumb) = Unit
}

@OptIn(ExperimentalCoroutinesApi::class)
internal class OwnerDriveListingTest {
  private val owner = Dataset.Google(OWN, TEST_GOOGLE_ACCOUNT.subject)
  private val remote = ListedRemote()
  private var token: GoogleAccessResult<DriveAccessGrant> =
      GoogleAccessResult.Success(DriveAccessGrant("token", GoogleScopes.driveAccess))

  private fun drive(
      telemetry: SyncTelemetry = SyncTelemetry.None,
      gate: EraseMarkerReportGate = EraseMarkerReportGate(),
  ): OwnerDrive {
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
    val tokens =
        VerifiedDriveTokens(
            client,
            FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT)),
            GoogleApiTransport(userInfo),
        )
    return OwnerDrive(
        owner,
        tokens,
        remote,
        pause = {},
        telemetry = telemetry,
        markerReports = gate,
    )
  }

  private fun DriveCall<Listing>.value(): Listing =
      assertIs<GoogleApiResult.Success<Listing>>(
              assertIs<DriveCall.Completed<Listing>>(this).result
          )
          .value

  private fun markedListing() =
      listOf(
          SyncFile.EraseMarker("m1", setOf(ERASED), Instant.fromEpochMilliseconds(5), "Tablet"),
          recognized("erased-chg", ERASED),
          recognized("own-chg", OWN),
      )

  @Test
  fun listingHidesMarkersAndTheFilesOfTheDatasetsTheyNameButRawListsEverything() = runTest {
    remote.files = markedListing()

    val hidden = drive().listing().value()
    val raw = drive().listingRaw().value()

    assertEquals(listOf("own-chg"), hidden.files.map { it.fileId })
    assertEquals(listOf("erased-chg"), hidden.erasure.strays.map { it.fileId })
    assertEquals("Tablet", hidden.erasure.deviceFor(ERASED))
    assertEquals(3, raw.files.size)
    assertEquals(ErasureView.Empty, raw.erasure)
  }

  @Test
  fun aFailedListingAndAMissingTokenPassThroughUntouched() = runTest {
    remote.error = GoogleApiError.Network
    val failed = assertIs<DriveCall.Completed<Listing>>(drive().listing())
    assertEquals(GoogleApiResult.Failure(GoogleApiError.Network), failed.result)

    remote.error = null
    token = GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)
    assertIs<DriveCall.NoToken>(drive().listing())
  }

  @Test
  fun aCorruptMarkerIsReportedWithOnlyTheReasonAndACountAndHidesNothing() = runTest {
    val telemetry = ListingTelemetry()
    remote.files =
        listOf(
            SyncFile.UnreadableMarker("bad-1", "invalid:idCount"),
            SyncFile.UnreadableMarker("bad-2", "invalid:ids"),
            recognized("erased-chg", ERASED),
        )

    val listing = drive(telemetry).listing().value()

    assertEquals(listOf("erased-chg"), listing.files.map { it.fileId })
    val report = telemetry.events.single()
    assertEquals(SyncEventKey.ERASE_MARKER_UNREADABLE, report.key)
    assertEquals(SyncReasonCode.MARKER_INVALID, report.reason)
    assertEquals(mapOf(SyncCountKey.MARKERS to 2), report.counts)
    assertEquals(
        mapOf("reason" to "marker_invalid", "count.markers" to "2"),
        report.tags(),
    )
    assertFalse("bad-1" in report.toString() + report.tags())
  }

  @Test
  fun aCorruptMarkerIsReportedOncePerProcessAcrossListingsAndSessionReopens() = runTest {
    val telemetry = ListingTelemetry()
    val process = EraseMarkerReportGate()
    remote.files = listOf(SyncFile.UnreadableMarker("bad-1", "invalid:idCount"))

    val firstSession = drive(telemetry, process)
    repeat(7) { firstSession.listing().value() }
    val reopened = drive(telemetry, process)
    repeat(3) { reopened.listing().value() }

    assertEquals(1, telemetry.events.size)
  }

  @Test
  fun aFreshProcessReportsTheCorruptMarkerAgain() = runTest {
    val telemetry = ListingTelemetry()
    remote.files = listOf(SyncFile.UnreadableMarker("bad-1", "invalid:idCount"))

    repeat(2) { drive(telemetry, EraseMarkerReportGate()).listing().value() }

    assertEquals(2, telemetry.events.size)
  }

  @Test
  fun readableListingsDoNotSpendTheOncePerProcessReport() = runTest {
    val telemetry = ListingTelemetry()
    val process = EraseMarkerReportGate()
    val session = drive(telemetry, process)

    remote.files = listOf(recognized("erased-chg", ERASED))
    session.listing().value()
    remote.files = listOf(SyncFile.UnreadableMarker("bad-1", "invalid:idCount"))
    session.listing().value()

    assertEquals(1, telemetry.events.size)
  }

  @Test
  fun nothingIsReportedForReadableMarkersOrNoMarkers() = runTest {
    val telemetry = ListingTelemetry()
    remote.files = markedListing()
    drive(telemetry).listing().value()
    remote.files = listOf(recognized("own-chg", OWN))
    drive(telemetry).listing().value()

    assertTrue(telemetry.events.isEmpty())
  }

  @Test
  fun theRawListingNeverReportsACorruptMarker() = runTest {
    val telemetry = ListingTelemetry()
    remote.files = listOf(SyncFile.UnreadableMarker("bad-1", "invalid:idCount"))

    drive(telemetry).listingRaw().value()

    assertTrue(telemetry.events.isEmpty())
  }

  @Test
  fun theReporterSendsACorruptMarkerOncePerProcessAcrossListings() = runTest {
    val sink = EventSink()
    val reporting =
        ErrorReporting(
            sink,
            ReadyPreferences,
            CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
        )
    remote.files = listOf(SyncFile.UnreadableMarker("bad-1", "invalid:idCount"))

    drive(reporting).listing().value()
    drive(reporting).listing().value()

    assertEquals(
        listOf(
            "sync.erase.markerUnreadable" to
                mapOf("reason" to "marker_invalid", "count.markers" to "1")
        ),
        sink.events,
    )
  }

  private class EventSink : ErrorReportSink {
    val events = mutableListOf<Pair<String, Map<String, String>>>()
    override val canSendFeedback = false

    override suspend fun setEnabled(enabled: Boolean) = Unit

    override fun breadcrumb(message: String) = Unit

    override fun capture(failure: ReportedFailure) = Unit

    override fun captureEvent(key: String, tags: Map<String, String>) {
      events += key to tags
    }

    override suspend fun sendFeedback(feedback: ProblemReport, includeContext: Boolean) = false
  }

  private object ReadyPreferences : AppPreferencesRepository {
    override val preferences: Flow<DataOutcome<AppPreferencesState>> =
        MutableStateFlow(DataOutcome.Success(AppPreferencesState.Ready(AppPreferences())))

    override suspend fun setThemeMode(themeMode: ThemeMode) = DataOutcome.Success(Unit)

    override suspend fun setAppLocale(appLocale: AppLocale?) = DataOutcome.Success(Unit)

    override suspend fun setErrorReportsEnabled(enabled: Boolean) = DataOutcome.Success(Unit)
  }
}
