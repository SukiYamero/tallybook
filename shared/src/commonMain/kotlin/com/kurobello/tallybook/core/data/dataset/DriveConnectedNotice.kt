package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.dropWhile
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest

/**
 * Owes one "Drive connected" confirmation to the account a person is connecting from onboarding, in
 * this process only. It is due once that account is linked, its dataset is open and no transition
 * runs: before that, the data on screen is not backed up.
 */
class DriveConnectedNotice(
    private val link: Flow<DataOutcome<AccountLink>>,
    private val openDataset: Flow<Dataset?>,
    private val transition: Flow<TransitionState>,
) {
  private class Expectation(val subject: String)

  private class Sight(val isLinked: Boolean, val isOnScreen: Boolean)

  private val expected = MutableStateFlow<Expectation?>(null)

  /** Emits once per [expect]. A link that leaves the account first disarms it silently. */
  @OptIn(ExperimentalCoroutinesApi::class)
  val due: Flow<Unit> = expected.transformLatest { expectation ->
    if (expectation == null) return@transformLatest
    val isDue = awaitDataset(expectation.subject)
    if (expected.compareAndSet(expectation, null) && isDue) emit(Unit)
  }

  /** Called before the link is stored: the screen that asks can be gone when it is. */
  fun expect(subject: String) {
    expected.value = Expectation(subject)
  }

  fun forget() {
    expected.value = null
  }

  private suspend fun awaitDataset(subject: String): Boolean =
      combine(link, openDataset, transition) { link, dataset, transition ->
            Sight(
                isLinked = link.isAccount(subject),
                isOnScreen =
                    (dataset as? Dataset.Google)?.subject == subject &&
                        transition is TransitionState.Idle,
            )
          }
          .dropWhile { !it.isLinked }
          .first { !it.isLinked || it.isOnScreen }
          .isLinked
}

private fun DataOutcome<AccountLink>.isAccount(subject: String): Boolean =
    ((this as? DataOutcome.Success)?.data as? AccountLink.Google)?.account?.subject == subject
