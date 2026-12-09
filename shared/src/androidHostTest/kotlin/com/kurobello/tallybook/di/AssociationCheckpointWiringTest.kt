package com.kurobello.tallybook.di

import com.kurobello.tallybook.core.data.PreferencesDataStoreFactory
import com.kurobello.tallybook.core.data.auth.AccountLinkRepository
import com.kurobello.tallybook.core.data.auth.DriveAccessVerifier
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetAssociation
import com.kurobello.tallybook.core.data.dataset.DatasetConvergence
import com.kurobello.tallybook.core.data.sync.Listing
import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.data.sync.SyncRemote
import com.kurobello.tallybook.core.data.sync.debug.DebugSyncCheckpoints
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugControls
import com.kurobello.tallybook.core.data.sync.debug.SyncDebugLog
import com.kurobello.tallybook.core.data.sync.unsupportedMarkerCreate
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.SYNC_FILE_FORMAT_VERSION
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint.AssociationStep
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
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
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.runBlocking
import org.koin.core.KoinApplication
import org.koin.dsl.module

/**
 * Host harnesses hand their own checkpoints to the association classes, so only a booted graph can
 * show that `DatasetModule` passes the bound ones: without them the association steps report to
 * [SyncCheckpoints.None] and the debug holds never fire.
 */
class AssociationCheckpointWiringTest {

  @Test
  fun `a debug graph injects its bound checkpoints into the move, the join and the convergence`() =
      withApplication(developmentToolsEnabled = true) { application ->
        val bound = application.koin.get<SyncCheckpoints>()
        assertIs<DebugSyncCheckpoints>(bound)

        val association = application.koin.get<DatasetAssociation>()
        assertSame(bound, association.checkpoints, "move")
        assertSame(bound, association.joiner.checkpoints, "join")
        assertSame(bound, application.koin.get<DatasetConvergence>().checkpoints, "convergence")
      }

  @Test
  fun `a release graph injects the no-op checkpoints into the move, the join and the convergence`() =
      withApplication(developmentToolsEnabled = false) { application ->
        val association = application.koin.get<DatasetAssociation>()
        assertSame(SyncCheckpoints.None, association.checkpoints, "move")
        assertSame(SyncCheckpoints.None, association.joiner.checkpoints, "join")
        assertSame(
            SyncCheckpoints.None,
            application.koin.get<DatasetConvergence>().checkpoints,
            "convergence",
        )
      }

  @Test
  fun `a debug hold armed at a move step fires while the app moves the guest data`() =
      withApplication(developmentToolsEnabled = true) { application ->
        val lines = application.recordDebugLog()
        application.koin.get<SyncDebugControls>().update {
          it.copy(delayAt = AssociationStep(HELD_STEP), delay = 1.milliseconds)
        }
        runBlocking {
          application.koin.get<ActiveDatasetController>().open(Dataset.Guest)
          val linked = application.koin.get<AccountLinkRepository>().connectDrive(ACCOUNT)
          assertIs<GoogleAccessResult.Success<GoogleAccount>>(linked)
          assertNotNull(application.koin.get<DatasetAssociation>().move().await(), "move")
        }

        val reached = (1..MOVE_STEPS).map { "sync:checkpoint:association_step_$it" }
        assertEquals(reached, lines.filter { it.startsWith("sync:checkpoint:") })
        assertTrue(
            lines.any { it.startsWith("sync:debug:delay.start:association_step_$HELD_STEP:") },
            lines.joinToString("\n"),
        )
      }

  @Test
  fun `a debug join reports its first step to the bound checkpoints once Drive names its target`() =
      withApplication(developmentToolsEnabled = true) { application ->
        val lines = application.recordDebugLog(ReachableClient)
        application.useDrive(NamingRemote(JOIN_TARGET))
        application.koin.get<SyncDebugControls>().update {
          it.copy(delayAt = AssociationStep(JOIN_FIRST_STEP), delay = 1.milliseconds)
        }
        runBlocking {
          application.koin.get<AccountLinkRepository>().connectDrive(ACCOUNT)
          // Later steps need a full Drive, so the join may end in a failure after the hook.
          runCatching { application.koin.get<DatasetAssociation>().join(JOIN_TARGET).await() }
        }

        assertTrue(
            "sync:checkpoint:association_step_$JOIN_FIRST_STEP" in lines,
            lines.joinToString("\n"),
        )
        assertTrue(
            lines.any {
              it.startsWith("sync:debug:delay.start:association_step_$JOIN_FIRST_STEP:")
            },
            lines.joinToString("\n"),
        )
      }
}

