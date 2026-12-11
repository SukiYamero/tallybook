package com.kurobello.tallybook.feature.association.viewmodel

import com.kurobello.tallybook.core.data.dataset.AssociationInspection
import com.kurobello.tallybook.core.data.dataset.DatasetAssociation
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** The part of the dataset layer the association UI drives, narrow enough to fake in tests. */
internal interface AssociationGateway {
  val transition: StateFlow<TransitionState>

  /** Emits when a join found that the dataset it was asked for is no longer the one to join. */
  val targetChanged: Flow<Unit>

  /** Emits when a join found Drive files that only a newer app can read; retrying cannot help. */
  val updateRequired: Flow<Unit>

  /**
   * [ignoreStuck]: the person asked to try again, so a dataset known to need an update is offered.
   */
  suspend fun inspect(ignoreStuck: Boolean = false): AssociationInspection

  suspend fun guestCounts(): AssociationCounts?

  fun createFromSeeds(): Deferred<Unit?>

  fun move(): Deferred<Unit?>

  fun join(datasetId: DatasetId): Deferred<Unit?>

  fun mergeGuestInto(dataset: Dataset.Google): Deferred<Unit?>
}

internal class DatasetAssociationGateway(
    transitions: DatasetTransitions,
    private val association: DatasetAssociation,
) : AssociationGateway {
  override val transition: StateFlow<TransitionState> = transitions.state

  override val targetChanged: Flow<Unit> = association.targetChanged

  override val updateRequired: Flow<Unit> = association.updateRequired

  override suspend fun inspect(ignoreStuck: Boolean): AssociationInspection =
      association.inspect(ignoreStuck)

  override suspend fun guestCounts(): AssociationCounts? = association.guestCounts()

  override fun createFromSeeds(): Deferred<Unit?> = association.createFromSeeds()

  override fun move(): Deferred<Unit?> = association.move()

  override fun join(datasetId: DatasetId): Deferred<Unit?> = association.join(datasetId)

  override fun mergeGuestInto(dataset: Dataset.Google): Deferred<Unit?> =
      association.mergeGuestInto(dataset)
}
