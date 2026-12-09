package com.kurobello.tallybook.feature.sync.ui

import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.kurobello.tallybook.core.model.sync.AssociationCounts
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.sync.viewmodel.CopyAge
import com.kurobello.tallybook.feature.sync.viewmodel.CopyCard
import com.kurobello.tallybook.feature.sync.viewmodel.CopyComparison
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyChoiceActions
import com.kurobello.tallybook.feature.sync.viewmodel.WholeCopyStep
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.getString
import org.junit.Rule
import org.junit.Test
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.choice_card_drive_unreadable
import tallybook.shared.generated.resources.choice_keep
import tallybook.shared.generated.resources.choice_not_now
import tallybook.shared.generated.resources.choice_use_drive

private class RecordingActions : WholeCopyChoiceActions {
  val calls = mutableListOf<String>()

  override fun onKeepThisPhone() {
    calls += "keep"
  }

  override fun onAskUseDrive() {
    calls += "ask"
  }

  override fun onConfirmUseDrive() {
    calls += "confirm"
  }

  override fun onCancelUseDrive() {
    calls += "cancel"
  }

  override fun onRetry() {
    calls += "retry"
  }

  override fun onNotNow() {
    calls += "notNow"
  }
}

private val phone =
    CopyCard(CopyAge.JustNow, null, AssociationCounts(12, 2, 5), currencies = listOf("COP"))
private val drive =
    CopyCard(CopyAge.Hours(3), "····ab12", AssociationCounts(7, 1, 4), currencies = listOf("COP"))

class WholeCopyChoiceSheetTest {

  @get:Rule val composeRule = createComposeRule()

  private val actions = RecordingActions()

  private fun show(step: WholeCopyStep) {
    composeRule.setContent { TallybookTheme { WholeCopyChoiceContent(step, actions) } }
  }

  private fun label(resource: org.jetbrains.compose.resources.StringResource): String =
      runBlocking {
        getString(resource)
      }

  @Test
  fun keepingThisPhoneIsTheFocusedFirstActionAndUsingDriveIsSecondary() {
    show(WholeCopyStep.Compare(CopyComparison(phone, drive)))
    val keep = composeRule.onNodeWithText(label(Res.string.choice_keep))
    val useDrive = composeRule.onNodeWithText(label(Res.string.choice_use_drive))

    keep.assertHasClickAction().assertIsFocused()
    useDrive.assertHasClickAction().assertIsNotFocused()
    assertTrue(
        keep.fetchSemanticsNode().boundsInRoot.top < useDrive.fetchSemanticsNode().boundsInRoot.top
    )
    composeRule.onNodeWithText(label(Res.string.choice_not_now)).assertHasClickAction()
  }

  @Test
  fun eachActionCallsOnlyItsOwnHandler() {
    show(WholeCopyStep.Compare(CopyComparison(phone, drive)))

    composeRule.onNodeWithText(label(Res.string.choice_keep)).performClick()
    composeRule.onNodeWithText(label(Res.string.choice_use_drive)).performClick()
    composeRule.onNodeWithText(label(Res.string.choice_not_now)).performClick()

    composeRule.runOnIdle { assertEquals(listOf("keep", "ask", "notNow"), actions.calls) }
  }

  @Test
  fun withoutAReadableDriveCopyOnlyKeepingThisPhoneIsOffered() {
    show(WholeCopyStep.Compare(CopyComparison(phone, drive = null)))

    composeRule.onNodeWithText(label(Res.string.choice_card_drive_unreadable)).assertExists()
    composeRule.onNodeWithText(label(Res.string.choice_keep)).assertIsFocused()
    composeRule.onNodeWithText(label(Res.string.choice_use_drive)).assertDoesNotExist()
  }
}
