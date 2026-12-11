package com.kurobello.tallybook.core.data.sync

import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import com.kurobello.tallybook.core.model.sync.CompactionPhase
import com.kurobello.tallybook.core.model.sync.Digests
import com.kurobello.tallybook.core.model.sync.EraseMarkerData
import com.kurobello.tallybook.core.model.sync.StagedFile
import com.kurobello.tallybook.core.model.sync.StagedPlan
import com.kurobello.tallybook.core.model.sync.SyncBreadcrumb
import com.kurobello.tallybook.core.model.sync.SyncCheckpoint
import com.kurobello.tallybook.core.model.sync.SyncCheckpoints
import com.kurobello.tallybook.core.model.sync.SyncEventKey
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.model.sync.SyncReasonCode
import com.kurobello.tallybook.core.model.sync.SyncReport
import com.kurobello.tallybook.core.model.sync.SyncTelemetry
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

private const val TOKEN = "ya29.secret-access-token"
private const val FILE_ID = "file-id-staged-1"
private const val OWNER = "subject-1"
private const val SHA256_LENGTH = 64
private val grant = DriveAccessGrant(TOKEN, emptySet())
private val bytes = "stored sync file bytes".encodeToByteArray()
private val tampered = "tampered".encodeToByteArray()
private val published = Instant.parse("2026-12-08T10:00:00Z")

class UploadVerifierTest {

  private val staged = digestsOf(bytes)

  @Test
  fun `the md5 branch decides from the create response with no request`() {
    val remote = FakeRemote()
    val telemetry = RecordingTelemetry()

    val result = verify(remote, telemetry, created = remote.describe(FILE_ID, bytes))

    assertEquals(VerifyResult.Match, result)
    assertEquals(0, remote.requests)
    assertEquals(emptyList(), telemetry.reports)
  }

  @Test
  fun `a different md5 is a mismatch reported with the md5 branch`() {
    val remote = FakeRemote()
    val telemetry = RecordingTelemetry()

    val result = verify(remote, telemetry, created = remote.describe(FILE_ID, tampered))

    assertEquals(VerifyResult.Mismatch, result)
    assertEquals(0, remote.requests)
    assertEquals(listOf(SyncReasonCode.MD5_CHECKSUM), telemetry.reasons())
  }

  @Test
  fun `a matching md5 with another size is a mismatch`() {
    val remote = FakeRemote()
    val telemetry = RecordingTelemetry()

    val result = verify(remote, telemetry, created = remote.describe(FILE_ID, bytes).copy(size = 1))

    assertEquals(VerifyResult.Mismatch, result)
    assertEquals(listOf(SyncReasonCode.MD5_CHECKSUM), telemetry.reasons())
  }

  @Test
  fun `without md5 the sha256 branch decides`() {
    val remote = FakeRemote()
    val telemetry = RecordingTelemetry()
    val noMd5 = remote.describe(FILE_ID, bytes).copy(md5Checksum = null)

    assertEquals(VerifyResult.Match, verify(remote, telemetry, created = noMd5))
    val wrong = noMd5.copy(sha256Checksum = "0".repeat(SHA256_LENGTH))
    assertEquals(VerifyResult.Mismatch, verify(remote, telemetry, created = wrong))

    assertEquals(0, remote.requests)
    assertEquals(listOf(SyncReasonCode.SHA256_CHECKSUM), telemetry.reasons())
  }

  @Test
  fun `checksums are compared ignoring case`() {
    val remote = FakeRemote()
    val created =
        remote.describe(FILE_ID, bytes).let { it.copy(md5Checksum = it.md5Checksum?.uppercase()) }

    assertEquals(VerifyResult.Match, verify(remote, created = created))
  }

