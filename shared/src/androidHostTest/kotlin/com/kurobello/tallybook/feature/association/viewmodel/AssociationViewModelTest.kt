package com.kurobello.tallybook.feature.association.viewmodel

import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TEST_GOOGLE_DATASET
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val COUNTS = AssociationCounts(movimientos = 12, cuentas = 1, categorias = 3)
private const val EMAIL = "person@example.com"
private val JOIN_ID = checkNotNull(DatasetId.parse("0a0a0a0a-0a0a"))
private val OFFER = AssociationInspection.Offer(COUNTS, EMAIL, tooLarge = false)
private val OFFER_ASSOCIATION = TransitionState.Idle(StartupSelection.OpenGuest(true))
private val OFFER_MERGE =
    TransitionState.Idle(StartupSelection.OpenGoogle(TEST_GOOGLE_DATASET, offerMergeGuest = true))

private class FakeAssociationGateway : AssociationGateway {
  override val transition: MutableStateFlow<TransitionState> =
      MutableStateFlow(TransitionState.Idle(null))
  val inspections = ArrayDeque<AssociationInspection>()
  var counts: AssociationCounts? = COUNTS
  var inspectCalls = 0
  var seedCalls = 0
  var moveCalls = 0
  val merged = mutableListOf<Dataset.Google>()

  override suspend fun inspect(): AssociationInspection {
    inspectCalls++
    return inspections.removeFirstOrNull() ?: OFFER
  }

  override suspend fun guestCounts(): AssociationCounts? = counts

  override fun createFromSeeds(): Deferred<Unit?> {
    seedCalls++
    return CompletableDeferred(Unit)
  }

  override fun move(): Deferred<Unit?> {
    moveCalls++
    return CompletableDeferred(Unit)
  }

  override fun mergeGuestInto(dataset: Dataset.Google): Deferred<Unit?> {
    merged += dataset
    return CompletableDeferred(Unit)
  }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AssociationViewModelTest {
  private val gateway = FakeAssociationGateway()
  private val foreground = AppForeground().apply { set(true) }

  private fun TestScope.viewModel() =
      AssociationViewModel(gateway, foreground, backgroundScope).also { runCurrent() }

  private fun TestScope.select(state: TransitionState) {
    gateway.transition.value = state
    runCurrent()
  }

  @Test
  fun `a selection with no offer shows nothing and reads nothing`() = runTest {
    val viewModel = viewModel()

    select(TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)))
    select(TransitionState.Idle(StartupSelection.GuestWithError(DataError.Unknown(Exception()))))

