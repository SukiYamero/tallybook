package com.kurobello.tallybook.feature.association.viewmodel

import com.kurobello.tallybook.core.data.StoreLink
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TEST_GOOGLE_DATASET
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

private val COUNTS = AssociationCounts(movimientos = 12, cuentas = 1, categorias = 3)
private const val EMAIL = "person@example.com"
private val JOIN_ID = checkNotNull(DatasetId.parse("0a0a0a0a-0a0a"))
private val OFFER = AssociationInspection.Offer(COUNTS, EMAIL, tooLarge = false)
private val JOIN = AssociationInspection.Join(JOIN_ID, EMAIL, COUNTS, tooLarge = false)
private val OFFER_ASSOCIATION = TransitionState.Idle(StartupSelection.OpenGuest(true))
private val OFFER_MERGE =
    TransitionState.Idle(
        StartupSelection.OpenGoogle(
            TEST_GOOGLE_DATASET,
            DatasetAccess.Linked,
            offerMergeGuest = true,
        )
    )

private val OFFER_EXPLANATION =
    TransitionState.Idle(
        StartupSelection.OpenGoogle(
            TEST_GOOGLE_DATASET,
            DatasetAccess.Linked,
            offerMergeGuest = false,
            guestClaimedByAnother = true,
        )
    )
private val NO_OFFER =
    TransitionState.Idle(
        StartupSelection.OpenGoogle(
            TEST_GOOGLE_DATASET,
            DatasetAccess.Linked,
            offerMergeGuest = false,
        )
    )

private class FakeStoreLink(private val details: String?, private val web: String? = null) :
    StoreLink {
  override fun detailsUri(): String? = details

  override fun webUri(): String? = web
}

private class FakeAssociationGateway : AssociationGateway {
  override val transition: MutableStateFlow<TransitionState> =
      MutableStateFlow(TransitionState.Idle(null))
  val staleTargets = MutableSharedFlow<Unit>()
  override val targetChanged: Flow<Unit> = staleTargets
  val inspections = ArrayDeque<AssociationInspection>()
  var counts: AssociationCounts? = COUNTS
  var inspectCalls = 0
  var seedCalls = 0
  var moveCalls = 0
  val joined = mutableListOf<DatasetId>()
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

  override fun join(datasetId: DatasetId): Deferred<Unit?> {
    joined += datasetId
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

  private fun TestScope.viewModel(storeLink: StoreLink? = null) =
      AssociationViewModel(gateway, foreground, storeLink, backgroundScope).also { runCurrent() }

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
  fun `an account with data offers the join with what this phone holds`() = runTest {
    gateway.inspections += JOIN
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)

    val state = viewModel.uiState.value
    assertEquals(AssociationSheet.Join(EMAIL, COUNTS), state.sheet)
    assertTrue(state.isSheetVisible)
    assertTrue(state.canConfirm)
    assertEquals(0, gateway.moveCalls)
    assertTrue(gateway.joined.isEmpty())
  }

  @Test
  fun `confirming the join joins the offered dataset once and clears the sheet`() = runTest {
    gateway.inspections += JOIN
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)

    viewModel.onConfirm()
    viewModel.onConfirm()
    runCurrent()

