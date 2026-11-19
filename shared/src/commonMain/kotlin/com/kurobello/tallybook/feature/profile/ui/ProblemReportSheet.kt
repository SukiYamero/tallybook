package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import com.composables.icons.lucide.Bug
import com.composables.icons.lucide.Lucide
import com.kurobello.tallybook.core.model.PROBLEM_REPORT_MESSAGE_MAX
import com.kurobello.tallybook.core.ui.component.ModalBottomSheetCallbacks
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookFieldMessage
import com.kurobello.tallybook.core.ui.component.TallybookModalBottomSheet
import com.kurobello.tallybook.core.ui.component.TallybookSheetForm
import com.kurobello.tallybook.core.ui.component.TallybookSheetFormLayout
import com.kurobello.tallybook.core.ui.component.TallybookSheetTitle
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextButton
import com.kurobello.tallybook.core.ui.component.TallybookTextField
import com.kurobello.tallybook.core.ui.component.rememberTallybookTapFeedback
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.profile.viewmodel.ProblemReportAvailability
import com.kurobello.tallybook.feature.profile.viewmodel.ProblemReportForm
import com.kurobello.tallybook.feature.profile.viewmodel.ProblemReportMessageError
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileActions
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileSheetKind
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.cancel
import tallybook.shared.generated.resources.problem_report_email_invalid
import tallybook.shared.generated.resources.problem_report_email_label
import tallybook.shared.generated.resources.problem_report_error
import tallybook.shared.generated.resources.problem_report_limit
import tallybook.shared.generated.resources.problem_report_message_blank
import tallybook.shared.generated.resources.problem_report_message_label
import tallybook.shared.generated.resources.problem_report_message_too_long
import tallybook.shared.generated.resources.problem_report_send
import tallybook.shared.generated.resources.profile_report_problem

private const val MESSAGE_MIN_LINES = 4

@Composable
internal fun ReportProblemRow(enabled: Boolean, actions: ProfileActions) {
  val interactionSource = remember { MutableInteractionSource() }
  val isPressed by interactionSource.collectIsPressedAsState()
  val tapFeedback = rememberTallybookTapFeedback()
  TallybookSurface(
      modifier =
          Modifier.fillMaxWidth()
              .defaultMinSize(minHeight = TallybookTheme.dimensions.minimumTouchTarget)
              .clickable(
                  enabled = enabled,
                  interactionSource = interactionSource,
                  indication = null,
                  role = Role.Button,
                  onClick = {
                    tapFeedback.trigger()
                    actions.onOpenSheet(ProfileSheetKind.PROBLEM_REPORT)
                  },
              ),
      isPressed = isPressed,
      hasTapFeedback = tapFeedback.isActive,
  ) {
    Row(
        modifier = Modifier.padding(TallybookTheme.spacing.space16),
        horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
        verticalAlignment = Alignment.CenterVertically,
    ) {
      Image(
          imageVector = Lucide.Bug,
          contentDescription = null,
          modifier = Modifier.size(TallybookTheme.dimensions.iconLarge),
          colorFilter = ColorFilter.tint(TallybookTheme.colors.brand.primary),
      )
      TallybookText(
          stringResource(Res.string.profile_report_problem),
          modifier = Modifier.weight(1f),
          style = TallybookTheme.typography.bodyEmphasis,
      )
    }
  }
}

@Composable
internal fun ProblemReportSheet(
    visible: Boolean,
    form: ProblemReportForm,
    actions: ProfileActions,
) {
  val title = stringResource(Res.string.profile_report_problem)
  TallybookModalBottomSheet(
      visible = visible,
      paneTitle = title,
      callbacks =
          ModalBottomSheetCallbacks(
              onDismiss = actions::onDismissSheet,
              onDismissRequest = {
                actions.onDismissSheet()
                !form.isSending
              },
              onHidden = actions::onSheetHidden,
          ),
  ) {
    TallybookSheetForm(
        header = { TallybookSheetTitle(title) },
        footer = { ProblemReportFooter(form, actions) },
        layout =
            TallybookSheetFormLayout(
                minimumBodyHeight = TallybookTheme.dimensions.editorSheetFormMinimumHeight
            ),
    ) {
      val isLocked = form.isSending || form.availability == ProblemReportAvailability.LIMIT_REACHED
      if (form.availability == ProblemReportAvailability.LIMIT_REACHED) {
        TallybookText(
            stringResource(Res.string.problem_report_limit),
            color = TallybookTheme.colors.foreground.secondary,
            style = TallybookTheme.typography.bodySmall,
        )
      }
      MessageField(form, !isLocked, actions, Modifier.revealWhenFocused())
      EmailField(form, !isLocked, actions, Modifier.revealWhenFocused())
      if (form.sendFailed) {
        TallybookText(
            stringResource(Res.string.problem_report_error),
            color = TallybookTheme.colors.status.danger.base,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
      }
    }
  }
}

@Composable
private fun MessageField(
    form: ProblemReportForm,
    enabled: Boolean,
    actions: ProfileActions,
    modifier: Modifier,
) {
  val blank = stringResource(Res.string.problem_report_message_blank)
  val tooLong =
      stringResource(Res.string.problem_report_message_too_long, PROBLEM_REPORT_MESSAGE_MAX)
  val message =
      when (form.visibleMessageError) {
        ProblemReportMessageError.BLANK -> TallybookFieldMessage.Error(blank)
        ProblemReportMessageError.TOO_LONG -> TallybookFieldMessage.Error(tooLong)
        null ->
            TallybookFieldMessage.Supporting(
                "${form.trimmedMessage.length}/$PROBLEM_REPORT_MESSAGE_MAX"
            )
      }
  TallybookTextField(
      value = form.message,
      onValueChange = actions::onProblemReportMessageChanged,
      modifier = modifier.fillMaxWidth(),
      label = stringResource(Res.string.problem_report_message_label),
      message = message,
      enabled = enabled,
      singleLine = false,
      minLines = MESSAGE_MIN_LINES,
      keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
  )
}

@Composable
private fun EmailField(
    form: ProblemReportForm,
    enabled: Boolean,
    actions: ProfileActions,
    modifier: Modifier,
) {
  val focusManager = LocalFocusManager.current
  var hadFocus by remember { mutableStateOf(false) }
  TallybookTextField(
      value = form.email,
      onValueChange = actions::onProblemReportEmailChanged,
      modifier =
          modifier.fillMaxWidth().onFocusChanged { state ->
            if (state.hasFocus) hadFocus = true
            else if (hadFocus) actions.onProblemReportEmailLeft()
          },
      label = stringResource(Res.string.problem_report_email_label),
      message =
          if (!form.showsEmailError) null
          else TallybookFieldMessage.Error(stringResource(Res.string.problem_report_email_invalid)),
      enabled = enabled,
      keyboardOptions =
          KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Done),
      keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
  )
}

@Composable
private fun ProblemReportFooter(form: ProblemReportForm, actions: ProfileActions) {
  Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    TallybookTextButton(
        onClick = actions::onDismissSheet,
        modifier = Modifier.weight(1f),
        enabled = !form.isSending,
    ) {
      TallybookText(stringResource(Res.string.cancel))
    }
    TallybookButton(
        onClick = actions::onSendProblemReport,
        modifier = Modifier.weight(1f),
        enabled = form.canSend,
    ) {
      TallybookText(stringResource(Res.string.problem_report_send))
    }
  }
}
