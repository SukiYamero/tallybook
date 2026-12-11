package com.kurobello.tallybook.core.data.sync.debug

import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.OwnerDrive
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.unsupportedMarkerCreate
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

private val OWN = checkNotNull(DatasetId.parse("own-dataset"))
private val OTHER = checkNotNull(DatasetId.parse("other-dataset"))

internal class DriveWipeTest {
  private val owner = Dataset.Google(OWN, TEST_GOOGLE_ACCOUNT.subject)
  private val client = FakeClient()
  private val remote = FakeRemote()

  @Test
  fun deletesOnlyTheFilesOfThisDataset() = runTest {
    remote.files +=
        listOf(
            recognized("a1", OWN),
            recognized("b1", OTHER),
            SyncFile.Unreadable("u1", "missing:tallybookDatasetId"),
            SyncFile.Unrecognized("x1", "future", 9),
            recognized("a2", OWN, SyncFileKind.Base),
        )

    val result = drive().deleteDatasetFiles()

    assertEquals(DriveWipe.Deleted(2), result)
    assertEquals(listOf("a1", "a2"), remote.deleted)
  }

  @Test
  fun deletesEveryEraseMarkerOfTheAccountAfterTheDatasetFiles() = runTest {
    remote.files +=
        listOf(
            SyncFile.EraseMarker("m1", setOf(OTHER), Instant.fromEpochMilliseconds(5), null),
            recognized("a1", OWN),
            SyncFile.UnreadableMarker("m2", "invalid:idCount"),
            SyncFile.Unrecognized("m3", "erase-marker", formatVersion = 9),
            recognized("b1", OTHER),
            SyncFile.Unrecognized("x1", "future", 9),
        )

    val result = drive().deleteDatasetFiles()

    assertEquals(DriveWipe.Deleted(4), result)
    assertEquals(listOf("a1", "m1", "m2", "m3"), remote.deleted)
  }

  @Test
  fun aMarkerNamingThisDatasetDoesNotHideItsFilesFromTheWipe() = runTest {
    remote.files +=
        listOf(
            SyncFile.EraseMarker("m1", setOf(OWN), Instant.fromEpochMilliseconds(5), null),
            recognized("a1", OWN),
        )

    assertEquals(DriveWipe.Deleted(2), drive().deleteDatasetFiles())
    assertEquals(listOf("a1", "m1"), remote.deleted)
  }

  @Test
  fun aDatasetWithoutFilesDeletesNothing() = runTest {
    remote.files += recognized("b1", OTHER)

    assertEquals(DriveWipe.Deleted(0), drive().deleteDatasetFiles())
    assertEquals(emptyList(), remote.deleted)
  }

  @Test
  fun stopsAtTheFirstFailureAndReportsTheCountSoFar() = runTest {
    remote.files += listOf(recognized("a1", OWN), recognized("a2", OWN), recognized("a3", OWN))
    remote.failDeleteOf = "a2"

    val result = drive().deleteDatasetFiles()

    assertEquals(DriveWipe.Failed("failed", 1), result)
    assertEquals(listOf("a1", "a2"), remote.deleted)
  }

  @Test
  fun aFailedListingDeletesNothing() = runTest {
    remote.files += recognized("a1", OWN)
    remote.listError = GoogleApiError.Network

    assertEquals(DriveWipe.Failed("offline", 0), drive().deleteDatasetFiles())
    assertEquals(emptyList(), remote.deleted)
  }

  @Test
  fun withoutATokenItFailsWithTheConsentCode() = runTest {
    client.token = GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)
    remote.files += recognized("a1", OWN)

    assertEquals(DriveWipe.Failed("consent_required", 0), drive().deleteDatasetFiles())
    assertEquals(emptyList(), remote.deleted)
  }

  private fun drive(): OwnerDrive {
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
    val tokens =
        VerifiedDriveTokens(
            client,
            FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT)),
            GoogleApiTransport(userInfo),
        )
    return OwnerDrive(owner, tokens, remote, pause = {})
  }

  private fun recognized(id: String, dataset: DatasetId, kind: SyncFileKind = SyncFileKind.Change) =
      SyncFile.Recognized(
          fileId = id,
          kind = kind,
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

  private class FakeClient : GoogleAccessClient {
    var token: GoogleAccessResult<DriveAccessGrant> =
        GoogleAccessResult.Success(DriveAccessGrant("token", GoogleScopes.driveAccess))

    override val isAvailable: Boolean = true

    override suspend fun signIn(): GoogleAccessResult<GoogleAccount> = error("not used")

    override suspend fun authorizeDrive(
        account: GoogleAccount
    ): GoogleAccessResult<DriveAccessGrant> = error("not used")

    override suspend fun driveToken(account: GoogleAccount) = token

    override suspend fun invalidate(grant: DriveAccessGrant) = Unit

    override suspend fun signOut(): GoogleAccessResult<Unit> = error("not used")
  }

  private class FakeRemote : SyncRemote {
    val files = mutableListOf<SyncFile>()
    val deleted = mutableListOf<String>()
    var failDeleteOf: String? = null
    var listError: GoogleApiError? = null

    override suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing> =
        listError?.let { GoogleApiResult.Failure(it) }
            ?: GoogleApiResult.Success(Listing(files.toList(), null), null)

    override suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> {
      deleted += id
      return if (id == failDeleteOf) GoogleApiResult.Failure(GoogleApiError.PermissionDenied)
      else GoogleApiResult.Success(Unit, null)
    }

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
  }
}
