package com.kurobello.tallybook.core.ui.dataset

import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalInputModeManager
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

/**
 * The Back tests that register the probe first only show the screen consumes Back; the one where
 * the content registers after the screen appears is what guards the handler's priority.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@OptIn(ExperimentalTestApi::class)
internal class DatasetTransitionHostInputHostTest {
  @get:Rule val composeRule = createAndroidComposeRule<ComponentActivity>()

  private enum class Shape {
    Plain,
    Scrolling,
    Grouped,
  }

  private var state by mutableStateOf<TransitionState>(TransitionState.Idle(null))
  private var shape by mutableStateOf(Shape.Plain)
  private var withHost by mutableStateOf(true)
  private var contentBackPresses = 0
  private var contentClicks = 0
  private var contentFocused = false
  private var fieldFocused = false
  private val contentFocus = FocusRequester()
  private val fieldFocus = FocusRequester()
  private var inputModeManager: InputModeManager? = null

  private fun setHost(content: @Composable () -> Unit = { ProbeContent() }) {
    composeRule.setContent {
      inputModeManager = LocalInputModeManager.current
      TallybookTheme {
        if (withHost) {
          DatasetTransitionHost(state = state, onRetrySelection = {}) { key(shape) { content() } }
        } else {
          key(shape) { content() }
        }
      }
    }
  }

  @Composable
  private fun ProbeContent() {
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = true,
        onBackCompleted = { contentBackPresses++ },
    )
    val container =
        when (shape) {
          Shape.Plain -> Modifier
          Shape.Scrolling -> Modifier.verticalScroll(rememberScrollState())
          Shape.Grouped -> Modifier.focusGroup()
        }
    Column(modifier = container) {
      TallybookText(
          text = "Content",
          modifier =
              Modifier.focusRequester(contentFocus)
                  .onFocusChanged { contentFocused = it.isFocused }
                  .clickable { contentClicks++ },
      )
      val text = remember { mutableStateOf("") }
      BasicTextField(
          value = text.value,
          onValueChange = { text.value = it },
          modifier =
              Modifier.focusRequester(fieldFocus).onFocusChanged { fieldFocused = it.isFocused },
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

  private fun requestFocus(requester: FocusRequester): Boolean {
    var granted = false
    composeRule.runOnIdle { granted = requester.requestFocus() }
    composeRule.waitForIdle()
    return granted
  }

  private fun press(key: Key) {
    composeRule.onRoot().performKeyInput { pressKey(key) }
    composeRule.waitForIdle()
  }

  // Robolectric reports keyboard mode, and `requestInputMode` cannot switch to touch on Android.
  private fun enterTouchMode() {
    composeRule.runOnUiThread {
      val composeView = findComposeView(composeRule.activity.window.decorView)
      composeView.javaClass
          .getMethod("onTouchModeChanged", Boolean::class.java)
          .invoke(composeView, true)
    }
    composeRule.waitForIdle()
    assertEquals(InputMode.Touch, inputModeManager?.inputMode)
  }

  private fun findComposeView(view: View): View {
    if (view.javaClass.simpleName == "AndroidComposeView") return view
    if (view is ViewGroup) {
      for (index in 0 until view.childCount) {
        runCatching {
          return findComposeView(view.getChildAt(index))
        }
      }
    }
    error("no compose view")
  }

  private fun setKeyboardMode() {
    composeRule.runOnIdle { inputModeManager?.requestInputMode(InputMode.Keyboard) }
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

  private fun forEachShape(block: (Shape) -> Unit) {
    setHost()
    setKeyboardMode()
    Shape.entries.forEach { next ->
      composeRule.runOnIdle {
        state = TransitionState.Idle(null)
        shape = next
        contentFocused = false
        fieldFocused = false
        contentClicks = 0
      }
      composeRule.waitForIdle()
      block(next)
    }
  }

  @Test
  fun `tab reaches the content while idle`() = forEachShape { shape ->
    press(Key.Tab)

    assertTrue(contentFocused, "$shape")
  }

  @Test
  fun `focus stays out of every kind of content container while a blocking screen shows`() =
      forEachShape { shape ->
        assertTrue(requestFocus(contentFocus), "$shape")

        show(TransitionState.Working(TransitionKind.EraseGoogleAccount))
        assertFalse(contentFocused, "$shape: focus left in the content")
        requestFocus(contentFocus)
        assertFalse(contentFocused, "$shape: a direct request reached the content")
        press(Key.Tab)
        assertFalse(contentFocused, "$shape: Tab entered the content")
        press(Key.Enter)
        assertEquals(0, contentClicks, "$shape: Enter activated the content")

        show(TransitionState.Idle(null))
        assertTrue(requestFocus(contentFocus), "$shape: focus does not work after")
        assertTrue(contentFocused, "$shape")
      }

  @Test
  fun `a text field that had focus loses it when a blocking screen starts`() =
      forEachShape { shape ->
        assertTrue(requestFocus(fieldFocus), "$shape")
        assertTrue(fieldFocused, "$shape")

        show(TransitionState.Failed(TransitionKind.Switch) {})

        assertFalse(fieldFocused, "$shape")
      }

  @Test
  fun `tab does not move focus into the content behind a failure screen`() {
    setHost()
    setKeyboardMode()
    show(TransitionState.Failed(TransitionKind.Switch) {})

    press(Key.Tab)
    press(Key.Tab)

    assertFalse(contentFocused)
  }

  @Test
  fun `a transition that draws its own progress leaves focus with the content`() {
    setHost()
    show(TransitionState.Working(TransitionKind.EraseGuest))

    assertTrue(requestFocus(contentFocus))
    assertTrue(contentFocused)
  }

  @Test
  fun `while idle in touch mode a clickable is not focusable, as without the host`() {
    withHost = false
    setHost()
    enterTouchMode()
    val withoutHost = requestFocus(contentFocus)

    composeRule.runOnIdle { withHost = true }
    composeRule.waitForIdle()
    enterTouchMode()

    assertFalse(withoutHost)
    assertEquals(withoutHost, requestFocus(contentFocus))
  }
}
