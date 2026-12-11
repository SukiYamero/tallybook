package com.kurobello.tallybook.feature.guesterase

import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseEffect
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseUiState
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseViewModel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class GuestEraseViewModelTest {
  private val started = mutableListOf<CompletableDeferred<Unit?>>()

  private fun TestScope.viewModel() =
      GuestEraseViewModel(
          erase = { CompletableDeferred<Unit?>().also { started += it } },
          scope = backgroundScope,
      )

  @Test
  fun confirmingStartsTheEraseOncePerTapAndAnExtraTapIsIgnored() = runTest {
    val vm = viewModel()
    vm.onOpenGuestErase()
    assertEquals(GuestEraseUiState(isConfirming = true), vm.uiState.value)

    vm.onConfirm()
    vm.onConfirm()
    runCurrent()

    assertEquals(1, started.size)
    assertEquals(GuestEraseUiState(isConfirming = true, isErasing = true), vm.uiState.value)
  }

  @Test
  fun whileItRunsTheDialogCannotBeDismissedOrReopened() = runTest {
    val vm = viewModel()
    vm.onOpenGuestErase()
    vm.onConfirm()

    vm.onDismiss()
    vm.onOpenGuestErase()
    vm.onConfirm()
    runCurrent()

    assertEquals(1, started.size)
    assertEquals(GuestEraseUiState(isConfirming = true, isErasing = true), vm.uiState.value)
  }

  @Test
  fun cancellingOrConfirmingWithNoDialogErasesNothing() = runTest {
    val vm = viewModel()

    vm.onConfirm()
    vm.onOpenGuestErase()
    vm.onDismiss()
    vm.onConfirm()
    runCurrent()

    assertEquals(0, started.size)
    assertEquals(GuestEraseUiState(), vm.uiState.value)
  }

  @Test
  fun successClosesTheDialog() = runTest {
    val vm = viewModel()
    vm.onOpenGuestErase()
    vm.onConfirm()
    runCurrent()

    started.single().complete(Unit)
    runCurrent()

    assertEquals(GuestEraseUiState(), vm.uiState.value)
  }

  @Test
  fun aFailureKeepsTheDialogOpenReEnablesItAndReportsOnce() = runTest {
    val vm = viewModel()
    val reported = mutableListOf<GuestEraseEffect>()
    backgroundScope.launch { vm.effects.collect { reported += it } }
    vm.onOpenGuestErase()
    vm.onConfirm()
    runCurrent()

    started.single().complete(null)
    runCurrent()

    assertEquals(GuestEraseUiState(isConfirming = true, isErasing = false), vm.uiState.value)
    assertEquals(listOf<GuestEraseEffect>(GuestEraseEffect.Failed), reported)
    runCurrent()
    assertEquals(1, reported.size)

    vm.onConfirm()
    runCurrent()
    assertEquals(2, started.size)
    assertTrue(vm.uiState.value.isErasing)
  }

  @Test
  fun theFailureMessageWaitsForACollectorInsteadOfBeingLost() = runTest {
    val vm = viewModel()
    vm.onOpenGuestErase()
    vm.onConfirm()
    runCurrent()
    started.single().complete(null)
    runCurrent()

    assertEquals(GuestEraseEffect.Failed, vm.effects.first())
  }
}
