package com.kurobello.tallybook.core.ui.dataset

import androidx.compose.runtime.getValue
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TEST_GOOGLE_DATASET
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.auth.AccountLink
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
internal class DatasetTransitionsShellHostTest {
  @Test
  fun `a switch requested while the frame clock is paused waits for the resume and never fails`() =
      runTest {
        withSuite {
          transitions.start()
          settle()
          assertEquals(Dataset.Guest, fixture.openDataset())
          val host = attach()
          val states = recordStates()

          // Activity.stop: the window recomposer stops producing frames.
          host.clock.pause()
          fixture.linkGoogleWithRecord()
          settle()

          assertIs<ActiveDataset.Closing>(fixture.controller.active.value)
          assertEquals(TransitionState.Working(TransitionKind.Switch), transitions.state.value)

          scope.testScheduler.advanceTimeBy(24.hours)
          settle()

          assertIs<ActiveDataset.Closing>(fixture.controller.active.value)
          assertEquals(TransitionState.Working(TransitionKind.Switch), transitions.state.value)

          // Activity.start: the first frame lets the shell leave composition and the close finish.
          host.clock.resume()
          settle()

          assertEquals(TEST_GOOGLE_DATASET, fixture.openDataset())
          assertEquals(TEST_GOOGLE_DATASET, host.shownDataset)
          assertEquals(
              TransitionState.Idle(
                  StartupSelection.OpenGoogle(TEST_GOOGLE_DATASET, DatasetAccess.Linked, false)
              ),
              transitions.state.value,
          )
          assertFalse(states.any { it is TransitionState.Failed })
        }
      }

  @Test
  fun `a transition survives the disposal of the shell its own close causes`() = runTest {
    withSuite {
      transitions.start()
      settle()
      val host = attach()
      var afterClose = false
      val progress = CompletableDeferred<Unit>()

      val job =
          transitions.runTransition(TransitionKind.Switch) {
            fixture.controller.close()
            afterClose = true
            progress.await()
            fixture.controller.open(TEST_GOOGLE_DATASET, DatasetAccess.Linked)
          }
      settle()

      assertTrue(afterClose)
      assertTrue(host.showsLoading)
      assertTrue(job.isActive)
      assertEquals(TransitionState.Working(TransitionKind.Switch), transitions.state.value)

      progress.complete(Unit)
      settle()

      assertTrue(job.isCompleted)
      assertFalse(job.isCancelled)
      assertEquals(TEST_GOOGLE_DATASET, host.shownDataset)
      assertIs<TransitionState.Idle>(transitions.state.value)
    }
  }

  @Test
  fun `a sign out while a Google shell is composed closes it and shows the guest shell`() =
      runTest {
        withSuite {
          fixture.linkGoogleWithRecord()
          transitions.start()
          settle()
          val host = attach()
          assertEquals(TEST_GOOGLE_DATASET, host.shownDataset)

          fixture.links.state.value = DataOutcome.Success(AccountLink.Guest)
          settle()

          assertEquals(Dataset.Guest, host.shownDataset)
          assertTrue(fixture.factory.driversOf(TEST_GOOGLE_DATASET).single().isClosed)
        }
      }
}
