package com.kurobello.tallybook.ui.test

import androidx.compose.runtime.Composable
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarDuration
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarMessage
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarStatus
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.guesterase.ui.GuestEraseDialog
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseActions
import com.kurobello.tallybook.feature.guesterase.viewmodel.GuestEraseUiState
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.profile_guest_erase_confirm

private val isIndicator = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

private class RecordingActions : GuestEraseActions {
  var confirms = 0
  var dismisses = 0

  override fun onConfirm() {
    confirms++
  }

  override fun onDismiss() {
    dismisses++
  }
}

private val FAILURE =
    TallybookSnackbarMessage(
        token = 1,
        revision = 0,
        message = "The erase failed",
        duration = TallybookSnackbarDuration.Indefinite,
        status = TallybookSnackbarStatus.Error,
    )

@OptIn(ExperimentalTestApi::class)
class GuestEraseDialogTest {
  private var confirm = ""
  private var cancel = ""

  // The labels come from the same resources the dialog draws, read where resources are available.
  private fun ComposeUiTest.show(
      state: GuestEraseUiState,
      actions: GuestEraseActions = RecordingActions(),
      message: TallybookSnackbarMessage? = null,
  ) = setContent {
    TallybookTheme {
      Labels()
      GuestEraseDialog(state, actions, message, onMessageDismissed = {})
    }
  }

  @Composable
  private fun Labels() {
    confirm = stringResource(Res.string.profile_guest_erase_confirm)
    cancel = stringResource(Res.string.cancel)
  }

  @Test
  fun aClosedDialogShowsNothing() = runComposeUiTest {
    show(GuestEraseUiState())

    onNode(isIndicator).assertDoesNotExist()
    onNodeWithText(confirm).assertDoesNotExist()
  }

  @Test
  fun anOpenDialogConfirmsAndCancels() = runComposeUiTest {
    val actions = RecordingActions()
    show(GuestEraseUiState(isConfirming = true), actions)

    onNodeWithText(confirm).assertIsEnabled().performClick()
    onNodeWithText(cancel).assertIsEnabled().performClick()

    runOnIdle { assertEquals(1 to 1, actions.confirms to actions.dismisses) }
  }

  @Test
  fun whileErasingTheSpinnerShowsAndBothButtonsAreDisabled() = runComposeUiTest {
    val actions = RecordingActions()
    show(GuestEraseUiState(isConfirming = true, isErasing = true), actions)

    onNode(isIndicator).assertExists()
    onNodeWithText(confirm).assertIsNotEnabled().performClick()
    onNodeWithText(cancel).assertIsNotEnabled().performClick()

    runOnIdle { assertEquals(0 to 0, actions.confirms to actions.dismisses) }
  }

  @Test
  fun aFailureShowsItsMessageInsideTheOpenDialogWithBothButtonsEnabled() = runComposeUiTest {
    show(GuestEraseUiState(isConfirming = true), message = FAILURE)

    onNodeWithText(FAILURE.message).assertExists()
    onNodeWithText(confirm).assertIsEnabled()
    onNodeWithText(cancel).assertIsEnabled()
    onNode(isIndicator).assertDoesNotExist()
  }
}
