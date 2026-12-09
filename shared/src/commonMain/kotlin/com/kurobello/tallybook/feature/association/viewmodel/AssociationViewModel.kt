package com.kurobello.tallybook.feature.association.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.StoreLink
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Turns the startup selection's `offerAssociation` / `offerMergeGuest` into the sheet the person
 * answers (decision D2). It lives outside the session scope: the move closes the session the sheet
 * was opened from, and its progress and failure are drawn by the transition host.
 *
 * "Ahora no" is remembered only in memory for the current selection, so the offer comes back at the
 * next start and whenever [onOpenOffer] asks for it.
 */
@Suppress("TooManyFunctions") // One entry per sheet action, plus the presentation of each offer.
internal class AssociationViewModel(
    private val gateway: AssociationGateway,
    private val foreground: AppForeground,
    private val storeLink: StoreLink? = null,
    scope: CoroutineScope? = null,
) : ViewModel(), AssociationActions, AssociationOfferEntry {

  private val coroutineScope = scope ?: viewModelScope
  private val sheet = MutableStateFlow<AssociationSheet?>(null)
  private var presentation: Job? = null
  private val effectChannel = Channel<AssociationEffect>(Channel.BUFFERED)

  // The dataset the [AssociationSheet.Join] on screen would join; the sheet itself carries no ID.
  private var joinTarget: DatasetId? = null

  // The offer already answered or started for the current selection: the Idle that follows a
  // finished move repeats the selection and must not ask again.
  private var handled: OfferTarget? = null

  // Idle only: a Working or Failed transition in between does not end the offer it interrupts.
  private val target: StateFlow<OfferTarget?> =
      gateway.transition
          .filterIsInstance<TransitionState.Idle>()
          .map { it.selection.offerTarget() }
          .distinctUntilChanged()
          .stateIn(coroutineScope, SharingStarted.Eagerly, null)

  override val offerAvailable: StateFlow<Boolean> =
      target.map { it != null }.stateIn(coroutineScope, SharingStarted.Eagerly, false)

  val effects: Flow<AssociationEffect> = effectChannel.receiveAsFlow()

  val uiState: StateFlow<AssociationUiState> =
      combine(sheet, gateway.transition) { sheet, transition ->
            AssociationUiState(sheet, isWorking = transition is TransitionState.Working)
          }
          .stateIn(coroutineScope, SharingStarted.Eagerly, AssociationUiState())

  init {
    coroutineScope.launch { target.collect(::onTargetChanged) }
    coroutineScope.launch { gateway.targetChanged.collect { onJoinTargetChanged() } }
  }

  override fun onConfirm() {
    if (gateway.transition.value is TransitionState.Working) return
    val current = target.value
    val joinId = joinTarget
    when {
      sheet.value is AssociationSheet.Offer && current == OfferTarget.Associate -> gateway.move()
      sheet.value is AssociationSheet.Join && current == OfferTarget.Associate && joinId != null ->
          gateway.join(joinId)
      sheet.value is AssociationSheet.MergeGuest && current is OfferTarget.Merge ->
          gateway.mergeGuestInto(current.dataset)
      else -> return
    }
    handled = current
    sheet.value = null
  }

  override fun onDismiss() {
    handled = target.value
    sheet.value = null
  }

  override fun onOpenStore() {
    if (sheet.value !is AssociationSheet.UpdateRequired) return
    val uri = storeUri() ?: return
    effectChannel.trySend(AssociationEffect.OpenUri(uri, storeLink?.webUri()?.takeIf { it != uri }))
    onDismiss()
  }

  override fun onRetry() {
    if (
        sheet.value != AssociationSheet.InspectFailed && sheet.value != AssociationSheet.Unreadable
    ) {
      return
    }
    val current = target.value ?: return
    sheet.value = null
    present(current)
  }

  override fun onOpenOffer() {
    val current = target.value ?: return
    if (sheet.value != null) return
    handled = null
    present(current)
  }

  private fun onTargetChanged(next: OfferTarget?) {
    presentation?.cancel()
    sheet.value = null
    when {
      next == null -> handled = null
      // The explanation interrupts only the association this view model just ran; a later start
      // leaves it to the Profile entry, so a claim that never clears does not nag at every launch.
      next == OfferTarget.ExplainClaim -> {
        val justAssociated = handled == OfferTarget.Associate
        handled = next
        if (justAssociated) present(next)
      }
      next != handled -> present(next)
    }
  }

  // Drive names another dataset than the one that was offered: ask again with the new one.
  private fun onJoinTargetChanged() {
    val current = target.value ?: return
    handled = null
    present(current)
  }

  private fun present(offer: OfferTarget) {
    presentation?.cancel()
    presentation = coroutineScope.launch {
      val shown =
          when (offer) {
            OfferTarget.Associate -> associateSheet()
            is OfferTarget.Merge -> mergeSheet()
            OfferTarget.ExplainClaim -> AssociationSheet.GuestClaimedElsewhere
          }
      if (shown != null) sheet.value = shown
    }
  }

  private suspend fun associateSheet(): AssociationSheet? =
      when (val inspection = gateway.inspect()) {
        AssociationInspection.Retry -> AssociationSheet.InspectFailed
        is AssociationInspection.Join -> joinSheet(inspection)
        AssociationInspection.UpdateRequired ->
            AssociationSheet.UpdateRequired(canOpenStore = storeUri() != null)
        AssociationInspection.Unreadable -> AssociationSheet.Unreadable
        is AssociationInspection.SeedsOnly -> {
          createFromSeeds()
          null
        }
        is AssociationInspection.Offer ->
            if (inspection.tooLarge) AssociationSheet.TooLarge
            else AssociationSheet.Offer(inspection.email)
      }

  private suspend fun joinSheet(inspection: AssociationInspection.Join): AssociationSheet? {
    val counts = inspection.guestCounts
    return when {
      inspection.tooLarge -> AssociationSheet.TooLarge
      counts == null -> {
        joinFromSeeds(inspection.datasetId)
        null
      }
      else -> {
        joinTarget = inspection.datasetId
        AssociationSheet.Join(inspection.email, counts)
      }
    }
  }

  private suspend fun mergeSheet(): AssociationSheet =
      gateway.guestCounts()?.let(AssociationSheet::MergeGuest) ?: AssociationSheet.InspectFailed

  // Creating the dataset closes the guest session, which waits for the next foreground while the
  // app is stopped; the inspection can finish after the person left, so wait for them to be back.
  private suspend fun createFromSeeds() {
    foreground.isForeground.first { it }
    handled = OfferTarget.Associate
    gateway.createFromSeeds()
  }

  private suspend fun joinFromSeeds(datasetId: DatasetId) {
    foreground.isForeground.first { it }
    handled = OfferTarget.Associate
    gateway.join(datasetId)
  }

  private fun storeUri(): String? = storeLink?.let { it.detailsUri() ?: it.webUri() }
}

private sealed interface OfferTarget {
  data object Associate : OfferTarget

  data class Merge(val dataset: Dataset.Google) : OfferTarget

  /** Only explains; nothing about it can be confirmed. */
  data object ExplainClaim : OfferTarget
}

private fun StartupSelection?.offerTarget(): OfferTarget? =
    when (this) {
      is StartupSelection.OpenGuest -> OfferTarget.Associate.takeIf { offerAssociation }
      is StartupSelection.OpenGoogle ->
          when {
            offerMergeGuest -> OfferTarget.Merge(dataset)
            guestClaimedByAnother -> OfferTarget.ExplainClaim
            else -> null
          }
      is StartupSelection.GuestWithError,
      is StartupSelection.ErasePending,
      null -> null
    }