  @Test
  fun `without checksums the fallback reads metadata then downloads and compares sha256`() {
    val remote = FakeRemote().apply { put(FILE_ID, bytes, checksums = false) }
    val telemetry = RecordingTelemetry()
    val created = remote.describe(FILE_ID, bytes).copy(md5Checksum = null, sha256Checksum = null)

    val result = verify(remote, telemetry, created = created)

    assertEquals(VerifyResult.Match, result)
    assertEquals(1, remote.metadataCalls)
    assertEquals(1, remote.downloadCalls)
    assertEquals(2, remote.requests)
    assertEquals(emptyList(), telemetry.reports)
  }

  @Test
  fun `the fallback rejects downloaded bytes with another digest`() {
    val remote = FakeRemote().apply { put(FILE_ID, ByteArray(bytes.size) { 7 }, checksums = false) }
    val telemetry = RecordingTelemetry()

    val result = verify(remote, telemetry)

    assertEquals(VerifyResult.Mismatch, result)
    assertEquals(1, remote.downloadCalls)
    assertEquals(listOf(SyncReasonCode.DOWNLOAD_DIGEST), telemetry.reasons())
  }

  @Test
  fun `the fallback stops at a metadata size that differs without downloading`() {
    val remote = FakeRemote().apply { put(FILE_ID, bytes + 1, checksums = false) }
    val telemetry = RecordingTelemetry()

    val result = verify(remote, telemetry)

    assertEquals(VerifyResult.Mismatch, result)
    assertEquals(0, remote.downloadCalls)
    assertEquals(listOf(SyncReasonCode.DIGEST_MISMATCH), telemetry.reasons())
  }

  @Test
  fun `the fallback treats a missing size as unknown and still compares the download`() {
    val remote =
        FakeRemote().apply {
          put(FILE_ID, bytes, checksums = false)
          advertisedSize = null
        }

    assertEquals(VerifyResult.Match, verify(remote))
    assertEquals(1, remote.downloadCalls)
  }

  @Test
  fun `a larger remote file with an unknown size fails the download instead of deleting`() {
    val remote =
        FakeRemote().apply {
          put(FILE_ID, bytes + byteArrayOf(1, 2), checksums = false)
          advertisedSize = null
        }

    assertEquals(VerifyResult.Failed(GoogleApiError.InvalidResponse), verify(remote))
  }

  @Test
  fun `a file that disappears before the download is missing and reported`() {
    val remote =
        FakeRemote().apply {
          put(FILE_ID, bytes, checksums = false)
          downloadError = GoogleApiError.NotFound
        }
    val telemetry = RecordingTelemetry()

    val result = verify(remote, telemetry)

    assertEquals(VerifyResult.Missing, result)
    assertEquals(listOf(SyncReasonCode.DOWNLOAD_MISSING), telemetry.reasons())
  }

  @Test
  fun `without a create response one metadata read decides on the md5 branch`() {
    val remote = FakeRemote().apply { put(FILE_ID, bytes) }

    assertEquals(VerifyResult.Match, verify(remote))
    assertEquals(1, remote.requests)
  }

  @Test
  fun `an absent file is missing and one without properties is a mismatch`() {
    assertEquals(VerifyResult.Missing, verify(FakeRemote()))

    val unreadable =
        FakeRemote().apply {
          put(FILE_ID, bytes)
          override = SyncFile.Unreadable(FILE_ID, "missing:sha256")
        }
    val telemetry = RecordingTelemetry()
    assertEquals(VerifyResult.Mismatch, verify(unreadable, telemetry))
    assertEquals(listOf(SyncReasonCode.VERIFY_FAILED), telemetry.reasons())
  }

  @Test
  fun `a failed request is reported as failed and sends no telemetry`() {
    val remote =
        FakeRemote().apply {
          put(FILE_ID, bytes)
          metadataError = GoogleApiError.Transient
        }
    val telemetry = RecordingTelemetry()

    assertEquals(VerifyResult.Failed(GoogleApiError.Transient), verify(remote, telemetry))
    assertEquals(emptyList(), telemetry.reports)
  }