    assertNull(viewModel.uiState.value.sheet)
    assertFalse(viewModel.offerAvailable.value)
    assertEquals(0, gateway.inspectCalls)
  }

  @Test
  fun `an association offer asks with the account email`() = runTest {
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)

    val state = viewModel.uiState.value
    assertEquals(AssociationSheet.Offer(EMAIL), state.sheet)
    assertTrue(state.isSheetVisible)
    assertTrue(state.canConfirm)
    assertTrue(viewModel.offerAvailable.value)
  }

  @Test
  fun `a dataset too large to back up is explained and cannot be confirmed`() = runTest {
    gateway.inspections += OFFER.copy(tooLarge = true)
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)
    viewModel.onConfirm()

    assertEquals(AssociationSheet.TooLarge, viewModel.uiState.value.sheet)
    assertFalse(viewModel.uiState.value.canConfirm)
    assertEquals(0, gateway.moveCalls)
  }

  @Test
  fun `an account with backups is told that joining comes later`() = runTest {
    val inspections =
        listOf(
            AssociationInspection.Join(JOIN_ID, EMAIL, COUNTS, tooLarge = false),
            AssociationInspection.Join(JOIN_ID, EMAIL, guestCounts = null, tooLarge = false),
            AssociationInspection.UpdateRequired,
            AssociationInspection.Unreadable,
        )
    inspections.forEach { inspection ->
      gateway.inspections += inspection
      val viewModel = viewModel()

      select(OFFER_ASSOCIATION)
      viewModel.onConfirm()

      assertEquals(AssociationSheet.BackupsFound, viewModel.uiState.value.sheet, "$inspection")
      assertEquals(0, gateway.moveCalls)
    }
  }

  @Test
  fun `an unreadable account offers a retry that asks again`() = runTest {
    gateway.inspections += AssociationInspection.Retry
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)
    assertEquals(AssociationSheet.InspectFailed, viewModel.uiState.value.sheet)

    viewModel.onRetry()
    runCurrent()

    assertEquals(AssociationSheet.Offer(EMAIL), viewModel.uiState.value.sheet)
    assertEquals(2, gateway.inspectCalls)
  }

  @Test
  fun `guest data of predefined rows only opens the Google dataset without a question`() = runTest {
    gateway.inspections += AssociationInspection.SeedsOnly
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)

    assertNull(viewModel.uiState.value.sheet)
    assertEquals(1, gateway.seedCalls)
    assertEquals(0, gateway.moveCalls)
  }

  @Test
  fun `creating the dataset from predefined data waits for the app to be in front`() = runTest {
    foreground.set(false)
    gateway.inspections += AssociationInspection.SeedsOnly
    viewModel()

    select(OFFER_ASSOCIATION)
    assertEquals(0, gateway.seedCalls)

    foreground.set(true)
    runCurrent()

    assertEquals(1, gateway.seedCalls)
  }

  @Test
  fun `the guest merge offer shows what the guest holds`() = runTest {
    val viewModel = viewModel()

    select(OFFER_MERGE)

    assertEquals(AssociationSheet.MergeGuest(COUNTS), viewModel.uiState.value.sheet)
    assertEquals(0, gateway.inspectCalls)
  }

  @Test
  fun `an unreadable guest asks to retry the merge offer`() = runTest {
    gateway.counts = null
    val viewModel = viewModel()

    select(OFFER_MERGE)

    assertEquals(AssociationSheet.InspectFailed, viewModel.uiState.value.sheet)
  }

  @Test
  fun `confirming moves once however many times it is tapped`() = runTest {
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)

    viewModel.onConfirm()
    viewModel.onConfirm()
    runCurrent()

    assertEquals(1, gateway.moveCalls)
    assertNull(viewModel.uiState.value.sheet)
  }

  @Test
  fun `confirming the guest merge merges into the open Google dataset`() = runTest {
    val viewModel = viewModel()
    select(OFFER_MERGE)

    viewModel.onConfirm()
    viewModel.onConfirm()

    assertEquals(listOf(TEST_GOOGLE_DATASET), gateway.merged)
    assertEquals(0, gateway.moveCalls)
  }

  @Test
  fun `confirm is disabled and ignored while a transition works`() = runTest {
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)

    gateway.transition.value = TransitionState.Working(TransitionKind.Switch)
    runCurrent()
    val working = viewModel.uiState.value
    viewModel.onConfirm()

    assertTrue(working.isWorking)
    assertFalse(working.canConfirm)
    assertFalse(working.isSheetVisible)
    assertEquals(0, gateway.moveCalls)

    select(OFFER_ASSOCIATION)
    assertTrue(viewModel.uiState.value.canConfirm)
    viewModel.onConfirm()
    assertEquals(1, gateway.moveCalls)
  }

  @Test
  fun `a finished move does not ask again and the offer ends with the selection`() = runTest {
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)
    viewModel.onConfirm()

    select(TransitionState.Working(TransitionKind.AssociationMove))
    select(OFFER_ASSOCIATION)

    assertNull(viewModel.uiState.value.sheet)
    assertEquals(1, gateway.inspectCalls)
    assertTrue(viewModel.offerAvailable.value)

    select(
        TransitionState.Idle(
            StartupSelection.OpenGoogle(TEST_GOOGLE_DATASET, offerMergeGuest = false)
        )
    )

    assertFalse(viewModel.offerAvailable.value)
    assertNull(viewModel.uiState.value.sheet)
  }

  @Test
  fun `a failed move leaves the retry to the transition host and does not ask again`() = runTest {
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)
    viewModel.onConfirm()

    select(TransitionState.Failed(TransitionKind.AssociationMove) {})
    select(OFFER_ASSOCIATION)

    assertNull(viewModel.uiState.value.sheet)
    assertEquals(1, gateway.inspectCalls)
    assertEquals(1, gateway.moveCalls)
  }

  @Test
  fun `not now changes nothing and the offer can be opened again`() = runTest {
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)

    viewModel.onDismiss()
    select(OFFER_ASSOCIATION)

    assertNull(viewModel.uiState.value.sheet)
    assertEquals(0, gateway.moveCalls)
    assertEquals(0, gateway.seedCalls)
    assertTrue(viewModel.offerAvailable.value)

    viewModel.onOpenOffer()
    runCurrent()

    assertEquals(AssociationSheet.Offer(EMAIL), viewModel.uiState.value.sheet)
    assertEquals(2, gateway.inspectCalls)
  }

  @Test
  fun `a new offer after the selection ended asks again`() = runTest {
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)
    viewModel.onDismiss()

    select(TransitionState.Idle(StartupSelection.OpenGuest(offerAssociation = false)))
    select(OFFER_ASSOCIATION)

    assertEquals(AssociationSheet.Offer(EMAIL), viewModel.uiState.value.sheet)
  }
}
