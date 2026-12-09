package com.kurobello.tallybook

import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.TransitionsFixture
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class AppStartupViewModelTest {
  private lateinit var directory: File
  private val fixtures = mutableListOf<TransitionsFixture>()

  @BeforeTest
  fun setUp() {
    directory = Files.createTempDirectory("startup").toFile()
  }

  @AfterTest
  fun tearDown() {
    fixtures.forEach(TransitionsFixture::close)
    directory.deleteRecursively()
  }

  @Test
  fun `shows loading until a session is open and then its key`() = runTest {
    val fixture = fixture()
    val viewModel = viewModel(fixture, backgroundScope)
    runCurrent()
    assertEquals(AppStartupUiState.Initializing, viewModel.uiState.value)

    val session = fixture.openGuest()
    runCurrent()

    assertEquals(AppStartupUiState.Ready(session.key), viewModel.uiState.value)
  }

  @Test
  fun `first launch shows onboarding until a choice is recorded`() = runTest {
    val fixture = fixture()
    fixture.links.state.value = DataOutcome.Success(AccountLink.Undecided)
    val viewModel = viewModel(fixture, backgroundScope)
    fixture.openGuest()

    runCurrent()
    assertEquals(AppStartupUiState.Onboarding, viewModel.uiState.value)

    fixture.links.continueAsGuest()
    runCurrent()
    assertIs<AppStartupUiState.Ready>(viewModel.uiState.value)
  }

  @Test
  fun `onboarding is skipped when Google is unavailable or the link is unreadable`() = runTest {
    val unsupported = fixture(googleAvailable = false)
    unsupported.links.state.value = DataOutcome.Success(AccountLink.Undecided)
    val unreadable = fixture()
    unreadable.links.state.value = DataOutcome.Failure(DataError.Local(IllegalStateException()))
    val first = viewModel(unsupported, backgroundScope)
    val second = viewModel(unreadable, backgroundScope)
    unsupported.openGuest()
    unreadable.openGuest()

    runCurrent()

    assertIs<AppStartupUiState.Ready>(first.uiState.value)
    assertIs<AppStartupUiState.Ready>(second.uiState.value)
  }

  @Test
  fun `an epoch bump publishes the new key and a closing session shows loading`() = runTest {
    val fixture = fixture()
    val viewModel = viewModel(fixture, backgroundScope)
    val first = fixture.openGuest()
    runCurrent()

    val bumped = assertIs<DataOutcome.Success<DatasetSession>>(fixture.controller.bumpEpoch()).data
    runCurrent()
    assertEquals(AppStartupUiState.Ready(bumped.key), viewModel.uiState.value)

    fixture.controller.attachShell(bumped.key)
    val closing = launch { fixture.controller.close() }
    runCurrent()
    assertEquals(AppStartupUiState.Initializing, viewModel.uiState.value)
    fixture.controller.releaseShell(bumped.key)
    runCurrent()
    closing.join()
    assertEquals(ActiveDataset.None, fixture.controller.active.value)
    assertNotEquals(first.key, bumped.key)
  }

  private fun TestScope.fixture(googleAvailable: Boolean = true): TransitionsFixture =
      TransitionsFixture(this, directory, googleAvailable = googleAvailable).also(fixtures::add)

  private fun viewModel(fixture: TransitionsFixture, scope: CoroutineScope) =
      AppStartupViewModel(fixture.controller, fixture.links, scope)

  private suspend fun TransitionsFixture.openGuest(): DatasetSession =
      assertIs<DataOutcome.Success<DatasetSession>>(
              controller.open(Dataset.Guest, DatasetAccess.Linked)
          )
          .data
}