  @Test
  fun `reconcile with nothing staged is a no-op without requests`() = withSyncDatabase { db ->
    runBlocking {
      db.store.create(OWNER, AssociationState.Ready)
      val remote = FakeRemote()

      assertEquals(ReconcileResult.Acknowledged(null), verifier(db, remote).reconcileStaged(grant))
      assertEquals(0, remote.requests)
    }
  }

  @Test
  fun `reconcile acknowledges a staged change that Drive holds`() = withSyncDatabase { db ->
    runBlocking {
      val remote = FakeRemote().apply { put(FILE_ID, bytes) }
      stage(db, change())

      val result = verifier(db, remote).reconcileStaged(grant)

      assertEquals(ReconcileResult.Acknowledged(change()), result)
      val state = checkNotNull(db.store.read())
      assertNull(state.staged)
      assertEquals(published, state.lastPublishAt)
      assertEquals(
          mapOf(FILE_ID to SyncFileKind.Change),
          db.store.readTransaction { appliedFiles() },
      )
      assertEquals(1, remote.requests)
      assertEquals(0, remote.createCalls)
      assertEquals(0, remote.deleteCalls)
    }
  }

  @Test
  fun `a kill after create then a reopen acknowledges by checksum without a second create`() =
      withSyncDatabase { db ->
        runBlocking {
          val remote = FakeRemote().apply { put(FILE_ID, bytes) }
          stage(db, change())
          db.reopen()

          val result = verifier(db, remote).reconcileStaged(grant)

          assertEquals(ReconcileResult.Acknowledged(change()), result)
          assertEquals(0, remote.createCalls)
          assertNull(checkNotNull(db.store.read()).staged)
        }
      }

  @Test
  fun `a staged base acknowledged after a crash installs its manifest and cleanup set`() =
      withSyncDatabase { db ->
        runBlocking {
          val remote = FakeRemote().apply { put(FILE_ID, bytes) }
          val plan =
              StagedPlan(
                  manifest =
                      mapOf("change-a" to SyncFileKind.Change, "base-old" to SyncFileKind.Base),
                  supersedes = setOf("base-old"),
                  cleanup = setOf("change-a", "change-b"),
              )
          stage(db, base(), plan)
          db.reopen()

          val result = verifier(db, remote).reconcileStaged(grant)

          assertEquals(ReconcileResult.Acknowledged(base()), result)
          val state = checkNotNull(db.store.read())
          assertEquals(FILE_ID, state.verifiedBaseFileId)
          assertEquals(CompactionPhase.Cleaning, state.compactionPhase)
          db.store.readTransaction {
            assertEquals(setOf("change-a", "base-old"), baseManifest(FILE_ID))
            assertEquals(setOf("change-a", "change-b"), cleanupIds())
            assertEquals(StagedPlan.Empty, stagedPlan())
            assertEquals(
                mapOf(
                    FILE_ID to SyncFileKind.Base,
                    "change-a" to SyncFileKind.Change,
                    "base-old" to SyncFileKind.Base,
                ),
                appliedFiles(),
            )
          }
        }
      }

  @Test
  fun `a kill right after the acknowledgement repeats as a no-op`() = withSyncDatabase { db ->
    runBlocking {
      val remote = FakeRemote().apply { put(FILE_ID, bytes) }
      stage(db, change())

      killAt(SyncCheckpoint.AfterAcknowledge) {
        verifier(db, remote, kill = it).reconcileStaged(grant)
      }
      db.reopen()
      val calls = remote.requests
      val repeated = verifier(db, remote).reconcileStaged(grant)

      assertEquals(ReconcileResult.Acknowledged(null), repeated)
      assertEquals(calls, remote.requests)
      assertEquals(
          mapOf(FILE_ID to SyncFileKind.Change),
          db.store.readTransaction { appliedFiles() },
      )
    }
  }

  @Test
  fun `a 404 discards the staged file`() = withSyncDatabase { db ->
    runBlocking {
      val remote = FakeRemote()
      val telemetry = RecordingTelemetry()
      stage(db, change())

      val result = verifier(db, remote, telemetry).reconcileStaged(grant)

      assertEquals(ReconcileResult.Discarded, result)
      assertNull(checkNotNull(db.store.read()).staged)
      assertEquals(0, remote.deleteCalls)
      assertEquals(emptyList(), telemetry.reports)
    }
  }

