package com.kurobello.tallybook.core.ui.dataset

import androidx.compose.foundation.clickable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.kurobello.tallybook.core.data.dataset.StartupSelection
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import kotlin.test.assertEquals
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erasure_google_working
import tallybook.shared.generated.resources.retry

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
internal class DatasetTransitionHostSemanticsHostTest {
  @get:Rule val composeRule = createComposeRule()

  @Test
  fun `a blocking screen hides the content from accessibility without recomposing it away`() {
    val working = runBlocking { getString(Res.string.erasure_google_working) }
    var state by mutableStateOf<TransitionState>(TransitionState.Idle(null))
    var compositions = 0
    composeRule.setContent {
      TallybookTheme {
        DatasetTransitionHost(state = state, onRetrySelection = {}) {
          remember { compositions++ }
          TallybookText(text = CONTENT_LABEL, modifier = Modifier.clickable {})
        }
      }
    }

    composeRule.onNodeWithText(CONTENT_LABEL).assertHasClickAction()

    composeRule.runOnIdle { state = TransitionState.Working(TransitionKind.EraseGoogleAccount) }
    composeRule.onNodeWithText(CONTENT_LABEL).assertDoesNotExist()
    composeRule
        .onNode(
            hasText(working) and
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        )
        .assertExists()

    composeRule.runOnIdle { state = TransitionState.Idle(null) }
    composeRule.onNodeWithText(CONTENT_LABEL).assertHasClickAction()
    assertEquals(1, compositions)
  }

  @Test
  fun `a failure screen hides the content from accessibility`() {
    var state by mutableStateOf<TransitionState>(TransitionState.Idle(null))
    composeRule.setContent {
      TallybookTheme {
        DatasetTransitionHost(state = state, onRetrySelection = {}) {
          TallybookText(text = CONTENT_LABEL, modifier = Modifier.clickable {})
        }
      }
    }

    composeRule.runOnIdle { state = TransitionState.Failed(TransitionKind.Switch) {} }

    composeRule.onNodeWithText(CONTENT_LABEL).assertDoesNotExist()
  }

  @Test
  fun `a transition that draws its own progress leaves the content reachable`() {
    composeRule.setContent {
      TallybookTheme {
        DatasetTransitionHost(
            state = TransitionState.Working(TransitionKind.EraseGuest),
            onRetrySelection = {},
        ) {
          TallybookText(text = CONTENT_LABEL, modifier = Modifier.clickable {})
        }
      }
    }

    composeRule.onNodeWithText(CONTENT_LABEL).assertHasClickAction()
  }

  @Test
  fun `a failure that draws no screen leaves the content reachable`() {
    composeRule.setContent {
      TallybookTheme {
        DatasetTransitionHost(
            state = TransitionState.Failed(TransitionKind.EraseGoogleAccount) {},
            onRetrySelection = {},
        ) {
          TallybookText(text = CONTENT_LABEL, modifier = Modifier.clickable {})
        }
      }
    }

    composeRule.onNodeWithText(CONTENT_LABEL).assertHasClickAction()
  }

  @Test
  fun `a startup error dialog leaves the content reachable`() {
    composeRule.setContent {
      TallybookTheme {
        DatasetTransitionHost(
            state =
                TransitionState.Idle(
                    StartupSelection.GuestWithError(DataError.Unknown(RuntimeException()))
                ),
            onRetrySelection = {},
        ) {
          TallybookText(text = CONTENT_LABEL, modifier = Modifier.clickable {})
        }
      }
    }

    composeRule.onNodeWithText(CONTENT_LABEL).assertHasClickAction()
  }

  @Test
  fun `the content is hidden exactly when a blocking screen is drawn`() {
    val retry = runBlocking { getString(Res.string.retry) }
    var state by mutableStateOf<TransitionState>(TransitionState.Idle(null))
    composeRule.setContent {
      TallybookTheme {
        DatasetTransitionHost(state = state, onRetrySelection = {}) {
          TallybookText(text = CONTENT_LABEL, modifier = Modifier.clickable {})
        }
      }
    }
    val states =
        TransitionKind.entries.flatMap {
          listOf(TransitionState.Working(it), TransitionState.Failed(it) {})
        }

    states.forEach { next ->
      composeRule.runOnIdle { state = next }
      val drawsScreen =
          composeRule
              .onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo))
              .fetchSemanticsNodes()
              .isNotEmpty() ||
              composeRule.onAllNodesWithText(retry).fetchSemanticsNodes().isNotEmpty()
      val contentHidden =
          composeRule.onAllNodesWithText(CONTENT_LABEL).fetchSemanticsNodes().isEmpty()
      assertEquals(drawsScreen, contentHidden, "$next")
    }
  }

  private companion object {
    const val CONTENT_LABEL = "Open profile"
  }
}
