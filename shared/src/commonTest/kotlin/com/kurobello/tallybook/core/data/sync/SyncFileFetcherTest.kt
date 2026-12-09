package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.data.auth.DriveCall
import com.kurobello.tallybook.core.data.auth.FakeAccountLinkRepository
import com.kurobello.tallybook.core.data.auth.GoogleAccessClient
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.auth.VerifiedDriveTokens
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleAccessError
import com.kurobello.tallybook.core.model.auth.GoogleAccessResult
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.QuarantineReason
import com.kurobello.tallybook.core.model.sync.StampBound
import com.kurobello.tallybook.core.model.sync.SyncAggregate
import com.kurobello.tallybook.core.model.sync.SyncEnvelope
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
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

private val SUBJECT = TEST_GOOGLE_ACCOUNT.subject
private val SERVER_TIME = Instant.fromEpochMilliseconds(1_767_261_600_000)
private val LIMIT_MILLIS = StampBound.limit(SERVER_TIME).toEpochMilliseconds()

private fun sha256Of(bytes: ByteArray): String = sha256Digest().updateAll(bytes).hex()

private const val SECRET_MARKER = "secret-descripcion-del-usuario"

internal class SyncFileFetcherTest {
  private val codec = SyncCodec()
  private val remote = ScriptedRemote()
  private val client = TokenClient()
  private val pauses = mutableListOf<Duration>()
  private val fetcher = SyncFileFetcher(drive(), codec)

  @Test
  fun aGoodChangeAndAGoodBaseAreFetchedInTheOrderOfTheList() = runTest {
    val change = stored("chg-1", changeEnvelope(), SyncFileKind.Change)
    val base = stored("base-1", baseEnvelope(), SyncFileKind.Base)

    val results = fetched(listOf(base, change))

    assertEquals(listOf("base-1", "chg-1"), results.map { it.file.fileId })
    assertEquals(listOf("base-1", "chg-1"), remote.downloads)
    assertEquals(baseEnvelope().ownedBy(SUBJECT), assertIs<FetchResult.Ok>(results[0]).envelope)
    assertEquals(changeEnvelope().ownedBy(SUBJECT), assertIs<FetchResult.Ok>(results[1]).envelope)
  }

  @Test
  fun aFileThatIsGoneIsMissingAndTheOthersStillFetch() = runTest {
    val first = stored("chg-1", changeEnvelope(), SyncFileKind.Change)
    val gone = file("chg-2", SyncFileKind.Change, sha256 = "0".repeat(64))
    remote.respond("chg-2", GoogleApiResult.Failure(GoogleApiError.NotFound))
    val last = stored("chg-3", changeEnvelope(), SyncFileKind.Change)

    val results = fetched(listOf(first, gone, last))

    assertIs<FetchResult.Ok>(results[0])
    assertEquals(gone, assertIs<FetchResult.Missing>(results[1]).file)
    assertIs<FetchResult.Ok>(results[2])
  }

  @Test
  fun aBodyCorruptedOnceIsDownloadedAgainAndOk() = runTest {
    val good = stored("chg-1", changeEnvelope(), SyncFileKind.Change)
    val intact = remote.bytes("chg-1")
    remote.reset("chg-1")
    remote.respond("chg-1", success(corrupted(intact)))
    remote.respond("chg-1", success(intact))

    val results = fetched(listOf(good))

    assertIs<FetchResult.Ok>(results.single())
    assertEquals(listOf("chg-1", "chg-1"), remote.downloads)
  }

  @Test
  fun aBodyCorruptedTwiceIsUnreadableForItsDigest() = runTest {
    val good = stored("chg-1", changeEnvelope(), SyncFileKind.Change)
    val bad = success(corrupted(remote.bytes("chg-1")))
    remote.reset("chg-1")
    remote.respond("chg-1", bad)
    remote.respond("chg-1", bad)

    val result = assertIs<FetchResult.Unreadable>(fetched(listOf(good)).single())

    assertEquals(QuarantineReason.DigestMismatch, result.reason)
    assertEquals(SyncDecodeError.DigestMismatch, result.code)
    assertEquals(listOf("chg-1", "chg-1"), remote.downloads)
  }