  @Test
  fun `discarding a staged compaction base ends its uploading phase`() = withSyncDatabase { db ->
    runBlocking {
      stage(db, base(), StagedPlan.Empty)
      db.store.setCompactionPhase(CompactionPhase.Uploading)

      verifier(db, FakeRemote()).reconcileStaged(grant)

      assertEquals(CompactionPhase.None, checkNotNull(db.store.read()).compactionPhase)
    }
  }

  @Test
  fun `a mismatch deletes the file and only then clears staged`() = withSyncDatabase { db ->
    runBlocking {
      val remote = FakeRemote().apply { put(FILE_ID, tampered) }
      val telemetry = RecordingTelemetry()
      stage(db, change())

      val result = verifier(db, remote, telemetry).reconcileStaged(grant)

      assertEquals(ReconcileResult.Discarded, result)
      assertEquals(listOf(FILE_ID), remote.deleted)
      assertNull(checkNotNull(db.store.read()).staged)
      assertEquals(listOf(SyncReasonCode.MD5_CHECKSUM), telemetry.reasons())
      assertEquals(emptyMap(), db.store.readTransaction { appliedFiles() })
    }
  }

  @Test
  fun `a failed delete keeps everything staged and the next run finishes it`() =
      withSyncDatabase { db ->
        runBlocking {
          val remote =
              FakeRemote().apply {
                put(FILE_ID, tampered)
                deleteError = GoogleApiError.Transient
              }
          stage(db, change())

          val first = verifier(db, remote).reconcileStaged(grant)

          assertEquals(ReconcileResult.Pending(GoogleApiError.Transient), first)
          assertEquals(FILE_ID, checkNotNull(db.store.read()).staged?.fileId)
          assertTrue(FILE_ID in remote.files)

          remote.deleteError = null
          val second = verifier(db, remote).reconcileStaged(grant)

          assertEquals(ReconcileResult.Discarded, second)
          assertNull(checkNotNull(db.store.read()).staged)
          assertTrue(remote.files.isEmpty())
        }
      }

  @Test
  fun `a kill between the delete and clearing staged resolves as a 404 afterwards`() =
      withSyncDatabase { db ->
        runBlocking {
          val remote = FakeRemote().apply { put(FILE_ID, tampered) }
          stage(db, change())

          killAt(SyncCheckpoint.AfterStagedDelete) {
            verifier(db, remote, kill = it).reconcileStaged(grant)
          }
          db.reopen()
          assertEquals(FILE_ID, checkNotNull(db.store.read()).staged?.fileId)
          assertTrue(remote.files.isEmpty())

          val repeated = verifier(db, remote).reconcileStaged(grant)

          assertEquals(ReconcileResult.Discarded, repeated)
          assertNull(checkNotNull(db.store.read()).staged)
          assertEquals(1, remote.deleteCalls)
        }
      }

  @Test
  fun `a failed metadata read leaves the staged file and everything else untouched`() =
      withSyncDatabase { db ->
        runBlocking {
          val remote =
              FakeRemote().apply {
                put(FILE_ID, bytes)
                metadataError = GoogleApiError.Network
              }
          stage(db, change())

          val result = verifier(db, remote).reconcileStaged(grant)

          assertEquals(ReconcileResult.Pending(GoogleApiError.Network), result)
          assertEquals(FILE_ID, checkNotNull(db.store.read()).staged?.fileId)
          assertEquals(0, remote.deleteCalls)
          assertEquals(emptyMap(), db.store.readTransaction { appliedFiles() })
        }
      }

