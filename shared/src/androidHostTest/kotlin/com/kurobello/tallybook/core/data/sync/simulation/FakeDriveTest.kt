package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiError
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.test.runTest

class FakeDriveTest {
  private val grant = DriveAccessGrant("token", GoogleScopes.driveAccess)
  private val now = Instant.fromEpochMilliseconds(1_767_261_600_500)
  private val drive = FakeDrive(Random(1)) { now }

  private fun properties(kind: SyncFileKind = SyncFileKind.Change) =
      SyncFileProperties(
          kind = kind,
          datasetId = checkNotNull(DatasetId.parse("dataset-1")),
          node = SIM_NODE,
          formatVersion = 1,
          sha256 = "0".repeat(64),
          contentHash = null,
          manifestSha256 = null,
          supersedes = emptyList(),
      )

  private suspend fun create(id: String, bytes: ByteArray = id.encodeToByteArray()) =
      drive.create(grant, id, properties(), bytes)

  private suspend fun listed(): List<String> =
      (drive.list(grant) as GoogleApiResult.Success).value.files.map {
        (it as SyncFile.Recognized).fileId
      }

  @Test
  fun `a created file is audited and a second create of its id conflicts`() = runTest {
    assertIs<GoogleApiResult.Success<*>>(create("a"))

    assertEquals(GoogleApiResult.Failure(GoogleApiError.Conflict), create("a"))
    assertEquals(listOf("a"), drive.audit.map { (it as DriveEvent.Created).id })
  }

  @Test
  fun `a new file appears after as many listings as the lag says`() = runTest {
    drive.createLag = 2
    create("a")

    assertEquals(emptyList(), listed())
    assertEquals(emptyList(), listed())
    assertEquals(listOf("a"), listed())
    assertTrue(drive.hasFile("a"), "Drive has the file all along; only listings lag")
  }

  @Test
  fun `a deleted file answers 404 at once and keeps listing for the lag`() = runTest {
    create("a")
    drive.deleteLag = 1

    drive.delete(grant, "a")

    assertEquals(GoogleApiResult.Failure(GoogleApiError.NotFound), drive.download(grant, "a", 100))
    assertNull((drive.metadata(grant, "a") as GoogleApiResult.Success).value)
    assertEquals(listOf("a"), listed())
    assertEquals(emptyList(), listed())
    assertIs<DriveEvent.Deleted>(drive.audit.last())
  }

  @Test
  fun `deleting a file that is gone succeeds and is not audited twice`() = runTest {
    create("a")
    drive.delete(grant, "a")
    drive.delete(grant, "a")

    assertEquals(2, drive.audit.size)
    assertEquals(2, drive.calls.count { it.startsWith("delete") })
  }

  @Test
  fun `a fault fails the next call of its operation once and leaves Drive as it was`() = runTest {
    drive.failNext(DriveOp.Create, DriveFault.Fail(GoogleApiError.Transient))

    assertEquals(GoogleApiResult.Failure(GoogleApiError.Transient), create("a"))
    assertEquals(false, drive.hasFile("a"))
    assertIs<GoogleApiResult.Success<*>>(create("a"))
  }

  @Test
  fun `a timeout after success applies the create and reports a network error`() = runTest {
    drive.failNext(DriveOp.Create, DriveFault.TimeoutAfterEffect)

    assertEquals(GoogleApiResult.Failure(GoogleApiError.Network), create("a"))
    assertTrue(drive.hasFile("a"))
    assertEquals(1, drive.audit.size)
  }

  @Test
  fun `a corrupt upload stores other bytes and describes them`() = runTest {
    drive.failNext(DriveOp.Create, DriveFault.CorruptUpload)
    val sent = byteArrayOf(1, 2, 3)

    val created = (create("a", sent) as GoogleApiResult.Success).value

    assertEquals(4L, created.size)
    assertTrue((drive.audit.single() as DriveEvent.Created).corrupted)
  }

  @Test
  fun `the checksum mode picks what a response carries`() = runTest {
    val expectations =
        mapOf(
            ChecksumMode.Md5AndSize to (true to false),
            ChecksumMode.Sha256AndSize to (false to true),
            ChecksumMode.SizeOnly to (false to false),
        )
    expectations.forEach { (mode, expected) ->
      drive.checksums = mode
      val file = (create("file-$mode") as GoogleApiResult.Success).value
      assertEquals(expected, (file.md5Checksum != null) to (file.sha256Checksum != null), "$mode")
      assertNotNull(file.size)
    }
  }

  @Test
  fun `responses carry Google's time truncated to seconds, unless the header is off`() = runTest {
    val withDate = drive.list(grant) as GoogleApiResult.Success
    drive.sendsDate = false
    val without = drive.list(grant) as GoogleApiResult.Success

    assertEquals(Instant.fromEpochSeconds(1_767_261_600), withDate.value.serverTime)
    assertEquals(withDate.value.serverTime, withDate.serverTime)
    assertNull(without.value.serverTime)
    assertEquals(500.milliseconds, now - Instant.fromEpochSeconds(1_767_261_600))
  }

  @Test
  fun `a network that is down fails every call and a full Drive fails every create`() = runTest {
    drive.down = true
    assertEquals(GoogleApiResult.Failure(GoogleApiError.Network), drive.list(grant))
    assertEquals(GoogleApiResult.Failure(GoogleApiError.Network), create("a"))

    drive.down = false
    drive.full = true
    assertEquals(GoogleApiResult.Failure(GoogleApiError.StorageFull), create("a"))
    assertIs<GoogleApiResult.Success<*>>(drive.list(grant))
  }

  @Test
  fun `chaos with the same seed fails the same calls`() = runTest {
    suspend fun outcomes(seed: Long): List<Boolean> {
      val chaotic = FakeDrive(Random(seed)) { now }
      chaotic.chaosRate = 0.5
      return buildList { repeat(30) { add(chaotic.list(grant) is GoogleApiResult.Success) } }
    }

    val first = outcomes(5)

    assertEquals(first, outcomes(5))
    assertTrue(false in first && true in first)
  }
}
