package com.kurobello.tallybook.ui.test

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.kurobello.tallybook.core.ui.component.TallybookBusyButton
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import kotlin.test.Test
import kotlin.test.assertEquals

private val isIndicator = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

class TallybookBusyButtonTest {

  @OptIn(ExperimentalTestApi::class)
  @Test
  fun busyShowsTheIndicatorKeepsTheLabelReadableAndIgnoresClicks() = runComposeUiTest {
    var clicks = 0
    setContent {
      TallybookTheme {
        TallybookBusyButton(onClick = { clicks += 1 }, busy = true) { TallybookText("Pay") }
      }
    }

    onNodeWithText("Pay").assertIsNotEnabled().performClick()

    onNode(isIndicator).assertExists()
    runOnIdle { assertEquals(0, clicks) }
  }

  @OptIn(ExperimentalTestApi::class)
  @Test
  fun idleHasNoIndicatorAndClicks() = runComposeUiTest {
    var clicks = 0
    setContent {
      TallybookTheme {
        TallybookBusyButton(onClick = { clicks += 1 }, busy = false) { TallybookText("Pay") }
      }
    }

    onNodeWithText("Pay").performClick()

    onNode(isIndicator).assertDoesNotExist()
    runOnIdle { assertEquals(1, clicks) }
  }

  @OptIn(ExperimentalTestApi::class)
  @Test
  fun theLabelAndTheIndicatorAreCenteredInAFullWidthButton() = runComposeUiTest {
    var busy by mutableStateOf(false)
    setContent {
      TallybookTheme {
        TallybookBusyButton(onClick = {}, busy = busy, modifier = Modifier.fillMaxWidth()) {
          TallybookText("Pay")
        }
      }
    }
    val button = onNode(hasText("Pay") and hasClickAction()).fetchSemanticsNode().boundsInRoot
    val label = onNodeWithText("Pay", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    assertEquals(button.center.x, label.center.x, absoluteTolerance = 1f)

    busy = true
    waitForIdle()

    val indicator = onNode(isIndicator, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    assertEquals(button.center.x, indicator.center.x, absoluteTolerance = 1f)
  }

  @OptIn(ExperimentalTestApi::class)
  @Test
  fun theSizeDoesNotChangeWhileBusy() = runComposeUiTest {
    var busy by mutableStateOf(false)
    setContent {
      TallybookTheme { TallybookBusyButton(onClick = {}, busy = busy) { TallybookText("Pay") } }
    }
    val button = onNode(hasText("Pay"))
    val idle = button.fetchSemanticsNode().size

    busy = true
    waitForIdle()

    assertEquals(idle, button.fetchSemanticsNode().size)
  }
}