  @Test
  fun `the fallback reconcile settles a file whose checksums Drive omitted`() =
      withSyncDatabase { db ->
        runBlocking {
          val remote = FakeRemote().apply { put(FILE_ID, bytes, checksums = false) }
          stage(db, change())

          val result = verifier(db, remote).reconcileStaged(grant)

          assertEquals(ReconcileResult.Acknowledged(change()), result)
          assertEquals(2, remote.requests)
        }
      }

  @Test
  fun `a mismatch seen by verify and by the reconcile after it is one signal`() =
      withSyncDatabase { db ->
        runBlocking {
          val remote = FakeRemote().apply { put(FILE_ID, tampered) }
          val telemetry = RecordingTelemetry()
          val verifier = verifier(db, remote, telemetry)
          stage(db, change())

          val created = remote.describe(FILE_ID, tampered)
          assertEquals(VerifyResult.Mismatch, verifier.verify(grant, created, FILE_ID, staged))
          verifier.reconcileStaged(grant)

          assertEquals(1, telemetry.reports.size)
        }
      }

  @Test
  fun `no telemetry carries a file ID or a token`() = withSyncDatabase { db ->
    runBlocking {
      val telemetry = RecordingTelemetry()
      val corrupted = FakeRemote().apply { put(FILE_ID, tampered) }
      stage(db, change())
      verifier(db, corrupted, telemetry).reconcileStaged(grant)
      val vanishing =
          FakeRemote().apply {
            put(FILE_ID, bytes, checksums = false)
            downloadError = GoogleApiError.NotFound
          }
      verify(vanishing, telemetry)

      assertEquals(
          listOf(SyncReasonCode.MD5_CHECKSUM, SyncReasonCode.DOWNLOAD_MISSING),
          telemetry.reasons(),
      )
      val text = telemetry.reports.joinToString { "$it ${it.tags()}" }
      assertTrue(FILE_ID !in text)
      assertTrue(TOKEN !in text)
      assertTrue(telemetry.crumbs.isEmpty())
    }
  }

  private fun verify(
      remote: FakeRemote,
      telemetry: SyncTelemetry = SyncTelemetry.None,
      created: SyncFile.Recognized? = null,
  ): VerifyResult {
    var result: VerifyResult? = null
    withSyncDatabase { db ->
      result = runBlocking {
        verifier(db, remote, telemetry).verify(grant, created, FILE_ID, staged)
      }
    }
    return checkNotNull(result)
  }

  private fun verifier(
      db: SyncTestDatabase,
      remote: FakeRemote,
      telemetry: SyncTelemetry = SyncTelemetry.None,
      kill: SyncCheckpoints = SyncCheckpoints.None,
  ) = UploadVerifier(remote, db.store, telemetry, kill, FixedClock)

  private suspend fun stage(db: SyncTestDatabase, file: StagedFile, plan: StagedPlan? = null) {
    db.store.create(OWNER, AssociationState.Ready)
    db.store.stage(file, emptyMap(), plan)
  }

  private fun change() = StagedFile(FILE_ID, SyncFileKind.Change, staged)

  private fun base() = StagedFile(FILE_ID, SyncFileKind.Base, staged)

  private suspend fun killAt(point: SyncCheckpoint, block: suspend (SyncCheckpoints) -> Unit) {
    val kill = SyncCheckpoints { if (it == point) throw CancellationException("killed at $it") }
    var killed = false
    try {
      block(kill)
    } catch (_: CancellationException) {
      killed = true
    }
    assertTrue(killed, "the run was not killed at $point")
  }
}

private object FixedClock : Clock {
  override fun now(): Instant = published
}

private class RecordingTelemetry : SyncTelemetry {
  val reports = mutableListOf<SyncReport>()
  val crumbs = mutableListOf<SyncBreadcrumb>()

  fun reasons(): List<SyncReasonCode?> = reports.map { it.reason }

  override fun event(report: SyncReport) {
    assertEquals(SyncEventKey.UPLOAD_VERIFY_FAILED, report.key)
    reports += report
  }

  override fun breadcrumb(crumb: SyncBreadcrumb) {
    crumbs += crumb
  }
}

