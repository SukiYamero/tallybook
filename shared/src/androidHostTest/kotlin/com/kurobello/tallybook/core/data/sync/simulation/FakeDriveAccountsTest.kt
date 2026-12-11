package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.sync.SyncFileProperties
import com.kurobello.tallybook.core.model.auth.DriveAccessGrant
import com.kurobello.tallybook.core.model.auth.GoogleScopes
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.SyncFile
import com.kurobello.tallybook.core.model.sync.SyncFileKind
import com.kurobello.tallybook.core.network.google.GoogleApiResult
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/** Each account of a [FakeDrive] has its own folder, reached only through its own token. */
@OptIn(ExperimentalCoroutinesApi::class)
class FakeDriveAccountsTest {
  private val drive = FakeDrive(Random(1)) { Instant.fromEpochMilliseconds(1_767_261_600_500) }
  private val tokens = SimAccounts()
  private val grantA = tokens.grantFor(SIM_ACCOUNT_A)
  private val grantB = tokens.grantFor(SIM_ACCOUNT_B)
  private val unnamed = DriveAccessGrant("a-test-token", GoogleScopes.driveAccess)

  private fun properties() =
      SyncFileProperties(
          kind = SyncFileKind.Change,
          datasetId = checkNotNull(DatasetId.parse("dataset-1")),
          node = SIM_NODE,
          formatVersion = 1,
          sha256 = "0".repeat(64),
          contentHash = null,
          manifestSha256 = null,
          supersedes = emptyList(),
      )

  private suspend fun create(grant: DriveAccessGrant, id: String) =
      drive.create(grant, id, properties(), id.encodeToByteArray())

  private suspend fun listed(grant: DriveAccessGrant): List<String> =
      (drive.list(grant) as GoogleApiResult.Success).value.files.map {
        (it as SyncFile.Recognized).fileId
      }

  @Test
  fun `a token reaches only the folder of its own account`() = runTest {
    create(grantA, "a-file")
    create(grantB, "b-file")

    assertEquals(listOf("a-file"), listed(grantA))
    assertEquals(listOf("b-file"), listed(grantB))
    assertEquals(setOf("a-file"), drive.account(SIM_ACCOUNT_A.subject).files.keys)
    assertEquals(setOf("b-file"), drive.account(SIM_ACCOUNT_B.subject).files.keys)

    drive.delete(grantB, "a-file")

    assertTrue(drive.account(SIM_ACCOUNT_A.subject).hasFile("a-file"), "B deleted A's file")
    assertEquals(
        listOf("create:a-file:change", "list"),
        drive.account(SIM_ACCOUNT_A.subject).calls,
    )
    assertEquals(
        listOf("create:b-file:change", "list", "delete:a-file"),
        drive.account(SIM_ACCOUNT_B.subject).calls,
    )
    assertEquals(1, drive.account(SIM_ACCOUNT_A.subject).audit.size)
    assertEquals(1, drive.account(SIM_ACCOUNT_B.subject).audit.size)
  }

  @Test
  fun `a token that names no account lands in the first account's folder`() = runTest {
    create(unnamed, "by-hand")

    assertEquals(setOf("by-hand"), drive.account(SIM_ACCOUNT_A.subject).files.keys)
    assertEquals(setOf("by-hand"), drive.files.keys)
    assertTrue(drive.account(SIM_ACCOUNT_B.subject).files.isEmpty())
  }

  @Test
  fun `a deleted file keeps showing only in the listings of its own account`() = runTest {
    drive.deleteLag = 1
    create(grantA, "a-file")
    create(grantB, "b-file")

    drive.delete(grantA, "a-file")

    assertEquals(listOf("b-file"), listed(grantB))
    assertEquals(listOf("a-file"), listed(grantA))
    assertEquals(emptyList(), listed(grantA))
  }

  @Test
  fun `a held create lands late even when its caller was cancelled`() = runTest {
    val held = drive.view(0).holdNextCreate()
    val caller = launch { create(grantA, "late") }
    runCurrent()
    assertTrue(held.isSent)
    assertFalse(drive.account(SIM_ACCOUNT_A.subject).hasFile("late"))

    caller.cancel()
    runCurrent()
    held.release()

    assertTrue(drive.account(SIM_ACCOUNT_A.subject).hasFile("late"))
    assertEquals(1, drive.account(SIM_ACCOUNT_A.subject).audit.size)
  }

  @Test
  fun `a held create that is released while its caller waits answers it once`() = runTest {
    val held = drive.view(0).holdNextCreate()
    var answer: GoogleApiResult<*>? = null
    launch { answer = create(grantA, "now") }
    runCurrent()

    held.release()
    runCurrent()

    assertIs<GoogleApiResult.Success<*>>(answer)
    assertEquals(1, drive.account(SIM_ACCOUNT_A.subject).audit.size)
  }
}
