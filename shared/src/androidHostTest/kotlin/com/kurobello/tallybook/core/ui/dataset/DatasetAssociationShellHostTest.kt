package com.kurobello.tallybook.core.ui.dataset

import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.AssociationHarness
import com.kurobello.tallybook.core.data.dataset.GUEST_SEED_ROWS
import com.kurobello.tallybook.core.data.dataset.GUEST_USER_ROWS
import com.kurobello.tallybook.core.data.dataset.TEST_GOOGLE_LINK
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
internal class DatasetAssociationShellHostTest {
  @Test
  fun `a move started while the frame clock is paused completes after the resume`() = runTest {
    withSuite {
      fixture.links.state.value = DataOutcome.Success(TEST_GOOGLE_LINK)
      val harness = AssociationHarness(fixture, transitions, scope)
      fixture.controller.open(Dataset.Guest, DatasetAccess.Linked)
      harness.seedGuest(GUEST_SEED_ROWS + GUEST_USER_ROWS)
      val host = attach()

      // Activity.stop: the window recomposer stops producing frames, so the shell cannot leave.
      host.clock.pause()
      val move = harness.association.move()
      settle()

      assertIs<ActiveDataset.Closing>(fixture.controller.active.value)
      assertEquals(TransitionState.Working(TransitionKind.AssociationMove), transitions.state.value)

      scope.testScheduler.advanceTimeBy(24.hours)
      settle()

      assertTrue(move.isActive)
      assertIs<ActiveDataset.Closing>(fixture.controller.active.value)
      assertTrue(harness.reached.isEmpty())

      // Activity.start: the first frame lets the shell leave composition and the move go on.
      host.clock.resume()
      settle()

      assertNotNull(move.await())
      val google = assertIs<Dataset.Google>(fixture.openDataset())
      assertEquals(google, host.shownDataset)
      assertEquals(6, harness.reached.size)
      assertFalse(transitions.state.value is TransitionState.Failed)
    }
  }
}
