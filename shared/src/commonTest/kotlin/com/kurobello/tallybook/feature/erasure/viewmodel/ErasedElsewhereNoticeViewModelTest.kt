package com.kurobello.tallybook.feature.erasure.viewmodel

import com.kurobello.tallybook.core.data.dataset.ErasedElsewhereNotice
import com.kurobello.tallybook.core.data.dataset.FakeRetainedDatasetRepository
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
internal class ErasedElsewhereNoticeViewModelTest {

  @Test
  fun aNoticeWithADeviceShowsItsName() = runTest {
    val retained = FakeRetainedDatasetRepository()
    retained.pendingNotice = ErasedElsewhereNotice("Pixel 8")

    assertEquals(NoticeUiState("Pixel 8"), viewModel(retained).uiState.value)
  }

  @Test
  fun aNoticeWithoutADeviceHasNoName() = runTest {
    val retained = FakeRetainedDatasetRepository()
    retained.pendingNotice = ErasedElsewhereNotice(null)

    assertEquals(NoticeUiState(null), viewModel(retained).uiState.value)
  }

  @Test
  fun noNoticeShowsNothing() = runTest {
    assertNull(viewModel(FakeRetainedDatasetRepository()).uiState.value)
  }

  @Test
  fun aFailedReadShowsNothing() = runTest {
    val retained = FakeRetainedDatasetRepository()
    retained.failNoticeRead()

    assertNull(viewModel(retained).uiState.value)
  }

  @Test
  fun understoodAcknowledgesOnceAndClearsTheState() = runTest {
    val retained = FakeRetainedDatasetRepository()
    retained.pendingNotice = ErasedElsewhereNotice("Pixel 8")
    val viewModel = viewModel(retained)

    viewModel.onUnderstood()
    runCurrent()

    assertEquals(1, retained.acknowledgeErasedElsewhereCalls)
    assertNull(viewModel.uiState.value)
  }

  @Test
  fun twoQuickTapsAcknowledgeOnce() = runTest {
    val retained = FakeRetainedDatasetRepository()
    retained.pendingNotice = ErasedElsewhereNotice("Pixel 8")
    val viewModel = viewModel(retained)

    viewModel.onUnderstood()
    viewModel.onUnderstood()
    runCurrent()

    assertEquals(1, retained.acknowledgeErasedElsewhereCalls)
  }

  @Test
  fun aFailedAcknowledgeKeepsTheDialogForAnotherTap() = runTest {
    val retained = FakeRetainedDatasetRepository()
    retained.pendingNotice = ErasedElsewhereNotice("Pixel 8")
    retained.failAcknowledgeErasedElsewhere = true
    val viewModel = viewModel(retained)

    viewModel.onUnderstood()
    runCurrent()
    assertEquals(NoticeUiState("Pixel 8"), viewModel.uiState.value)

    retained.failAcknowledgeErasedElsewhere = false
    viewModel.onUnderstood()
    runCurrent()
    assertEquals(2, retained.acknowledgeErasedElsewhereCalls)
    assertNull(viewModel.uiState.value)
  }

  @Test
  fun theNameStaysOutOfTheStringForm() {
    assertFalse("Pixel" in NoticeUiState("Pixel 8").toString())
  }

  private fun TestScope.viewModel(retained: FakeRetainedDatasetRepository) =
      ErasedElsewhereNoticeViewModel(retained, backgroundScope).also {
        backgroundScope.launch { it.uiState.collect {} }
        runCurrent()
      }
}