    assertEquals(listOf(JOIN_ID), gateway.joined)
    assertEquals(0, gateway.moveCalls)
    assertNull(viewModel.uiState.value.sheet)
  }

  @Test
  fun `a finished join does not ask again`() = runTest {
    gateway.inspections += JOIN
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)
    viewModel.onConfirm()

    select(TransitionState.Working(TransitionKind.AssociationJoin))
    select(OFFER_ASSOCIATION)

    assertNull(viewModel.uiState.value.sheet)
    assertEquals(1, gateway.inspectCalls)
    assertEquals(1, gateway.joined.size)
  }

  @Test
  fun `a join that finds another dataset to join inspects again and offers the new one`() =
      runTest {
        val lower = checkNotNull(DatasetId.parse("0000-lower"))
        gateway.inspections += JOIN
        gateway.inspections += JOIN.copy(datasetId = lower)
        val viewModel = viewModel()
        select(OFFER_ASSOCIATION)
        viewModel.onConfirm()
        runCurrent()
        assertEquals(listOf(JOIN_ID), gateway.joined)

        gateway.staleTargets.emit(Unit)
        runCurrent()

        assertEquals(2, gateway.inspectCalls)
        assertEquals(AssociationSheet.Join(EMAIL, COUNTS), viewModel.uiState.value.sheet)
        viewModel.onConfirm()
        assertEquals(listOf(JOIN_ID, lower), gateway.joined, "The new target, never the old one")
      }

  @Test
  fun `a second tap while the join works does nothing`() = runTest {
    gateway.inspections += JOIN
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)

    gateway.transition.value = TransitionState.Working(TransitionKind.AssociationJoin)
    runCurrent()
    viewModel.onConfirm()

    assertFalse(viewModel.uiState.value.canConfirm)
    assertTrue(gateway.joined.isEmpty())
  }

  @Test
  fun `not now on the join offer changes nothing and Profile brings it back`() = runTest {
    gateway.inspections += JOIN
    gateway.inspections += JOIN
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)

    viewModel.onDismiss()
    select(OFFER_ASSOCIATION)

    assertNull(viewModel.uiState.value.sheet)
    assertTrue(gateway.joined.isEmpty())
    assertTrue(viewModel.offerAvailable.value)

    viewModel.onOpenOffer()
    runCurrent()
    assertEquals(AssociationSheet.Join(EMAIL, COUNTS), viewModel.uiState.value.sheet)

    viewModel.onConfirm()
    assertEquals(listOf(JOIN_ID), gateway.joined)
  }

  @Test
  fun `a join with only predefined data joins straight away and never shows a sheet`() = runTest {
    gateway.inspections += JOIN.copy(guestCounts = null)
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)

    assertNull(viewModel.uiState.value.sheet)
    assertEquals(listOf(JOIN_ID), gateway.joined)
    assertEquals(0, gateway.seedCalls)
  }

  @Test
  fun `a join with only predefined data waits for the app to be in front`() = runTest {
    foreground.set(false)
    gateway.inspections += JOIN.copy(guestCounts = null)
    viewModel()

    select(OFFER_ASSOCIATION)
    assertTrue(gateway.joined.isEmpty())

    foreground.set(true)
    runCurrent()

    assertEquals(listOf(JOIN_ID), gateway.joined)
  }

  @Test
  fun `a guest that is too large to back up is not offered the join`() = runTest {
    gateway.inspections += JOIN.copy(tooLarge = true)
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)
    viewModel.onConfirm()

    assertEquals(AssociationSheet.TooLarge, viewModel.uiState.value.sheet)
    assertFalse(viewModel.uiState.value.canConfirm)
    assertTrue(gateway.joined.isEmpty())
  }

  @Test
  fun `files from a newer app ask for the update and cannot be confirmed`() = runTest {
    gateway.inspections += AssociationInspection.UpdateRequired
    val viewModel = viewModel(FakeStoreLink("market://details"))

    select(OFFER_ASSOCIATION)
    viewModel.onConfirm()

    assertEquals(
        AssociationSheet.UpdateRequired(canOpenStore = true),
        viewModel.uiState.value.sheet,
    )
    assertFalse(viewModel.uiState.value.canConfirm)
    assertTrue(gateway.joined.isEmpty())
    assertEquals(0, gateway.moveCalls)
  }

  @Test
  fun `the update sheet offers no store action when the platform has no store page`() = runTest {
    gateway.inspections += AssociationInspection.UpdateRequired
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)
    viewModel.onOpenStore()

    assertEquals(
        AssociationSheet.UpdateRequired(canOpenStore = false),
        viewModel.uiState.value.sheet,
    )
  }

  @Test
  fun `the store action opens the details page with the web page as fallback and closes`() =
      runTest {
        gateway.inspections += AssociationInspection.UpdateRequired
        val viewModel = viewModel(FakeStoreLink("market://details", "https://play.example/details"))
        select(OFFER_ASSOCIATION)

        viewModel.onOpenStore()

        assertEquals(
            AssociationEffect.OpenUri("market://details", "https://play.example/details"),
            viewModel.effects.first(),
        )
        runCurrent()
        assertNull(viewModel.uiState.value.sheet)
        assertTrue(viewModel.offerAvailable.value)
      }

  @Test
  fun `the store action ignores any sheet but the update one`() = runTest {
    val viewModel = viewModel(FakeStoreLink("market://details"))
    select(OFFER_ASSOCIATION)

    viewModel.onOpenStore()

    assertEquals(AssociationSheet.Offer(EMAIL), viewModel.uiState.value.sheet)
  }

  @Test
  fun `unreadable account data is explained and retrying reads it again`() = runTest {
    gateway.inspections += AssociationInspection.Unreadable
    gateway.inspections += JOIN
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)
    viewModel.onConfirm()

    assertEquals(AssociationSheet.Unreadable, viewModel.uiState.value.sheet)
    assertFalse(viewModel.uiState.value.canConfirm)

    viewModel.onRetry()
    runCurrent()

    assertEquals(AssociationSheet.Join(EMAIL, COUNTS), viewModel.uiState.value.sheet)
    assertEquals(2, gateway.inspectCalls)
    assertTrue(gateway.joined.isEmpty())
  }

  @Test
  fun `closing the unreadable sheet changes nothing and the offer stays in Profile`() = runTest {
    gateway.inspections += AssociationInspection.Unreadable
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)

    viewModel.onDismiss()
    runCurrent()

    assertNull(viewModel.uiState.value.sheet)
    assertTrue(viewModel.offerAvailable.value)
    assertTrue(gateway.joined.isEmpty())
    assertEquals(0, gateway.moveCalls)
  }

  @Test
  fun `a failed join leaves the retry to the transition host and does not ask again`() = runTest {
    gateway.inspections += JOIN
    val viewModel = viewModel()
    select(OFFER_ASSOCIATION)
    viewModel.onConfirm()

    select(TransitionState.Failed(TransitionKind.AssociationJoin) {})
    select(OFFER_ASSOCIATION)

    assertNull(viewModel.uiState.value.sheet)
    assertEquals(1, gateway.inspectCalls)
    assertEquals(1, gateway.joined.size)
  }

  @Test
  fun `the join sheet keeps the email out of its text`() {
    assertFalse(EMAIL in AssociationSheet.Join(EMAIL, COUNTS).toString())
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
    gateway.inspections += AssociationInspection.SeedsOnly()
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)

    assertNull(viewModel.uiState.value.sheet)
    assertEquals(1, gateway.seedCalls)
    assertEquals(0, gateway.moveCalls)
  }

  @Test
  fun `creating the dataset from predefined data waits for the app to be in front`() = runTest {
    foreground.set(false)
    gateway.inspections += AssociationInspection.SeedsOnly()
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
            StartupSelection.OpenGoogle(
                TEST_GOOGLE_DATASET,
                DatasetAccess.Linked,
                offerMergeGuest = false,
            )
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

  @Test
  fun `a claimed guest is explained from Profile and offers nothing to confirm`() = runTest {
    val viewModel = viewModel()

    select(OFFER_EXPLANATION)

    assertNull(viewModel.uiState.value.sheet)
    assertTrue(viewModel.offerAvailable.value)

    viewModel.onOpenOffer()
    runCurrent()
    viewModel.onConfirm()
    viewModel.onRetry()
    viewModel.onOpenStore()

    val state = viewModel.uiState.value
    assertEquals(AssociationSheet.GuestClaimedElsewhere, state.sheet)
    assertTrue(state.isSheetVisible)
    assertFalse(state.canConfirm)
    assertEquals(0, gateway.inspectCalls)
    assertEquals(0, gateway.moveCalls + gateway.seedCalls)
    assertTrue(gateway.joined.isEmpty() && gateway.merged.isEmpty())
  }

  @Test
  fun `closing the explanation keeps the entry and the sheet opens again from it`() = runTest {
    val viewModel = viewModel()
    select(OFFER_EXPLANATION)
    viewModel.onOpenOffer()
    runCurrent()

    viewModel.onDismiss()
    runCurrent()

    assertNull(viewModel.uiState.value.sheet)
    assertTrue(viewModel.offerAvailable.value)

    viewModel.onOpenOffer()
    runCurrent()

    assertEquals(AssociationSheet.GuestClaimedElsewhere, viewModel.uiState.value.sheet)
  }

  @Test
  fun `the explanation follows the association that just finished without taking the guest`() =
      runTest {
        gateway.inspections += AssociationInspection.SeedsOnly(guestClaimedByAnother = true)
        val viewModel = viewModel()

        select(OFFER_ASSOCIATION)
        assertEquals(1, gateway.seedCalls)
        assertNull(viewModel.uiState.value.sheet)
        select(OFFER_EXPLANATION)

        assertEquals(AssociationSheet.GuestClaimedElsewhere, viewModel.uiState.value.sheet)
        assertEquals(0, gateway.moveCalls)
        assertTrue(gateway.merged.isEmpty())
      }

  @Test
  fun `a joined account whose guest is claimed is told once and no sheet asks first`() = runTest {
    gateway.inspections +=
        AssociationInspection.Join(
            JOIN_ID,
            EMAIL,
            guestCounts = null,
            tooLarge = false,
            guestClaimedByAnother = true,
        )
    val viewModel = viewModel()

    select(OFFER_ASSOCIATION)

    assertNull(viewModel.uiState.value.sheet)
    assertEquals(listOf(JOIN_ID), gateway.joined)

    select(OFFER_EXPLANATION)

    assertEquals(AssociationSheet.GuestClaimedElsewhere, viewModel.uiState.value.sheet)
  }

  @Test
  fun `the explanation goes away when the claim clears`() = runTest {
    val viewModel = viewModel()
    select(OFFER_EXPLANATION)
    viewModel.onOpenOffer()
    runCurrent()

    select(NO_OFFER)

    assertNull(viewModel.uiState.value.sheet)
    assertFalse(viewModel.offerAvailable.value)
  }
}
