package com.kurobello.tallybook.core.ui.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.composeunstyled.DialogPanel
import com.composeunstyled.Scrim
import com.composeunstyled.UnstyledDialog
import com.kurobello.tallybook.core.ui.theme.TallybookTheme

/**
 * [busy] marks the confirmed work as running: both actions are disabled, the confirm button shows
 * its progress indicator ([TallybookBusyButton]), and Back and a scrim tap are ignored. [overlay]
 * draws inside the dialog window, above the scrim, so a message stays visible over the dialog (a
 * screen-level snackbar sits under it).
 */
@Composable
@Suppress("LongParameterList")
internal fun TallybookConfirmationDialog(
    visible: Boolean,
    copy: TallybookConfirmationDialogCopy,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    confirmColors: TallybookButtonColors = TallybookButtonDefaults.primaryColors(),
    busy: Boolean = false,
    overlay: @Composable BoxScope.() -> Unit = {},
) {
  TallybookDialogPanel(
      visible = visible,
      title = copy.title,
      message = copy.message,
      onDismissRequest = { if (!busy) onDismiss() },
      overlay = overlay,
  ) {
    ConfirmationActions(copy, confirmColors, busy, onConfirm, onDismiss)
  }
}

/**
 * A dialog the person can only acknowledge: one primary button, and Back and a scrim tap do
 * nothing, so it stays until [onConfirm] (used for facts that must be read once).
 */
@Composable
internal fun TallybookNoticeDialog(
    visible: Boolean,
    title: String,
    message: String,
    buttonLabel: String,
    onConfirm: () -> Unit,
) {
  TallybookDialogPanel(
      visible = visible,
      title = title,
      message = message,
      onDismissRequest = {},
  ) {
    TallybookButton(onClick = onConfirm, modifier = Modifier.fillMaxWidth()) {
      TallybookText(text = buttonLabel)
    }
  }
}

@Composable
@Suppress("LongParameterList")
private fun TallybookDialogPanel(
    visible: Boolean,
    title: String,
    message: String?,
    onDismissRequest: () -> Unit,
    overlay: @Composable BoxScope.() -> Unit = {},
    actions: @Composable () -> Unit,
) {
  UnstyledDialog(
      visible = visible,
      onDismissRequest = onDismissRequest,
      overlay = { Scrim(scrimColor = TallybookTheme.colors.interaction.scrim) },
  ) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
      DialogPanel(
          modifier =
              Modifier.padding(horizontal = TallybookTheme.dimensions.screenHorizontal)
                  .widthIn(max = TallybookTheme.dimensions.screenContentMaxWidth),
          paneTitle = title,
      ) {
        TallybookSurface(
            modifier = Modifier.fillMaxWidth(),
            style =
                TallybookSurfaceStyle(
                    color = TallybookTheme.colors.surface.card,
                    contentColor = TallybookTheme.colors.foreground.primary,
                    shape = RoundedCornerShape(TallybookTheme.radii.radius20),
                    border = null,
                ),
        ) {
          Column(
              modifier = Modifier.padding(TallybookTheme.spacing.space20),
              verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space12),
          ) {
            TallybookText(text = title, style = TallybookTheme.typography.title)
            if (!message.isNullOrBlank()) {
              TallybookText(
                  text = message,
                  color = TallybookTheme.colors.foreground.secondary,
                  style = TallybookTheme.typography.body,
              )
            }
            actions()
          }
        }
      }
      overlay()
    }
  }
}

@Composable
private fun ConfirmationActions(
    copy: TallybookConfirmationDialogCopy,
    confirmColors: TallybookButtonColors,
    busy: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
  Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    TallybookTextButton(onClick = onDismiss, modifier = Modifier.weight(1f), enabled = !busy) {
      TallybookText(text = copy.dismissLabel)
    }
    TallybookBusyButton(
        onClick = onConfirm,
        busy = busy,
        modifier = Modifier.weight(1f),
        colors = confirmColors,
    ) {
      TallybookText(text = copy.confirmLabel)
    }
  }
}

/** A `null` or blank [message] draws no text and no spacing: the title is the whole question. */
internal data class TallybookConfirmationDialogCopy(
    val title: String,
    val message: String? = null,
    val confirmLabel: String,
    val dismissLabel: String,
)
