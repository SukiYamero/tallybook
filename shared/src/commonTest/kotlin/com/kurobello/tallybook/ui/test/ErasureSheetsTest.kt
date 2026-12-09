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
import com.kurobello.tallybook.core.data.dataset.GuestCopyState
import com.kurobello.tallybook.core.data.dataset.RetainedFacts
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.erasure.ui.CompletionSheetContent
import com.kurobello.tallybook.feature.erasure.ui.ExplainSheetContent
import com.kurobello.tallybook.feature.erasure.ui.PendingSheetContent
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureActions
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureBlock
import com.kurobello.tallybook.feature.erasure.viewmodel.ErasureStep
import com.kurobello.tallybook.feature.erasure.viewmodel.PendingErase
import kotlin.test.Test
import kotlin.test.assertEquals
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.erasure_done_open_permissions
import tallybook.shared.generated.resources.erasure_explain_continue
import tallybook.shared.generated.resources.erasure_explain_guest_copy_diverged
import tallybook.shared.generated.resources.erasure_explain_offline
import tallybook.shared.generated.resources.erasure_explain_protected
import tallybook.shared.generated.resources.erasure_explain_shared_files
import tallybook.shared.generated.resources.erasure_explain_untouched
import tallybook.shared.generated.resources.erasure_pending_not_now
import tallybook.shared.generated.resources.erasure_pending_other_body
import tallybook.shared.generated.resources.erasure_pending_sign_in
import tallybook.shared.generated.resources.retry

private val OWNER = Dataset.Google(DatasetId.random(), "subject-a")
private val isIndicator = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)

private class RecordingErasureActions : ErasureActions {
  val calls = mutableListOf<String>()

  override fun start() = record("start")

  override fun continueToFinal() = record("continue")

  override fun cancel() = record("cancel")

  override fun confirm() = record("confirm")

  override fun dismissResult() = record("dismiss")

  override fun retry() = record("retry")

  override fun signInAsOwner() = record("signIn")

  override fun notNow() = record("notNow")

  private fun record(call: String) {
    calls += call
  }
}

@OptIn(ExperimentalTestApi::class)
class ErasureSheetsTest {
  private fun ComposeUiTest.show(content: @Composable () -> Unit) = setContent {
    TallybookTheme { content() }
  }

  private val ready =
      ErasureStep.Explain(
          OWNER,
          RetainedFacts(hasProtectedCopy = true, guestCopy = GuestCopyState.Diverged),
          block = null,
          email = "a@example.com",
      )

  @Test
  fun theConfirmationListsExactlyWhatTheFactsFlagAndContinues() = runComposeUiTest {
    val actions = RecordingErasureActions()
    var protected = ""
    var diverged = ""
    var untouched = ""
    var shared = ""
    var offline = ""
    var next = ""
    show {
      protected = stringResource(Res.string.erasure_explain_protected)
      diverged = stringResource(Res.string.erasure_explain_guest_copy_diverged)
      untouched = stringResource(Res.string.erasure_explain_untouched)
      shared = stringResource(Res.string.erasure_explain_shared_files)
      offline = stringResource(Res.string.erasure_explain_offline)
      next = stringResource(Res.string.erasure_explain_continue)
      ExplainSheetContent(ready, actions)
    }

    onNodeWithText(protected).assertExists()
    onNodeWithText(diverged).assertExists()
    onNodeWithText(untouched).assertExists()
    onNodeWithText(shared).assertExists()
    onNodeWithText(offline).assertDoesNotExist()
    onNodeWithText(next).assertIsEnabled().performClick()

    runOnIdle { assertEquals(listOf("continue"), actions.calls) }
  }

  @Test
  fun offlineDisablesContinueAndSaysWhy() = runComposeUiTest {
    val actions = RecordingErasureActions()
    val offline = ErasureStep.Explain(owner = null, facts = null, block = ErasureBlock.Offline)
    var note = ""
    var next = ""
    show {
      note = stringResource(Res.string.erasure_explain_offline)
      next = stringResource(Res.string.erasure_explain_continue)
      ExplainSheetContent(offline, actions)
    }

    onNodeWithText(note).assertExists()
    onNodeWithText(next).assertIsNotEnabled().performClick()

    runOnIdle { assertEquals(emptyList(), actions.calls) }
  }

  @Test
  fun theCompletionOffersGooglePermissionsAndCloses() = runComposeUiTest {
    var opened = 0
    var open = ""
    show {
      open = stringResource(Res.string.erasure_done_open_permissions)
      CompletionSheetContent(onOpenPermissions = { opened++ }, onClose = {})
    }

    onNodeWithText(open).performClick()

    runOnIdle { assertEquals(1, opened) }
  }

  @Test
  fun theOwnersPendingSheetRetriesAndShowsTheSpinnerWhileAuthenticating() = runComposeUiTest {
    val actions = RecordingErasureActions()
    var retry = ""
    show {
      retry = stringResource(Res.string.retry)
      PendingSheetContent(PendingErase(OWNER, true, true), busy = true, actions = actions)
    }

    onNode(isIndicator).assertExists()
    onNodeWithText(retry).assertIsNotEnabled().performClick()

    runOnIdle { assertEquals(emptyList(), actions.calls) }
  }

  @Test
  fun anotherAccountsPendingSheetOffersTheSignInAndNotRetry() = runComposeUiTest {
    val actions = RecordingErasureActions()
    var body = ""
    var signIn = ""
    var notNow = ""
    var retry = ""
    show {
      body = stringResource(Res.string.erasure_pending_other_body)
      signIn = stringResource(Res.string.erasure_pending_sign_in)
      notNow = stringResource(Res.string.erasure_pending_not_now)
      retry = stringResource(Res.string.retry)
      PendingSheetContent(PendingErase(OWNER, false, false), busy = false, actions = actions)
    }

    onNodeWithText(body).assertExists()
    onNodeWithText(retry).assertDoesNotExist()
    onNodeWithText(signIn).assertIsEnabled().performClick()
    onNodeWithText(notNow).performClick()

    runOnIdle { assertEquals(listOf("signIn", "notNow"), actions.calls) }
  }
}
