package com.kurobello.tallybook.feature.sync.viewmodel

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.LocalEraseRefusal
import com.kurobello.tallybook.core.data.dataset.LocalEraseResult
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private class FakeBackupsMissingGateway : BackupsMissingGateway {
  override val status = MutableStateFlow<SyncStatus?>(SyncStatus.BackupsMissing)
  override val transition = MutableStateFlow<TransitionState>(TransitionState.Idle(null))
  var backUpAgainCalls = 0
  var eraseCalls = 0
  var eraseResult: LocalEraseResult = LocalEraseResult.Erased

  override suspend fun backUpAgain() {
    backUpAgainCalls++
  }

  override fun erase(): Deferred<LocalEraseResult?> {
    eraseCalls++
    return CompletableDeferred(eraseResult)
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
class BackupsMissingViewModelTest {
  private val gateway = FakeBackupsMissingGateway()
  private val foreground = AppForeground().apply { set(true) }

  private fun TestScope.viewModel() =
      BackupsMissingViewModel(gateway, foreground, backgroundScope).also { runCurrent() }

  private fun TestScope.uiOf(viewModel: BackupsMissingViewModel): BackupsMissingUiState {
    runCurrent()
    return viewModel.uiState.value
  }

  private fun TestScope.report(status: SyncStatus?) {
    gateway.status.value = status
    runCurrent()
  }

  private fun TestScope.setForeground(value: Boolean) {
    foreground.set(value)
    runCurrent()
  }

  @Test
  fun `missing backups open the choice and expose the entry`() = runTest {
    val viewModel = viewModel()

    val state = uiOf(viewModel)
    assertEquals(BackupsMissingStep.Choice, state.step)
    assertTrue(state.isSheetVisible)
    assertFalse(state.isConfirmingErase)
    assertTrue(viewModel.isAvailable.value)
  }

  @Test
  fun `a dataset whose backups are present shows nothing`() = runTest {
    gateway.status.value = SyncStatus.UpToDate(Instant.fromEpochSeconds(1))
    val viewModel = viewModel()

    assertNull(uiOf(viewModel).step)
    assertFalse(viewModel.isAvailable.value)
    viewModel.onOpen()
    assertNull(uiOf(viewModel).step)
  }

  @Test
  fun `no open Google session shows nothing`() = runTest {
    gateway.status.value = null
    val viewModel = viewModel()

    assertNull(uiOf(viewModel).step)
    assertFalse(viewModel.isAvailable.value)
  }

  @Test
  fun `No por ahora closes the sheet and changes nothing else`() = runTest {
    val viewModel = viewModel()

    viewModel.onNotNow()

    assertNull(uiOf(viewModel).step)
    assertTrue(viewModel.isAvailable.value)
    assertEquals(0, gateway.backUpAgainCalls)
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `the choice shows once per foreground even while the status flickers`() = runTest {
    val viewModel = viewModel()
    viewModel.onNotNow()

    // A foreground cycle clears the pause, lists again and confirms the pause once more.
    report(SyncStatus.BackingUp)
    report(SyncStatus.BackupsMissing)

    assertNull(uiOf(viewModel).step)
    assertTrue(viewModel.isAvailable.value)

    setForeground(false)
    setForeground(true)

    assertEquals(BackupsMissingStep.Choice, uiOf(viewModel).step)
  }

  @Test
  fun `an inconclusive cycle neither closes the sheet nor forgets the pause`() = runTest {
    val viewModel = viewModel()

    report(SyncStatus.BackingUp)
    report(SyncStatus.Offline)
    report(SyncStatus.Failed("transient", retryable = true))

    assertEquals(BackupsMissingStep.Choice, uiOf(viewModel).step)
    assertTrue(viewModel.isAvailable.value)
  }

  @Test
  fun `backups that reappear close the sheet and clear the entry`() = runTest {
    val viewModel = viewModel()

    report(SyncStatus.UpToDate(Instant.fromEpochSeconds(1)))

    assertNull(uiOf(viewModel).step)
    assertFalse(viewModel.isAvailable.value)
  }

  @Test
  fun `a pause found while in the background shows at the next foreground`() = runTest {
    foreground.set(false)
    gateway.status.value = SyncStatus.Pending
    val viewModel = viewModel()

    report(SyncStatus.BackupsMissing)
    assertNull(uiOf(viewModel).step)
    assertTrue(viewModel.isAvailable.value)

    setForeground(true)

    assertEquals(BackupsMissingStep.Choice, uiOf(viewModel).step)
  }

  @Test
  fun `a pause that appears while in the foreground shows once`() = runTest {
    gateway.status.value = SyncStatus.Pending
    val viewModel = viewModel()
    assertNull(uiOf(viewModel).step)

    report(SyncStatus.BackupsMissing)

    assertEquals(BackupsMissingStep.Choice, uiOf(viewModel).step)
  }

  @Test
  fun `the entry reopens the choice on demand`() = runTest {
    val viewModel = viewModel()
    viewModel.onNotNow()

    viewModel.onOpen()

    assertEquals(BackupsMissingStep.Choice, uiOf(viewModel).step)
  }

  @Test
  fun `Volver a respaldar closes the sheet and asks the coordinator once`() = runTest {
    val viewModel = viewModel()

    viewModel.onBackUpAgain()
    viewModel.onBackUpAgain()
    runCurrent()

    assertNull(uiOf(viewModel).step)
    assertEquals(1, gateway.backUpAgainCalls)
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `Borrar asks a second question and erases nothing yet`() = runTest {
    val viewModel = viewModel()

    viewModel.onAskErase()

    val state = uiOf(viewModel)
    assertEquals(BackupsMissingStep.ConfirmErase, state.step)
    assertTrue(state.isConfirmingErase)
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `cancelling the second question changes nothing`() = runTest {
    val viewModel = viewModel()
    viewModel.onAskErase()

    viewModel.onCancelErase()

    assertEquals(BackupsMissingStep.Choice, uiOf(viewModel).step)
    assertFalse(uiOf(viewModel).isConfirmingErase)
    assertTrue(viewModel.isAvailable.value)
    assertEquals(0, gateway.eraseCalls)
    assertEquals(0, gateway.backUpAgainCalls)
  }

  @Test
  fun `confirming the second question erases once and closes the sheet`() = runTest {
    val viewModel = viewModel()
    viewModel.onAskErase()

    viewModel.onConfirmErase()
    viewModel.onConfirmErase()

    assertNull(uiOf(viewModel).step)
    assertEquals(1, gateway.eraseCalls)
    assertEquals(0, gateway.backUpAgainCalls)
  }

  @Test
  fun `each refusal keeps the choice open and names its own reason`() = runTest {
    LocalEraseRefusal.entries.forEach { reason ->
      gateway.eraseResult = LocalEraseResult.Refused(reason)
      val viewModel = viewModel()
      viewModel.onAskErase()

      viewModel.onConfirmErase()

      val state = uiOf(viewModel)
      assertEquals(BackupsMissingStep.Choice, state.step)
      assertEquals(reason, state.eraseRefusal)

      viewModel.onNotNow()
      assertNull(uiOf(viewModel).eraseRefusal)
    }
  }

  @Test
  fun `erasing is impossible without the second question`() = runTest {
    val viewModel = viewModel()

    viewModel.onConfirmErase()

    assertEquals(BackupsMissingStep.Choice, uiOf(viewModel).step)
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `a running transition hides the sheet and ignores every action`() = runTest {
    val viewModel = viewModel()
    gateway.transition.value = TransitionState.Working(TransitionKind.EraseGoogleData)
    runCurrent()

    val state = uiOf(viewModel)
    assertTrue(state.isWorking)
    assertFalse(state.isSheetVisible)
    viewModel.onBackUpAgain()
    viewModel.onAskErase()
    viewModel.onNotNow()
    runCurrent()

    assertEquals(BackupsMissingStep.Choice, uiOf(viewModel).step)
    assertEquals(0, gateway.backUpAgainCalls)
    assertEquals(0, gateway.eraseCalls)
  }

  @Test
  fun `the session closing for an erase clears the entry`() = runTest {
    val viewModel = viewModel()
    viewModel.onAskErase()
    viewModel.onConfirmErase()

    report(null)

    assertNull(uiOf(viewModel).step)
    assertFalse(viewModel.isAvailable.value)
  }
}
