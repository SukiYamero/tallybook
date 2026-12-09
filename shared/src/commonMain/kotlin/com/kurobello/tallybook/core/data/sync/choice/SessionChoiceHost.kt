package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetTransitions
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.sync.CycleControl
import com.kurobello.tallybook.core.data.sync.SyncSession
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.map

/** The app's own machinery: an app-level transition that holds the coordinator's cycle lock. */
internal class SessionChoiceHost(
    private val transitions: DatasetTransitions,
    private val datasets: ActiveDatasetController,
    private val control: CycleControl,
    private val session: SyncSession,
) : ChoiceHost {

  override suspend fun <T> exclusively(block: suspend () -> T): T? =
      transitions
          .runTransition(TransitionKind.WholeCopyReplace) {
            control.exclusive { if (session.pin()) block() else null }
          }
          .await()

  override fun isOpen(): Boolean = session.isCurrent()

  override suspend fun bumpEpoch(): DataOutcome<Unit> = datasets.bumpEpoch().map {}

  override fun requestCycle() = control.requestCycle()
}