private fun digestsOf(value: ByteArray): Digests =
    Digests(
        sha256 = sha256Digest().also { it.update(value) }.hex(),
        md5 = md5Digest().also { it.update(value) }.hex(),
        size = value.size.toLong(),
    )

private class FakeRemote : SyncRemote {
  val files = mutableMapOf<String, ByteArray>()
  val deleted = mutableListOf<String>()
  var metadataCalls = 0
  var downloadCalls = 0
  var deleteCalls = 0
  var createCalls = 0
  var metadataError: GoogleApiError? = null
  var downloadError: GoogleApiError? = null
  var deleteError: GoogleApiError? = null
  var override: SyncFile? = null
  var advertisedSize: Long? = null
  private val withChecksums = mutableSetOf<String>()

  val requests: Int
    get() = metadataCalls + downloadCalls + deleteCalls + createCalls

  /** With [checksums] false the metadata carries only the size, as when Drive omits checksums. */
  fun put(id: String, content: ByteArray, checksums: Boolean = true) {
    files[id] = content
    advertisedSize = content.size.toLong()
    if (checksums) withChecksums += id else withChecksums -= id
  }

  fun describe(id: String, content: ByteArray): SyncFile.Recognized {
    val digests = digestsOf(content)
    return SyncFile.Recognized(
        fileId = id,
        kind = SyncFileKind.Change,
        datasetId = checkNotNull(DatasetId.parse("dataset-1")),
        node = "0123456789abcdef",
        formatVersion = 1,
        sha256 = digests.sha256,
        contentHash = null,
        manifestSha256 = null,
        supersedes = emptyList(),
        size = digests.size,
        md5Checksum = digests.md5,
        sha256Checksum = digests.sha256,
    )
  }

  override suspend fun createEraseMarker(
      grant: DriveAccessGrant,
      id: String,
      data: EraseMarkerData,
  ): GoogleApiResult<SyncFile.EraseMarker> = unsupportedMarkerCreate()

  override suspend fun metadata(grant: DriveAccessGrant, id: String): GoogleApiResult<SyncFile?> {
    metadataCalls++
    metadataError?.let {
      return GoogleApiResult.Failure(it)
    }
    override?.let {
      return GoogleApiResult.Success(it, null)
    }
    val content = files[id] ?: return GoogleApiResult.Success(null, null)
    val recognized = describe(id, content)
    val file =
        if (id in withChecksums) recognized
        else recognized.copy(md5Checksum = null, sha256Checksum = null, size = advertisedSize)
    return GoogleApiResult.Success(file, null)
  }

  override suspend fun download(
      grant: DriveAccessGrant,
      id: String,
      maxBytes: Long,
  ): GoogleApiResult<ByteArray> {
    downloadCalls++
    downloadError?.let {
      return GoogleApiResult.Failure(it)
    }
    val content = files[id] ?: return GoogleApiResult.Failure(GoogleApiError.NotFound)
    return if (content.size > maxBytes) GoogleApiResult.Failure(GoogleApiError.InvalidResponse)
    else GoogleApiResult.Success(content, null)
  }

  override suspend fun delete(grant: DriveAccessGrant, id: String): GoogleApiResult<Unit> {
    deleteCalls++
    deleteError?.let {
      return GoogleApiResult.Failure(it)
    }
    files.remove(id)
    deleted += id
    return GoogleApiResult.Success(Unit, null)
  }

  override suspend fun list(grant: DriveAccessGrant): GoogleApiResult<Listing> =
      error("a verifier never lists")

  override suspend fun generateIds(
      grant: DriveAccessGrant,
      count: Int,
  ): GoogleApiResult<List<String>> = error("a verifier never generates IDs")

  override suspend fun create(
      grant: DriveAccessGrant,
      id: String,
      properties: SyncFileProperties,
      bytes: ByteArray,
  ): GoogleApiResult<SyncFile.Recognized> {
    createCalls++
    error("a verifier never creates")
  }
}
