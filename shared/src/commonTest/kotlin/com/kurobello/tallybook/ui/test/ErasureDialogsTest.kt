package com.kurobello.tallybook.ui.test

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.ui.component.TallybookNoticeDialog
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarDuration
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarMessage
import com.kurobello.tallybook.core.ui.component.TallybookSnackbarStatus
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.erasure.ui.ErasureDialogs
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureActions
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureStep
import com.kurobello.tallybook.feature.profile.ui.EraseGoogleEntry
import com.kurobello.tallybook.feature.profile.ui.GoogleEraseEntryRow
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.erasure_confirm_body
import tallybook.shared.generated.resources.erasure_confirm_continue
import tallybook.shared.generated.resources.erasure_confirm_title
import tallybook.shared.generated.resources.erasure_final_confirm
import tallybook.shared.generated.resources.erasure_final_title
import tallybook.shared.generated.resources.erasure_profile_action
import tallybook.shared.generated.resources.erasure_requires_connection

private val OWNER = Dataset.Google(DatasetId.random(), "subject-a")
private val isIndicator = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
private val hasText = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
private val isButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

private class RecordingErasureActions : ErasureActions {
  val calls = mutableListOf<String>()

  override fun continueToFinal() {
    calls += "continue"
  }

  override fun cancel() {
    calls += "cancel"
  }

  override fun confirm() {
    calls += "confirm"
  }

