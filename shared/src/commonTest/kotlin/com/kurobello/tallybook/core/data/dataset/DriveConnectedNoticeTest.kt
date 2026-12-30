package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.auth.TEST_GOOGLE_ACCOUNT
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.auth.GoogleAccount
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
internal class DriveConnectedNoticeTest {
  private val account = TEST_GOOGLE_ACCOUNT
  private val dataset = Dataset.Google(DatasetId.parse("dataset-a")!!, account.subject)
  private val link = MutableStateFlow<DataOutcome<AccountLink>>(guest())
  private val open = MutableStateFlow<Dataset?>(Dataset.Guest)
  private val transition = MutableStateFlow<TransitionState>(TransitionState.Idle(null))
  private val notice = DriveConnectedNotice(link, open, transition)
  private var shown = 0

  @Test
  fun waitsForTheAccountsDatasetToBeOpenWithNoTransitionRunning() = runTest {
    collect()
    notice.expect(account.subject)
    linkTo(account)
    assertEquals(0, shown, "the guest data on screen is not backed up")

    transition.value = TransitionState.Working(TransitionKind.AssociationMove)
    open.value = dataset
    runCurrent()
    assertEquals(0, shown)

    transition.value = TransitionState.Idle(null)
    runCurrent()
    assertEquals(1, shown)
  }

  @Test
  fun aFailedMoveStaysQuietUntilARetryOpensTheDataset() = runTest {
    collect()
    notice.expect(account.subject)
    linkTo(account)

    transition.value = TransitionState.Failed(TransitionKind.AssociationMove) {}
    runCurrent()
    assertEquals(0, shown)

    transition.value = TransitionState.Working(TransitionKind.AssociationMove)
    open.value = dataset
    transition.value = TransitionState.Idle(null)
    runCurrent()
    assertEquals(1, shown)
  }

  @Test
  fun isShownOnceAndNeverWithoutBeingExpected() = runTest {
    collect()
    linkTo(account)
    open.value = dataset
    runCurrent()
    assertEquals(0, shown, "a reconnect or a restart expects nothing")

    notice.expect(account.subject)
    runCurrent()
    open.value = Dataset.Guest
    open.value = dataset
    runCurrent()

    assertEquals(1, shown)
  }

  @Test
  fun aSignOutDisarmsIt() = runTest {
    collect()
    notice.expect(account.subject)
    linkTo(account)

    link.value = DataOutcome.Success(AccountLink.Undecided)
    runCurrent()
    linkTo(account)
    open.value = dataset
    runCurrent()

    assertEquals(0, shown)
  }

  @Test
  fun aLinkToAnotherAccountDisarmsIt() = runTest {
    collect()
    notice.expect(account.subject)
    linkTo(account)

    linkTo(GoogleAccount("subject-B", "b@example.com", null))
    linkTo(account)
    open.value = dataset
    runCurrent()

    assertEquals(0, shown)
  }

  @Test
  fun isDeliveredToACollectorThatArrivesAfterTheDatasetOpened() = runTest {
    notice.expect(account.subject)
    linkTo(account)
    open.value = dataset

    collect()

    assertEquals(1, shown)
  }

  private fun TestScope.collect() {
    backgroundScope.launch { notice.due.collect { shown++ } }
    runCurrent()
  }

  private fun TestScope.linkTo(target: GoogleAccount) {
    link.value = DataOutcome.Success(AccountLink.Google(target))
    runCurrent()
  }

  private fun guest(): DataOutcome<AccountLink> = DataOutcome.Success(AccountLink.Guest)
}