private const val MOVE_STEPS = 6
private const val HELD_STEP = 3
private const val JOIN_FIRST_STEP = 11

private val JOIN_TARGET = DatasetId.parse("0a1b2c3d-4e5f")!!

private val ACCOUNT = GoogleAccount("subject-1", "person@example.com", "Person")

private val GRANT = DriveAccessGrant("test-token", GoogleScopes.driveAccess)

// Consent is granted to link the account, but Drive is never reachable.
private object LinkOnlyClient : GoogleAccessClient {
  override val isAvailable: Boolean = true

  override suspend fun signIn() = GoogleAccessResult.Success(ACCOUNT)

  override suspend fun authorizeDrive(account: GoogleAccount) = GoogleAccessResult.Success(GRANT)

  override suspend fun driveToken(account: GoogleAccount): GoogleAccessResult<DriveAccessGrant> =
      GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)

  override suspend fun invalidate(grant: DriveAccessGrant) = Unit

  override suspend fun signOut() = GoogleAccessResult.Success(Unit)
}

// Drive answers a token too, so a join gets past its first listing.
private object ReachableClient : GoogleAccessClient by LinkOnlyClient {
  override suspend fun driveToken(account: GoogleAccount) = GoogleAccessResult.Success(GRANT)
}

// The listing is the only thing the join needs before its first step; any other call fails.
private class NamingRemote(private val dataset: DatasetId) : SyncRemote {
  override suspend fun list(grant: DriveAccessGrant) =
      GoogleApiResult.Success(Listing(listOf(base()), serverTime = null), serverTime = null)

  override suspend fun generateIds(grant: DriveAccessGrant, count: Int) =
      unreachable<List<String>>()

  override suspend fun create(
      grant: DriveAccessGrant,
      id: String,
      properties: SyncFileProperties,
      bytes: ByteArray,
  ) = unreachable<SyncFile.Recognized>()

  override suspend fun createEraseMarker(
      grant: DriveAccessGrant,
      id: String,
      data: EraseMarkerData,
  ): GoogleApiResult<SyncFile.EraseMarker> = unsupportedMarkerCreate()

  override suspend fun metadata(grant: DriveAccessGrant, id: String) = unreachable<SyncFile?>()

  override suspend fun download(grant: DriveAccessGrant, id: String, maxBytes: Long) =
      unreachable<ByteArray>()

  override suspend fun delete(grant: DriveAccessGrant, id: String) = unreachable<Unit>()

  private fun base() =
      SyncFile.Recognized(
          fileId = "base-drive",
          kind = SyncFileKind.Base,
          datasetId = dataset,
          node = "node-drive",
          formatVersion = SYNC_FILE_FORMAT_VERSION,
          sha256 = "sha",
          contentHash = null,
          manifestSha256 = null,
          supersedes = emptyList(),
          size = 1,
          md5Checksum = null,
          sha256Checksum = null,
      )

  private fun <T> unreachable(): GoogleApiResult<T> =
      GoogleApiResult.Failure(GoogleApiError.InvalidResponse)
}

private fun KoinApplication.useDrive(remote: SyncRemote) {
  val userInfo =
      createGoogleHttpClient(
          MockEngine {
            respond(
                """{"sub":"${ACCOUNT.subject}"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
          }
      )
  modules(
      module {
        single<SyncRemote> { remote }
        single { GoogleApiTransport(userInfo) }
      }
  )
}

private fun KoinApplication.recordDebugLog(
    client: GoogleAccessClient = LinkOnlyClient
): List<String> {
  val lines = CopyOnWriteArrayList<String>()
  modules(
      module {
        single<GoogleAccessClient> { client }
        single<DriveAccessVerifier> {
          DriveAccessVerifier { _, _ -> GoogleAccessResult.Success(Unit) }
        }
        single<SyncDebugLog> { SyncDebugLog { lines += it } }
      }
  )
  return lines
}

private fun withApplication(developmentToolsEnabled: Boolean, block: (KoinApplication) -> Unit) {
  val directory = createTempDirectory("tallybook-association-wiring-")
  val application = datasetApplication(directory, developmentToolsEnabled)
  try {
    block(application)
  } finally {
    runBlocking { application.koin.get<ActiveDatasetController>().close() }
    application.koin.get<PreferencesDataStoreFactory>().close()
    application.close()
    directory.toFile().deleteRecursively()
  }
}