  override fun retryResume() {
    calls += "retryResume"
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
class ErasureDialogsTest {
  private var action = ""
  private var requiresConnection = ""
  private var firstTitle = ""
  private var firstBody = ""
  private var next = ""
  private var finalTitle = ""
  private var erase = ""
  private var cancel = ""

  // The labels come from the same resources the dialogs draw, read where resources are available.
  @Composable
  private fun Labels() {
    action = stringResource(Res.string.erasure_profile_action)
    requiresConnection = stringResource(Res.string.erasure_requires_connection)
    firstTitle = stringResource(Res.string.erasure_confirm_title)
    firstBody = stringResource(Res.string.erasure_confirm_body)
    next = stringResource(Res.string.erasure_confirm_continue)
    finalTitle = stringResource(Res.string.erasure_final_title)
    erase = stringResource(Res.string.erasure_final_confirm)
    cancel = stringResource(Res.string.cancel)
  }

  private fun ComposeUiTest.showDialogs(
      step: ErasureStep,
      actions: ErasureActions = RecordingErasureActions(),
      message: TallybookSnackbarMessage? = null,
      onMessageAction: (Long) -> Unit = {},
  ) = setContent {
    TallybookTheme {
      Labels()
      ErasureDialogs(step, actions, message, onMessageDismissed = {}, onMessageAction)
    }
  }

  private fun ComposeUiTest.showEntry(entry: EraseGoogleEntry) = setContent {
    TallybookTheme {
      Labels()
      GoogleEraseEntryRow(entry)
    }
  }

  @Test
  fun onlineTheProfileEntryIsAButtonThatStarts() = runComposeUiTest {
    var starts = 0
    showEntry(EraseGoogleEntry(available = true) { starts++ })

    onNodeWithText(action).assertHasClickAction().performClick()

    onNodeWithText(requiresConnection).assertDoesNotExist()
    runOnIdle { assertEquals(1, starts) }
  }

  @Test
  fun offlineTheEntryIsAnInfoRowWithNoActionAndNoButtonRole() = runComposeUiTest {
    var starts = 0
    showEntry(EraseGoogleEntry(available = false) { starts++ })

    onNodeWithText(requiresConnection, useUnmergedTree = true).assertExists()
    onNode(hasContentDescription(requiresConnection), useUnmergedTree = true).assertExists()
    onNodeWithText(action).assertDoesNotExist()
    onAllNodes(hasClickAction(), useUnmergedTree = true).assertCountEquals(0)
    onAllNodes(isButton, useUnmergedTree = true).assertCountEquals(0)
    runOnIdle { assertEquals(0, starts) }
  }

  @Test
  fun theFirstQuestionHasItsTitleBodyAndTwoActionsAndNothingElse() = runComposeUiTest {
    val actions = RecordingErasureActions()
    showDialogs(ErasureStep.ConfirmFirst(OWNER), actions)

    onNodeWithText(firstTitle).assertExists()
    onNodeWithText(firstBody).assertExists()
    onAllNodes(hasText).assertCountEquals(4)
    onNodeWithText(next).assertIsEnabled().performClick()
    onNodeWithText(cancel).assertIsEnabled().performClick()

    runOnIdle { assertEquals(listOf("continue", "cancel"), actions.calls) }
  }

  @Test
  fun theFinalQuestionIsATitleWithNoBody() = runComposeUiTest {
    val actions = RecordingErasureActions()
    showDialogs(ErasureStep.ConfirmFinal(OWNER), actions)

    onNodeWithText(finalTitle).assertExists()
    onNodeWithText(firstBody).assertDoesNotExist()
    onAllNodes(hasText).assertCountEquals(3)
    onNodeWithText(erase).assertIsEnabled().performClick()
    onNodeWithText(cancel).assertIsEnabled().performClick()

    runOnIdle { assertEquals(listOf("confirm", "cancel"), actions.calls) }
  }

  @Test
  fun whileAuthenticatingAndRunningBothActionsAreOffAndTheSpinnerShows() = runComposeUiTest {
    val actions = RecordingErasureActions()
    var shown by mutableStateOf<ErasureStep>(ErasureStep.Authenticating)
    setContent {
      TallybookTheme {
        Labels()
        ErasureDialogs(shown, actions, null, onMessageDismissed = {}, onMessageAction = {})
      }
    }
    listOf(ErasureStep.Authenticating, ErasureStep.Running).forEach { step ->
      runOnIdle { shown = step }

      onNode(isIndicator).assertExists()
      onNodeWithText(erase).assertIsNotEnabled().performClick()
      onNodeWithText(cancel).assertIsNotEnabled().performClick()
      onNodeWithText(firstTitle).assertDoesNotExist()

      runOnIdle { assertEquals(emptyList(), actions.calls, "$step") }
    }
  }

  @Test
  fun noDialogShowsWhileIdle() = runComposeUiTest {
    showDialogs(ErasureStep.Idle)

    onNodeWithText(firstTitle).assertDoesNotExist()
    onNodeWithText(finalTitle).assertDoesNotExist()
    onNode(isIndicator).assertDoesNotExist()
  }

  @Test
  fun aFailureShowsInsideTheFinalQuestionWithTheEraseActionEnabledAgain() = runComposeUiTest {
    showDialogs(ErasureStep.ConfirmFinal(OWNER), message = FAILURE)

    onNodeWithText(FAILURE.message).assertExists()
    onNodeWithText(erase).assertIsEnabled()
    onNode(isIndicator).assertDoesNotExist()
  }

  @Test
  fun theResumeFailureOffersItsRetryAndAnsweringItCallsBack() = runComposeUiTest {
    val tokens = mutableListOf<Long>()
    showDialogs(
        ErasureStep.Idle,
        message = FAILURE.copy(actionLabel = "Reintentar"),
        onMessageAction = { tokens += it },
    )

    onNodeWithText(FAILURE.message).assertExists()
    onNodeWithText("Reintentar").performClick()

    runOnIdle { assertEquals(listOf(FAILURE.token), tokens) }
  }

  @Test
  fun theNoticeDialogHasOneButtonAndConfirmsOnce() = runComposeUiTest {
    var confirms = 0
    setContent {
      TallybookTheme {
        TallybookNoticeDialog(
            visible = true,
            title = "Notice title",
            message = "Notice message",
            buttonLabel = "Got it",
            onConfirm = { confirms++ },
        )
      }
    }

    onNodeWithText("Notice title").assertExists()
    onNodeWithText("Notice message").assertExists()
    onAllNodes(hasClickAction()).assertCountEquals(1)
    onNodeWithText("Got it").performClick()

    runOnIdle { assertEquals(1, confirms) }
  }
}
