package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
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
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext

private val ACCOUNT_B = GoogleAccount("subject-B", "b@example.com", "B")
private val SUBJECT_A = TEST_GOOGLE_ACCOUNT.subject
private val FILES = setOf("base-1")
private const val POLL_ROUNDS = 500
private const val POLL_DELAY_MS = 10L

/**
 * The stuck-join entry of an account does not outlive the person's presence on this phone: signing
 * out and switching to another account both drop it, so no Drive IDs stay pinned to a gone account.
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

  @Test
  fun `signing out drops the entry of the account that signed out`() = runTest {
    val rig = rig()
    rig.ledger().remember(SUBJECT_A, TEST_GOOGLE_DATASET.id, FILES)
    rig.ledger().remember(ACCOUNT_B.subject, TEST_GOOGLE_DATASET.id, FILES)
    val transitions = started(rig, signedInAs = AccountLink.Google(TEST_GOOGLE_ACCOUNT))

    transitions.signOut().await()
    advanceUntilIdle()

    assertFalse(rig.has(SUBJECT_A))
    assertTrue(rig.has(ACCOUNT_B.subject), "Another account's entry is not touched")
  }

  @Test
  fun `switching to another account drops the entry of the previous one`() = runTest {
    val rig = rig()
    rig.ledger().remember(SUBJECT_A, TEST_GOOGLE_DATASET.id, FILES)
    rig.ledger().remember(ACCOUNT_B.subject, TEST_GOOGLE_DATASET.id, FILES)
    val fixture = fixture()
    started(rig, signedInAs = AccountLink.Google(TEST_GOOGLE_ACCOUNT), fixture)

    fixture.links.state.value = DataOutcome.Success(AccountLink.Google(ACCOUNT_B))

    awaitForgotten(rig, SUBJECT_A)
    assertFalse(rig.has(SUBJECT_A))
    assertTrue(rig.has(ACCOUNT_B.subject), "The account switched to keeps its own")
  }

  @Test
  fun `staying signed in drops nothing`() = runTest {
    val rig = rig()
    rig.ledger().remember(SUBJECT_A, TEST_GOOGLE_DATASET.id, FILES)

    started(rig, signedInAs = AccountLink.Google(TEST_GOOGLE_ACCOUNT))
    advanceUntilIdle()

    assertTrue(rig.has(SUBJECT_A))
  }

  // The DataStore finishes its write off the virtual clock.
  private suspend fun TestScope.awaitForgotten(rig: UpdateRequiredLedgerRig, subject: String) {
    repeat(POLL_ROUNDS) {
      advanceUntilIdle()
      if (!rig.has(subject)) return
      withContext(Dispatchers.Default) { delay(POLL_DELAY_MS) }
    }
  }

  private fun TestScope.fixture(): TransitionsFixture =
      TransitionsFixture(this, directory).also(fixtures::add)

  private fun TestScope.rig(): UpdateRequiredLedgerRig =
      rigs.firstOrNull() ?: UpdateRequiredLedgerRig(directory, this).also(rigs::add)

  private fun TestScope.started(
      rig: UpdateRequiredLedgerRig,
      signedInAs: AccountLink,
      fixture: TransitionsFixture = fixture(),
  ): DatasetTransitions {
    fixture.retained.set(null)
    fixture.links.state.value = DataOutcome.Success(signedInAs)
    val transitions = fixture.transitions(backgroundScope, stuckJoins = rig.ledger())
    transitions.start()
    runCurrent()
    return transitions
  }
}