  @Test
  fun aDriveErrorOnTheSecondDownloadOfACorruptedFileStopsTheFetch() = runTest {
    val good = stored("chg-1", changeEnvelope(), SyncFileKind.Change)
    val corrupt = success(corrupted(remote.bytes("chg-1")))
    remote.reset("chg-1")
    remote.respond("chg-1", corrupt)
    remote.respond("chg-1", GoogleApiResult.Failure(GoogleApiError.Network))

    val outcome = fetcher.fetch(listOf(good), SERVER_TIME)

    assertCompleted(GoogleApiError.Network, assertIs<FetchOutcome.DriveFailure>(outcome).call)
  }

  @Test
  fun aFileThatDoesNotDecodeIsUnreadableAndTheNextOneStillFetches() = runTest {
    val garbage = deflate("not a sync file")
    val broken = file("chg-1", SyncFileKind.Change, sha256 = sha256Of(garbage))
    remote.respond("chg-1", success(garbage))
    val good = stored("chg-2", changeEnvelope(), SyncFileKind.Change)

    val results = fetched(listOf(broken, good))

    val unreadable = assertIs<FetchResult.Unreadable>(results[0])
    assertEquals(QuarantineReason.DecodeFailed, unreadable.reason)
    assertEquals(SyncDecodeError.Malformed, unreadable.code)
    assertIs<FetchResult.Ok>(results[1])
  }

  @Test
  fun aFileOfAnotherOwnerIsUnreadableAsWrongOwner() = runTest {
    val foreign = stored("chg-1", changeEnvelope().copy(ownerSubject = "someone-else"))

    val result = assertIs<FetchResult.Unreadable>(fetched(listOf(foreign)).single())

    assertEquals(QuarantineReason.WrongOwner, result.reason)
    assertEquals(SyncDecodeError.WrongOwner, result.code)
  }

  @Test
  fun aFileOfAnotherDatasetThanTheListedOneIsUnreadableAsWrongOwner() = runTest {
    val other = DatasetId.parse("other-dataset")!!
    val stored = stored("chg-1", changeEnvelope().copy(datasetId = other), datasetId = DATASET)

    val result = assertIs<FetchResult.Unreadable>(fetched(listOf(stored)).single())

    assertEquals(QuarantineReason.WrongOwner, result.reason)
    assertEquals(SyncDecodeError.WrongDataset, result.code)
  }

  @Test
  fun aFormerDatasetFileDecodesAgainstItsOwnDatasetId() = runTest {
    val former = DatasetId.parse("former-dataset")!!
    val stored = stored("chg-1", changeEnvelope().copy(datasetId = former), datasetId = former)

    assertIs<FetchResult.Ok>(fetched(listOf(stored)).single())
  }

  @Test
  fun aFileOfANewerFormatStopsTheFetchWithoutDownloadingTheRest() = runTest {
    val first = stored("chg-1", changeEnvelope(), SyncFileKind.Change)
    val newer =
        deflate(
            inflate(remote.bytes("chg-1"))
                .replaceFirst("\"formatVersion\":1", "\"formatVersion\":2")
        )
    val future = file("chg-2", SyncFileKind.Change, sha256 = sha256Of(newer))
    remote.respond("chg-2", success(newer))
    val after = stored("chg-3", changeEnvelope(), SyncFileKind.Change)

    val outcome = fetcher.fetch(listOf(first, future, after), SERVER_TIME)

    assertEquals("chg-2", assertIs<FetchOutcome.UpdateRequired>(outcome).fileId)
    assertEquals(listOf("chg-1", "chg-2"), remote.downloads)
  }

  @Test
  fun aStampOneMinuteAboveTheLimitIsAFutureStampCarryingItsMaximum() = runTest {
    val above = stamped(LIMIT_MILLIS + 1.minutes.inWholeMilliseconds)
    val file = stored("chg-1", above)

    val result = assertIs<FetchResult.Unreadable>(fetched(listOf(file)).single())

    assertEquals(QuarantineReason.FutureStamp, result.reason)
    assertNull(result.code)
    assertEquals(LIMIT_MILLIS + 1.minutes.inWholeMilliseconds, result.maxStampMillis)
  }

  @Test
  fun aStampAtTheLimitOrOneMinuteBelowIsOk() = runTest {
    val at = stored("chg-1", stamped(LIMIT_MILLIS))
    val below = stored("chg-2", stamped(LIMIT_MILLIS - 1.minutes.inWholeMilliseconds))

    val results = fetched(listOf(at, below))

    assertTrue(results.all { it is FetchResult.Ok })
  }

