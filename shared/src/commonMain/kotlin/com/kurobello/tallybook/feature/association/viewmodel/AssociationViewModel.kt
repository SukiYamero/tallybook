package com.kurobello.tallybook.feature.association.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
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
internal class AssociationViewModel(
    private val gateway: AssociationGateway,
    private val foreground: AppForeground,
    scope: CoroutineScope? = null,
) : ViewModel(), AssociationActions, AssociationOfferEntry {

  private val coroutineScope = scope ?: viewModelScope
  private val sheet = MutableStateFlow<AssociationSheet?>(null)
  private var presentation: Job? = null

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

  val uiState: StateFlow<AssociationUiState> =
      combine(sheet, gateway.transition) { sheet, transition ->
            AssociationUiState(sheet, isWorking = transition is TransitionState.Working)
          }
          .stateIn(coroutineScope, SharingStarted.Eagerly, AssociationUiState())

  init {
    coroutineScope.launch { target.collect(::onTargetChanged) }
  }

  override fun onConfirm() {
    if (gateway.transition.value is TransitionState.Working) return
    val current = target.value
    when {
      sheet.value is AssociationSheet.Offer && current == OfferTarget.Associate -> gateway.move()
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

  override fun onRetry() {
    if (sheet.value != AssociationSheet.InspectFailed) return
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
      next != handled -> present(next)
    }
  }

  private fun present(offer: OfferTarget) {
    presentation?.cancel()
    presentation = coroutineScope.launch {
      val shown =
          when (offer) {
            OfferTarget.Associate -> associateSheet()
            is OfferTarget.Merge -> mergeSheet()
          }
      if (shown != null) sheet.value = shown
    }
  }

  private suspend fun associateSheet(): AssociationSheet? =
      when (val inspection = gateway.inspect()) {
        AssociationInspection.Retry -> AssociationSheet.InspectFailed
        // Until the join UI exists, an account that already has files offers nothing.
        is AssociationInspection.Join,
        AssociationInspection.UpdateRequired,
        AssociationInspection.Unreadable -> AssociationSheet.BackupsFound
        AssociationInspection.SeedsOnly -> {
          createFromSeeds()
          null
        }
        is AssociationInspection.Offer ->
            if (inspection.tooLarge) AssociationSheet.TooLarge
            else AssociationSheet.Offer(inspection.email)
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
}

private sealed interface OfferTarget {
  data object Associate : OfferTarget

  data class Merge(val dataset: Dataset.Google) : OfferTarget
}

private fun StartupSelection?.offerTarget(): OfferTarget? =
    when (this) {
      is StartupSelection.OpenGuest -> OfferTarget.Associate.takeIf { offerAssociation }
      is StartupSelection.OpenGoogle -> OfferTarget.Merge(dataset).takeIf { offerMergeGuest }
      is StartupSelection.Blocked,
      is StartupSelection.GuestWithError,
      null -> null
    }
