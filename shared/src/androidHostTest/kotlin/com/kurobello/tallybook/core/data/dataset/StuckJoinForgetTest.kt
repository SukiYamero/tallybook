package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.InstallationIdRepository
import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.data.export.FakeLocalArtifacts
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

private val ACCOUNT_B = GoogleAccount("subject-B", "b@example.com", "B")
private val SUBJECT_A = TEST_GOOGLE_ACCOUNT.subject
private val SUBJECT_B = ACCOUNT_B.subject
private val FILES = targetFiles("base-1", bases = setOf("base-1"))
private const val POLL_ROUNDS = 500
private const val POLL_DELAY_MS = 10L

private object ForgetNode : InstallationIdRepository {
  override suspend fun nodeId(): DataOutcome<String> = DataOutcome.Success("node")
}

/**
 * The stuck-join entry of an account does not outlive the person's presence on this phone, however
 * the link ends: a sign-out, a switch, the guest erase, the sign-out an erasure owes. The direct
 * forget of a sign-out and the sweep that follows the link (at start and on every change, so a kill
 * or a failed write leaves nothing behind) each do it on their own.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class StuckJoinForgetTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()
  private val rigs = mutableListOf<UpdateRequiredLedgerRig>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("stuck-join-forget").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    rigs.forEach { it.close() }
    directory.deleteRecursively()
  }

  // The direct forget, with no sweep running.

  @Test
  fun `signing out drops the entry of the account that signed out without any observer`() =
      runTest {
        val rig = rig().remembering(SUBJECT_A, SUBJECT_B)
        val fixture = fixture()
        fixture.signedInAs(TEST_GOOGLE_ACCOUNT)
        val transitions = fixture.transitions(backgroundScope, stuckJoins = rig.ledger())

        transitions.signOut().await()

        assertFalse(rig.has(SUBJECT_A))
        assertTrue(
            rig.has(SUBJECT_B),
            "Another account's entry is not touched by the direct forget",
        )
      }

  // The sweep.

  @Test
  fun `a stale entry of an account that is not linked is swept at startup`() = runTest {
    val rig = rig().remembering(SUBJECT_A, SUBJECT_B)
    val fixture = fixture()
    fixture.signedInAs(TEST_GOOGLE_ACCOUNT)

    started(fixture, rig)

    awaitForgotten(rig, SUBJECT_B)
    assertTrue(rig.has(SUBJECT_A), "The linked account keeps its own")
  }

  @Test
  fun `every entry is swept at startup when the link is a guest`() = runTest {
    val rig = rig().remembering(SUBJECT_A, SUBJECT_B)
    val fixture = fixture()
    fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)

    started(fixture, rig)

    awaitForgotten(rig, SUBJECT_A)
    awaitForgotten(rig, SUBJECT_B)
  }

  @Test
  fun `switching to another account drops the entry of the previous one`() = runTest {
    val rig = rig().remembering(SUBJECT_A)
    val fixture = fixture()
    fixture.signedInAs(TEST_GOOGLE_ACCOUNT)
    started(fixture, rig)
    rig.ledger().remember(SUBJECT_B, TEST_GOOGLE_DATASET.id, FILES)

    fixture.links.state.value = DataOutcome.Success(AccountLink.Google(ACCOUNT_B))

    awaitForgotten(rig, SUBJECT_A)
    assertTrue(rig.has(SUBJECT_B), "The account switched to keeps its own")
  }

  @Test
  fun `staying signed in drops nothing`() = runTest {
    val rig = rig().remembering(SUBJECT_A)
    val fixture = fixture()
    fixture.signedInAs(TEST_GOOGLE_ACCOUNT)

    started(fixture, rig)
    advanceUntilIdle()

    assertTrue(rig.has(SUBJECT_A))
  }

  // Every way the link ends leaves no entry.

  @Test
  fun `the guest erase leaves no entry`() = runTest {
    val rig = rig().remembering(SUBJECT_A)
    val fixture = fixture()
    fixture.signedInAs(TEST_GOOGLE_ACCOUNT)
    started(fixture, rig)
    fixture.controller.close()
    val storage = AssociationStorage(fixture.controller, fixture.factory, ForgetNode, dispatcher())

    GuestDataWipe(storage, fixture.retained, { FakeLocalArtifacts() }, fixture.links).run()

    awaitForgotten(rig, SUBJECT_A)
  }

  @Test
  fun `the sign-out that a Google erasure owes leaves no entry`() = runTest {
    val rig = rig().remembering(SUBJECT_A)
    val fixture = fixture()
    fixture.linkGoogleWithRecord()
    started(fixture, rig)
    fixture.retained.clear(SUBJECT_A, ClearAuthority.ErasureCompleted)

    OwedSignOut(fixture.retained, fixture.links).finish()

    awaitForgotten(rig, SUBJECT_A)
  }

  @Test
  fun `the sign-out that an erase made elsewhere owes leaves no entry`() = runTest {
    val rig = rig().remembering(SUBJECT_A)
    val fixture = fixture()
    fixture.retained.set(
        RetainedRecord(
            TEST_GOOGLE_DATASET,
            GuestClaim.None,
            erasedElsewhere = ErasedElsewhereIntent("other phone"),
        )
    )
    fixture.links.state.value = DataOutcome.Success(AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    started(fixture, rig)
    fixture.retained.clear(SUBJECT_A, ClearAuthority.ErasedElsewhere)

    OwedSignOut(fixture.retained, fixture.links).finish()

    awaitForgotten(rig, SUBJECT_A)
  }

  @Test
  fun `a Google erasure that lands the link as a guest leaves no entry`() = runTest {
    val rig = rig().remembering(SUBJECT_A)
    val fixture = fixture()
    fixture.linkGoogleWithRecord()
    started(fixture, rig)

    fixture.retained.clear(SUBJECT_A, ClearAuthority.ErasureCompletedSilently)

    awaitForgotten(rig, SUBJECT_A)
  }

  private suspend fun UpdateRequiredLedgerRig.remembering(
      vararg subjects: String
  ): UpdateRequiredLedgerRig {
    subjects.forEach { ledger().remember(it, TEST_GOOGLE_DATASET.id, FILES) }
    return this
  }

  private fun TransitionsFixture.signedInAs(account: GoogleAccount) {
    retained.set(null)
    links.state.value = DataOutcome.Success(AccountLink.Google(account))
  }

  private fun TestScope.started(fixture: TransitionsFixture, rig: UpdateRequiredLedgerRig) {
    fixture.transitions(backgroundScope, stuckJoins = rig.ledger()).start()
    runCurrent()
  }

  // The DataStore finishes its write off the virtual clock.
  private suspend fun TestScope.awaitForgotten(rig: UpdateRequiredLedgerRig, subject: String) {
    repeat(POLL_ROUNDS) {
      advanceUntilIdle()
      if (!rig.has(subject)) return
      withContext(Dispatchers.Default) { delay(POLL_DELAY_MS) }
    }
    assertFalse(rig.has(subject), "The entry of $subject was not dropped")
  }

  private fun TestScope.dispatcher() = StandardTestDispatcher(testScheduler)

  private fun TestScope.fixture(): TransitionsFixture =
      TransitionsFixture(this, directory).also(fixtures::add)

  private fun TestScope.rig(): UpdateRequiredLedgerRig =
      rigs.firstOrNull() ?: UpdateRequiredLedgerRig(directory, this).also(rigs::add)
}