  @Test
  fun aFutureStampedBaseIsScreenedLikeAChange() = runTest {
    val aggregates = stampedAggregates(LIMIT_MILLIS + 1.minutes.inWholeMilliseconds)
    val base = stored("base-1", baseEnvelope(aggregates), SyncFileKind.Base)

    val result = assertIs<FetchResult.Unreadable>(fetched(listOf(base)).single())

    assertEquals(QuarantineReason.FutureStamp, result.reason)
  }

  @Test
  fun aBaseWhoseManifestDisagreesWithTheListingIsUnreadable() = runTest {
    val wrong = stored("base-1", baseEnvelope(), SyncFileKind.Base, manifestSha256 = "1".repeat(64))
    val missing = stored("base-2", baseEnvelope(), SyncFileKind.Base, manifestSha256 = null)

    for (result in fetched(listOf(wrong, missing))) {
      val unreadable = assertIs<FetchResult.Unreadable>(result)
      assertEquals(QuarantineReason.DecodeFailed, unreadable.reason)
      assertEquals(SyncDecodeError.Malformed, unreadable.code)
    }
  }

  @Test
  fun aKindThatDiffersFromTheListedOneIsUnreadable() = runTest {
    val listedAsBase = stored("chg-1", changeEnvelope(), SyncFileKind.Base)
    val listedAsChange = stored("base-1", baseEnvelope(), SyncFileKind.Change)

    for (result in fetched(listOf(listedAsBase, listedAsChange))) {
      val unreadable = assertIs<FetchResult.Unreadable>(result)
      assertEquals(QuarantineReason.DecodeFailed, unreadable.reason)
      assertEquals(SyncDecodeError.Malformed, unreadable.code)
    }
  }

  @Test
  fun aServerErrorAfterTheBackoffIsADriveFailure() = runTest {
    val first = stored("chg-1", changeEnvelope(), SyncFileKind.Change)
    val failing = file("chg-2", SyncFileKind.Change, sha256 = "0".repeat(64))
    remote.respond("chg-2", GoogleApiResult.Failure(GoogleApiError.Transient))
    val after = stored("chg-3", changeEnvelope(), SyncFileKind.Change)

    val outcome = fetcher.fetch(listOf(first, failing, after), SERVER_TIME)

    assertCompleted(GoogleApiError.Transient, assertIs<FetchOutcome.DriveFailure>(outcome).call)
    assertEquals(listOf("chg-1", "chg-2", "chg-2", "chg-2", "chg-2"), remote.downloads)
    assertEquals(3, pauses.size)
  }

  @Test
  fun aDownloadThatOverrunsTheCapIsUnreadableAsTooLargeAndTheNextOneStillFetches() = runTest {
    val big = file("chg-big", SyncFileKind.Change, sha256 = "0".repeat(64))
    remote.respond("chg-big", GoogleApiResult.Failure(GoogleApiError.InvalidResponse))
    val good = stored("chg-2", changeEnvelope(), SyncFileKind.Change)

    val results = fetched(listOf(big, good))

    val unreadable = assertIs<FetchResult.Unreadable>(results[0])
    assertEquals(QuarantineReason.TooLarge, unreadable.reason)
    assertNull(unreadable.code)
    assertIs<FetchResult.Ok>(results[1])
    assertEquals(listOf("chg-big", "chg-2"), remote.downloads)
  }

  @Test
  fun aMissingTokenIsADriveFailure() = runTest {
    client.token = GoogleAccessResult.Failure(GoogleAccessError.ConsentRequired)
    val file = stored("chg-1", changeEnvelope(), SyncFileKind.Change)

    val outcome = fetcher.fetch(listOf(file), SERVER_TIME)

    val call = assertIs<FetchOutcome.DriveFailure>(outcome).call
    assertEquals(GoogleAccessError.ConsentRequired, assertIs<DriveCall.NoToken>(call).error)
    assertEquals(emptyList(), remote.downloads)
  }

  @Test
  fun nothingOfTheFileOrItsIdReachesTheFailureValues() = runTest {
    val content =
        changeEnvelope(listOf(SyncAggregate.of(movimiento("mov-1", descripcion = SECRET_MARKER))))
    val foreign = stored("secret-file-id", content.copy(ownerSubject = "someone-else"))
    val broken = deflate(SECRET_MARKER)
    val garbage = file("secret-garbage-id", SyncFileKind.Change, sha256 = sha256Of(broken))
    remote.respond("secret-garbage-id", success(broken))

    val results = fetched(listOf(foreign, garbage))

    for (result in results) {
      val unreadable = assertIs<FetchResult.Unreadable>(result)
      val visible = listOfNotNull(unreadable.reason.code, unreadable.code?.code).joinToString()
      assertFalse(SECRET_MARKER in visible)
      assertFalse("secret-" in visible)
    }
  }

