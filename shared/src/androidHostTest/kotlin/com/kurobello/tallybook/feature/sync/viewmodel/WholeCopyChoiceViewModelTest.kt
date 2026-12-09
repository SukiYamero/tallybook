package com.kurobello.tallybook.feature.sync.viewmodel

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.sync.choice.ChoicePreview
import com.kurobello.tallybook.core.data.sync.choice.ChoicePreviewResult
import com.kurobello.tallybook.core.data.sync.choice.ChoiceResult
import com.kurobello.tallybook.core.data.sync.choice.CopyPreview
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.model.sync.SyncStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val NOW = Instant.parse("2026-12-09T12:00:00Z")

private fun samplePreview(drive: CopyPreview? = driveCopy()) =
    ChoicePreview(
        account = "person@example.com",
        thisPhone =
            CopyPreview(
                capturedAt = NOW,
                sourceDevice = null,
                counts = AssociationCounts(movimientos = 12, cuentas = 2, categorias = 5),
                currencies = setOf(Moneda.USD, Moneda.COP),
            ),
        drive = drive,
        blocking = 1,
    )

private fun driveCopy() =
    CopyPreview(
        capturedAt = NOW - 3.hours,
        sourceDevice = "····ab12",
        counts = AssociationCounts(movimientos = 7, cuentas = 1, categorias = 4),
        currencies = setOf(Moneda.COP),
    )

private class FakeChoiceGateway : WholeCopyChoiceGateway {
  override val status = MutableStateFlow<SyncStatus?>(SyncStatus.ChoiceRequired)
  override val transition = MutableStateFlow<TransitionState>(TransitionState.Idle(null))
  var previewResult: ChoicePreviewResult = ChoicePreviewResult.Loaded(samplePreview())
  var keepResult: ChoiceResult = ChoiceResult.Done
  var useResult: ChoiceResult = ChoiceResult.Done
  var hold: CompletableDeferred<Unit>? = null
  var previews = 0
  var keeps = 0
  var uses = 0

  override suspend fun preview(): ChoicePreviewResult {
    previews++
    return previewResult
  }

  override suspend fun keepThisPhone(): ChoiceResult {
    keeps++
    hold?.await()
    return keepResult
  }

