package com.kurobello.tallybook.core.ui.feedback

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.ui.movimiento.AddMovimientoSheetSession
import com.kurobello.tallybook.core.ui.navigation.PrimaryModalCoordinator
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.movimientos.viewmodel.managementMovimiento
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.movimiento_deleted
import tallybook.shared.generated.resources.movimiento_undo

private const val PAST_ANY_TIMEOUT_MILLIS = 60_000L

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
internal class ManagementFeedbackAppModalCoverHostTest {
  @get:Rule val composeRule = createComposeRule()

  @Test
  fun `feedback under an app modal is neither shown nor expired and appears once uncovered`() {
    val message = runBlocking { getString(Res.string.movimiento_deleted) }
    val undo = runBlocking { getString(Res.string.movimiento_undo) }
    val queue = ManagementFeedbackQueue(CoroutineScope(Dispatchers.Unconfined)) { error("unused") }
    val modals = PrimaryModalCoordinator(AddMovimientoSheetSession()) { false }
    var isCovered by mutableStateOf(true)
    queue.enqueue(
        ManagementOutcome(
            ManagementSubject.Movimiento,
            ManagementFeedbackKind.Deleted,
            UndoSnapshot.OfMovimiento(managementMovimiento()),
        )
    )
    composeRule.setContent {
      TallybookTheme {
        CompositionLocalProvider(LocalAppModalCover provides isCovered) {
          val state by queue.state.collectAsState()
          ManagementFeedbackRoute(state, queue, modals, 0.dp, onOpenBudgets = {})
        }
      }
    }

    composeRule.onNodeWithText(message).assertDoesNotExist()
    composeRule.mainClock.advanceTimeBy(PAST_ANY_TIMEOUT_MILLIS)
    composeRule.onNodeWithText(message).assertDoesNotExist()
    composeRule.runOnIdle { assertEquals(1, queue.state.value.feedbackQueue.size) }

    composeRule.runOnIdle { isCovered = false }
    composeRule.onNodeWithText(message).assertExists()
    composeRule.onNodeWithText(undo).assertExists()

    composeRule.mainClock.advanceTimeBy(PAST_ANY_TIMEOUT_MILLIS)
    composeRule.runOnIdle { assertEquals(0, queue.state.value.feedbackQueue.size) }
  }
}
