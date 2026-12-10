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
import androidx.compose.ui.test.onNodeWithText
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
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

    state = TransitionState.Working(TransitionKind.EraseGoogleAccount)
    composeRule.waitForIdle()
    composeRule.onNodeWithText(CONTENT_LABEL).assertDoesNotExist()
    composeRule
        .onNode(
            hasText(working) and
                SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        )
        .assertExists()

    state = TransitionState.Idle(null)
    composeRule.waitForIdle()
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

    state = TransitionState.Failed(TransitionKind.Switch) {}
    composeRule.waitForIdle()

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

  private companion object {
    const val CONTENT_LABEL = "Open profile"
  }
}