  private suspend fun fetched(files: List<SyncFile.Recognized>): List<FetchResult> =
      assertIs<FetchOutcome.Fetched>(fetcher.fetch(files, SERVER_TIME)).results

  private fun assertCompleted(expected: GoogleApiError, call: DriveCall<*>) {
    val result = assertIs<DriveCall.Completed<*>>(call).result
    assertEquals(expected, assertIs<GoogleApiResult.Failure>(result).error)
  }

  private fun stored(
      id: String,
      envelope: SyncEnvelope,
      kind: SyncFileKind = envelope.kind,
      datasetId: DatasetId = DATASET,
      manifestSha256: String? = envelope.base?.let { manifestDigest(it.manifest) },
  ): SyncFile.Recognized {
    val owned = if (envelope.ownerSubject == OWNER) envelope.ownedBy(SUBJECT) else envelope
    val encoded = assertIs<SyncEncodeResult.Encoded>(codec.encode(owned))
    remote.respond(id, success(encoded.bytes))
    return file(id, kind, encoded.digests.sha256, datasetId, manifestSha256)
  }

  private fun stamped(millis: Long): SyncEnvelope = changeEnvelope(stampedAggregates(millis))

  private fun stampedAggregates(millis: Long): List<SyncAggregate> =
      listOf(SyncAggregate.of(movimiento("mov-1", updatedAt = stamp(millis - EPOCH))))

  private fun file(
      id: String,
      kind: SyncFileKind,
      sha256: String,
      datasetId: DatasetId = DATASET,
      manifestSha256: String? = null,
  ) =
      SyncFile.Recognized(
          fileId = id,
          kind = kind,
          datasetId = datasetId,
          node = NODE,
          formatVersion = 1,
          sha256 = sha256,
          contentHash = null,
          manifestSha256 = manifestSha256,
          supersedes = emptyList(),
          size = 1,
          md5Checksum = null,
          sha256Checksum = null,
      )

  private fun SyncEnvelope.ownedBy(subject: String) = copy(ownerSubject = subject)

  private fun success(bytes: ByteArray) = GoogleApiResult.Success(bytes, null)

  private fun corrupted(bytes: ByteArray) =
      bytes.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() }

  private fun drive(): OwnerDrive {
    val owner = Dataset.Google(DATASET, SUBJECT)
    val userInfo =
        createGoogleHttpClient(
            MockEngine {
              respond(
                  """{"sub":"$SUBJECT"}""",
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
    return OwnerDrive(owner, tokens, remote, pause = { pauses += it })
  }

  private class TokenClient : GoogleAccessClient {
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

  /** Answers each download from a script per file ID; the last answer repeats. */
  private class ScriptedRemote : SyncRemote {
    private val script = mutableMapOf<String, MutableList<GoogleApiResult<ByteArray>>>()
    private val served = mutableMapOf<String, Int>()
    val downloads = mutableListOf<String>()

    fun respond(id: String, result: GoogleApiResult<ByteArray>) {
      script.getOrPut(id) { mutableListOf() } += result
    }

    /** Drops what was scripted for [id]; the next [respond] calls are its whole script. */
    fun reset(id: String) {
      script.remove(id)
    }

    fun bytes(id: String): ByteArray =
        (script.getValue(id).first() as GoogleApiResult.Success).value

    override suspend fun download(
        grant: DriveAccessGrant,
        id: String,
        maxBytes: Long,
    ): GoogleApiResult<ByteArray> {
      downloads += id
      val answers = script.getValue(id)
      val index = (served[id] ?: 0).also { served[id] = it + 1 }
      assertEquals(SyncCodec.DEFAULT_MAX_BYTES, maxBytes)
      return answers[minOf(index, answers.lastIndex)]
    }

    override suspend fun list(grant: DriveAccessGrant) = error("not used")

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

    override suspend fun delete(grant: DriveAccessGrant, id: String) = error("not used")
  }

  private companion object {
    const val EPOCH = 1_767_261_600_000
  }
}
