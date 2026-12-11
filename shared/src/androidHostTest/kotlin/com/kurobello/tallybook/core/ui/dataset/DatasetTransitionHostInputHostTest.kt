package com.kurobello.tallybook.core.ui.dataset

import androidx.activity.ComponentActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState
import com.kurobello.tallybook.core.data.dataset.TransitionKind
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@OptIn(ExperimentalTestApi::class)
internal class DatasetTransitionHostInputHostTest {
  @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

  private var state by mutableStateOf<TransitionState>(TransitionState.Idle(null))
  private var contentBackPresses = 0
  private var contentFocused = false
  private val contentFocus = FocusRequester()

  private fun setHost(content: @Composable () -> Unit = { ProbeContent() }) {
    composeRule.setContent {
      TallybookTheme { DatasetTransitionHost(state = state, onRetrySelection = {}, content) }
    }
  }

  @Composable
  private fun ProbeContent() {
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = true,
        onBackCompleted = { contentBackPresses++ },
    )
    Column {
      TallybookText(
          text = "Content",
          modifier =
              Modifier.focusRequester(contentFocus)
                  .onFocusChanged { contentFocused = it.isFocused }
                  .focusable(),
      )
    }
  }

  private fun show(next: TransitionState) {
    composeRule.runOnIdle { state = next }
    composeRule.waitForIdle()
  }

  private fun pressBack() = composeRule.runOnUiThread {
    composeRule.activity.onBackPressedDispatcher.onBackPressed()
  }

  private fun requestContentFocus(): Boolean {
    var granted = false
    composeRule.runOnIdle { granted = contentFocus.requestFocus() }
    composeRule.waitForIdle()
    return granted
  }

  private fun pressTab() {
    composeRule.onRoot().performKeyInput { pressKey(Key.Tab) }
    composeRule.waitForIdle()
  }

  @Test
  fun `back does not reach the content while a blocking screen shows and works once it is gone`() {
    setHost()
    pressBack()
    assertEquals(1, contentBackPresses)

    show(TransitionState.Working(TransitionKind.EraseGoogleAccount))
    pressBack()
    assertEquals(1, contentBackPresses)

    show(TransitionState.Idle(null))
    pressBack()
    assertEquals(2, contentBackPresses)
  }

  @Test
  fun `back does not reach the content behind a failure screen`() {
    setHost()
    show(TransitionState.Failed(TransitionKind.Switch) {})

    pressBack()

    assertEquals(0, contentBackPresses)
  }

  @Test
  fun `back stays out of a content handler that registers after the blocking screen appeared`() {
    var showLateHandler by mutableStateOf(false)
    setHost {
      if (showLateHandler) {
        NavigationBackHandler(
            state = rememberNavigationEventState(NavigationEventInfo.None),
            isBackEnabled = true,
            onBackCompleted = { contentBackPresses++ },
        )
      }
    }
    show(TransitionState.Working(TransitionKind.Switch))
    composeRule.runOnIdle { showLateHandler = true }
    composeRule.waitForIdle()

    pressBack()

    assertEquals(0, contentBackPresses)
  }

  @Test
  fun `a transition that draws its own progress leaves back with the content`() {
    setHost()
    show(TransitionState.Working(TransitionKind.EraseGuest))

    pressBack()

    assertEquals(1, contentBackPresses)
  }

  @Test
  fun `focus stays out of the content while a blocking screen shows and works once it is gone`() {
    setHost()
    assertTrue(requestContentFocus())
    assertTrue(contentFocused)
    show(TransitionState.Working(TransitionKind.EraseGoogleAccount))
    assertFalse(contentFocused)

    assertFalse(requestContentFocus())
    pressTab()
    assertFalse(contentFocused)

    show(TransitionState.Idle(null))
    assertTrue(requestContentFocus())
    assertTrue(contentFocused)
  }

  @Test
  fun `tab does not move focus into the content behind a failure screen`() {
    setHost()
    show(TransitionState.Failed(TransitionKind.Switch) {})

    pressTab()

    assertFalse(contentFocused)
  }

  @Test
  fun `a transition that draws its own progress leaves focus with the content`() {
    setHost()
    show(TransitionState.Working(TransitionKind.EraseGuest))

    assertTrue(requestContentFocus())
    assertTrue(contentFocused)
  }
}
