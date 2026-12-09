package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.network.google.GoogleApiTransport
import com.kurobello.tallybook.core.network.google.createGoogleHttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal val ERASE_OWNER =
    Dataset.Google(checkNotNull(DatasetId.parse("dataset-1")), TEST_GOOGLE_ACCOUNT.subject)

/** A [DriveErasure] over [remote] with its checkpoints, progress, telemetry and gaps recorded. */
internal class ErasureRig(remote: SyncRemote, userInfoSubject: String = ERASE_OWNER.subject) {
  val client = FakeDriveClient()
  val telemetry = RecordingSyncTelemetry()
  val reached = mutableListOf<SyncCheckpoint>()
  val progress = mutableListOf<Float>()
  val gaps = mutableListOf<Duration>()

  var atCheckpoint: suspend (SyncCheckpoint) -> Unit = {}

  /** Runs inside every verification gap, where a test makes another device act. */
  var onGap: suspend () -> Unit = {}

  private val userInfo =
      createGoogleHttpClient(
          MockEngine {
            respond(
                """{"sub":"$userInfoSubject"}""",
                HttpStatusCode.OK,
                headersOf(HttpHeaders.ContentType, "application/json"),
            )
          }
      )

  private val tokens =
      VerifiedDriveTokens(
          client,
          FakeAccountLinkRepository(AccountLink.Google(TEST_GOOGLE_ACCOUNT)),
          GoogleApiTransport(userInfo),
      )

  val erasure =
      DriveErasure(
          drive = OwnerDrive(ERASE_OWNER, tokens, remote, pause = {}),
          telemetry = telemetry,
          checkpoints =
              SyncCheckpoints {
                reached += it
                atCheckpoint(it)
              },
          verificationGap = GAP,
          wait = {
            gaps += it
            onGap()
          },
      )

  suspend fun erase(extraIds: Set<String> = emptySet()): DriveErasureResult =
      erasure.erase(extraIds) { progress += it }

  companion object {
    val GAP = 5.seconds
  }
}