  override suspend fun useDriveCopy(): ChoiceResult {
    uses++
    hold?.await()
    return useResult
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
class WholeCopyChoiceViewModelTest {
  private val gateway = FakeChoiceGateway()
  private val foreground = AppForeground().apply { set(true) }

  private fun TestScope.viewModel() =
      WholeCopyChoiceViewModel(gateway, foreground, backgroundScope).also { runCurrent() }

  private fun TestScope.stepOf(viewModel: WholeCopyChoiceViewModel): WholeCopyStep? {
    runCurrent()
    return viewModel.uiState.value.step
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
  fun `a paused dataset reads both copies and opens the comparison`() = runTest {
    val viewModel = viewModel()

    val state = viewModel.uiState.value
    val step = assertIs<WholeCopyStep.Compare>(state.step)
    assertTrue(state.isSheetVisible)
    assertFalse(state.isConfirmingDrive)
    assertTrue(viewModel.isAvailable.value)
    assertEquals(1, gateway.previews)
    assertEquals(CopyAge.JustNow, step.comparison.thisPhone.age)
    assertEquals(listOf("COP", "USD"), step.comparison.thisPhone.currencies)
    assertEquals(CopyAge.Hours(3), step.comparison.drive?.age)
    assertEquals("····ab12", step.comparison.drive?.device)
    assertEquals(AssociationCounts(7, 1, 4), step.comparison.drive?.counts)
  }

  @Test
  fun `the preview is shown as Loading while it is read`() = runTest {
    val release = CompletableDeferred<Unit>()
    gateway.previewResult = ChoicePreviewResult.Loaded(samplePreview())
    val slow =
        object : WholeCopyChoiceGateway by gateway {
          override suspend fun preview(): ChoicePreviewResult {
            release.await()
            return gateway.preview()
          }
        }
    val viewModel = WholeCopyChoiceViewModel(slow, foreground, backgroundScope)
    runCurrent()

    assertEquals(WholeCopyStep.Loading, viewModel.uiState.value.step)

    release.complete(Unit)
    assertIs<WholeCopyStep.Compare>(stepOf(viewModel))
  }

  @Test
  fun `a dataset that is not paused shows nothing`() = runTest {
    gateway.status.value = SyncStatus.UpToDate(Instant.fromEpochSeconds(1))
    val viewModel = viewModel()

    assertNull(stepOf(viewModel))
    assertFalse(viewModel.isAvailable.value)
    viewModel.onOpen()
    assertNull(stepOf(viewModel))
    assertEquals(0, gateway.previews)
  }

  @Test
  fun `a status that leaves the pause closes the sheet and clears the entry`() = runTest {
    val viewModel = viewModel()

    report(SyncStatus.UpToDate(Instant.fromEpochSeconds(1)))

    assertNull(stepOf(viewModel))
    assertFalse(viewModel.isAvailable.value)
  }

  @Test
  fun `no open Google session shows nothing`() = runTest {
    gateway.status.value = null
    val viewModel = viewModel()

    assertNull(stepOf(viewModel))
    assertFalse(viewModel.isAvailable.value)
  }

  @Test
  fun `the sheet opens once per foreground even while the status flickers`() = runTest {
    val viewModel = viewModel()
    viewModel.onNotNow()

    report(SyncStatus.BackingUp)
    report(SyncStatus.ChoiceRequired)

    assertNull(stepOf(viewModel))
    assertTrue(viewModel.isAvailable.value)

    setForeground(false)
    setForeground(true)

    assertIs<WholeCopyStep.Compare>(stepOf(viewModel))
    assertEquals(2, gateway.previews)
  }

  @Test
  fun `an inconclusive cycle neither closes the sheet nor forgets the pause`() = runTest {
    val viewModel = viewModel()

    report(SyncStatus.BackingUp)
    report(SyncStatus.Offline)
    report(SyncStatus.Failed("transient", retryable = true))

    assertIs<WholeCopyStep.Compare>(stepOf(viewModel))
    assertTrue(viewModel.isAvailable.value)
  }

  @Test
  fun `a pause found in the background shows at the next foreground`() = runTest {
    foreground.set(false)
    gateway.status.value = SyncStatus.Pending
    val viewModel = viewModel()

    report(SyncStatus.ChoiceRequired)
    assertNull(stepOf(viewModel))
    assertTrue(viewModel.isAvailable.value)

    setForeground(true)

    assertIs<WholeCopyStep.Compare>(stepOf(viewModel))
  }

  @Test
  fun `the Profile entry reopens the choice on demand`() = runTest {
    val viewModel = viewModel()
    viewModel.onNotNow()
    assertNull(stepOf(viewModel))

    viewModel.onOpen()

    assertIs<WholeCopyStep.Compare>(stepOf(viewModel))
  }

  @Test
  fun `Ahora no closes the sheet and changes nothing`() = runTest {
    val viewModel = viewModel()

    viewModel.onNotNow()

    assertNull(stepOf(viewModel))
    assertEquals(0, gateway.keeps)
    assertEquals(0, gateway.uses)
    assertTrue(viewModel.isAvailable.value)
  }

  @Test
  fun `keeping this phone needs no confirmation and closes the sheet`() = runTest {
    val viewModel = viewModel()

    viewModel.onKeepThisPhone()

    assertNull(stepOf(viewModel))
    assertFalse(viewModel.isAvailable.value)
    assertEquals(1, gateway.keeps)
    assertEquals(0, gateway.uses)
  }

  @Test
  fun `using the Drive copy goes through a confirmation that replaces nothing yet`() = runTest {
    val viewModel = viewModel()

    viewModel.onAskUseDrive()
    runCurrent()

    val state = viewModel.uiState.value
    assertIs<WholeCopyStep.ConfirmDrive>(state.step)
    assertTrue(state.isConfirmingDrive)
    assertTrue(state.isSheetVisible)
    assertEquals(0, gateway.uses)
    assertEquals(0, gateway.keeps)
  }

  @Test
  fun `confirming replaces this phone's copy once and closes the sheet`() = runTest {
    val viewModel = viewModel()
    viewModel.onAskUseDrive()

    viewModel.onConfirmUseDrive()
    viewModel.onConfirmUseDrive()

    assertNull(stepOf(viewModel))
    assertFalse(viewModel.isAvailable.value)
    assertEquals(1, gateway.uses)
    assertEquals(0, gateway.keeps)
  }

  @Test
  fun `cancelling the confirmation calls nothing and returns to the comparison`() = runTest {
    val viewModel = viewModel()
    viewModel.onAskUseDrive()

    viewModel.onCancelUseDrive()

    assertIs<WholeCopyStep.Compare>(stepOf(viewModel))
    assertEquals(0, gateway.uses)
    assertEquals(0, gateway.keeps)
  }

  @Test
  fun `the replacement cannot be confirmed without the question`() = runTest {
    val viewModel = viewModel()

    viewModel.onConfirmUseDrive()

    assertIs<WholeCopyStep.Compare>(stepOf(viewModel))
    assertEquals(0, gateway.uses)
  }

  @Test
  fun `without a readable Drive copy only keeping this phone is offered`() = runTest {
    gateway.previewResult = ChoicePreviewResult.Loaded(samplePreview(drive = null))
    val viewModel = viewModel()

    val step = assertIs<WholeCopyStep.Compare>(stepOf(viewModel))
    assertNull(step.comparison.drive)
    viewModel.onAskUseDrive()
    viewModel.onConfirmUseDrive()

    assertIs<WholeCopyStep.Compare>(stepOf(viewModel))
    assertEquals(0, gateway.uses)

    viewModel.onKeepThisPhone()
    assertNull(stepOf(viewModel))
    assertEquals(1, gateway.keeps)
  }

  @Test
  fun `a second tap while the action runs is ignored`() = runTest {
    gateway.hold = CompletableDeferred()
    val viewModel = viewModel()

    viewModel.onKeepThisPhone()
    viewModel.onKeepThisPhone()
    runCurrent()

    assertTrue(viewModel.uiState.value.isWorking)
    assertFalse(viewModel.uiState.value.isSheetVisible)
    assertEquals(1, gateway.keeps)

    viewModel.onNotNow()
    viewModel.onAskUseDrive()
    viewModel.onConfirmUseDrive()
    runCurrent()
    assertEquals(0, gateway.uses)

    gateway.hold?.complete(Unit)
    assertNull(stepOf(viewModel))
    assertFalse(viewModel.uiState.value.isWorking)
  }

  @Test
  fun `a running replacement transition hides the sheet and ignores taps`() = runTest {
    val viewModel = viewModel()

    gateway.transition.value = TransitionState.Working(TransitionKind.WholeCopyReplace)
    runCurrent()
    viewModel.onKeepThisPhone()
    runCurrent()

    assertTrue(viewModel.uiState.value.isWorking)
    assertFalse(viewModel.uiState.value.isSheetVisible)
    assertEquals(0, gateway.keeps)
  }

  @Test
  fun `a copy that cannot be kept inside the app changes nothing and says so`() = runTest {
    gateway.useResult = ChoiceResult.CannotProtect
    val viewModel = viewModel()
    viewModel.onAskUseDrive()

    viewModel.onConfirmUseDrive()

    val step = assertIs<WholeCopyStep.Problem>(stepOf(viewModel))
    assertEquals(ChoiceProblem.CannotProtect, step.problem)
    assertTrue(viewModel.isAvailable.value)
    assertFalse(viewModel.uiState.value.isWorking)
  }

  @Test
  fun `an unreadable Drive copy on use is a retryable error`() = runTest {
    gateway.useResult = ChoiceResult.DriveUnreadable
    val viewModel = viewModel()
    viewModel.onAskUseDrive()

    viewModel.onConfirmUseDrive()

    val step = assertIs<WholeCopyStep.Problem>(stepOf(viewModel))
    assertEquals(ChoiceProblem.DriveUnreadable, step.problem)
    assertTrue(step.problem.canRetry)
  }

  @Test
  fun `a failed keep is a retryable error and retrying reads the copies again`() = runTest {
    gateway.keepResult = ChoiceResult.Failed(retryable = true)
    val viewModel = viewModel()

    viewModel.onKeepThisPhone()

    val step = assertIs<WholeCopyStep.Problem>(stepOf(viewModel))
    assertEquals(ChoiceProblem.Failed, step.problem)

    gateway.keepResult = ChoiceResult.Done
    viewModel.onRetry()

    assertIs<WholeCopyStep.Compare>(stepOf(viewModel))
    assertEquals(2, gateway.previews)
  }

  @Test
  fun `a failure that cannot be retried only offers closing`() = runTest {
    gateway.keepResult = ChoiceResult.Failed(retryable = false)
    val viewModel = viewModel()
    viewModel.onKeepThisPhone()

    val step = assertIs<WholeCopyStep.Problem>(stepOf(viewModel))
    assertEquals(ChoiceProblem.Unavailable, step.problem)
    assertFalse(step.problem.canRetry)
    viewModel.onRetry()
    assertIs<WholeCopyStep.Problem>(stepOf(viewModel))
    assertEquals(1, gateway.previews)
  }

  @Test
  fun `a preview that cannot read Drive offers keeping this phone and retrying`() = runTest {
    gateway.previewResult = ChoicePreviewResult.DriveUnreadable
    val viewModel = viewModel()

    val step = assertIs<WholeCopyStep.Problem>(stepOf(viewModel))
    assertEquals(ChoiceProblem.DriveUnreadable, step.problem)
    assertTrue(step.problem.offersKeep)

    viewModel.onKeepThisPhone()

    assertNull(stepOf(viewModel))
    assertEquals(1, gateway.keeps)
  }

  @Test
  fun `a failed preview is retryable and does not offer keeping this phone`() = runTest {
    gateway.previewResult = ChoicePreviewResult.Failed(retryable = true)
    val viewModel = viewModel()

    val step = assertIs<WholeCopyStep.Problem>(stepOf(viewModel))
    assertEquals(ChoiceProblem.Failed, step.problem)
    assertFalse(step.problem.offersKeep)
    viewModel.onKeepThisPhone()
    assertEquals(0, gateway.keeps)
  }

  @Test
  fun `a preview that cannot be retried is reported as unavailable`() = runTest {
    gateway.previewResult = ChoicePreviewResult.Failed(retryable = false)
    val viewModel = viewModel()

    val step = assertIs<WholeCopyStep.Problem>(stepOf(viewModel))
    assertEquals(ChoiceProblem.Unavailable, step.problem)
  }

  @Test
  fun `an error that arrives after the pause ended does not reopen the sheet`() = runTest {
    gateway.hold = CompletableDeferred()
    gateway.keepResult = ChoiceResult.Failed(retryable = true)
    val viewModel = viewModel()
    viewModel.onKeepThisPhone()
    runCurrent()

    report(SyncStatus.UpToDate(Instant.fromEpochSeconds(1)))
    gateway.hold?.complete(Unit)

    assertNull(stepOf(viewModel))
  }

  @Test
  fun `closing while the copies load drops the late preview`() = runTest {
    val release = CompletableDeferred<Unit>()
    val slow =
        object : WholeCopyChoiceGateway by gateway {
          override suspend fun preview(): ChoicePreviewResult {
            release.await()
            return gateway.preview()
          }
        }
    val viewModel = WholeCopyChoiceViewModel(slow, foreground, backgroundScope)
    runCurrent()

    viewModel.onNotNow()
    release.complete(Unit)

    assertNull(stepOf(viewModel))
  }
}

class CopyAgeTest {
  private val reference = NOW

  @Test
  fun `an age reads in the largest whole unit`() {
    assertEquals(CopyAge.JustNow, copyAge(reference, reference))
    assertEquals(CopyAge.Minutes(5), copyAge(reference - 5.minutes, reference))
    assertEquals(CopyAge.Hours(3), copyAge(reference - 3.hours, reference))
    assertEquals(CopyAge.Days(2), copyAge(reference - 48.hours, reference))
  }

  @Test
  fun `a copy from the future reads as now`() {
    assertEquals(CopyAge.JustNow, copyAge(reference + 2.hours, reference))
  }

  @Test
  fun `the card label never prints the device`() {
    val comparison = samplePreview().toComparison()

    assertFalse("ab12" in comparison.drive.toString())
    assertFalse("ab12" in comparison.toString())
  }
}
