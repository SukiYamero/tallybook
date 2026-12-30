package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookSurfaceStyle
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.rememberTallybookTapFeedback
import com.kurobello.tallybook.core.ui.component.resolveTallybookSurfaceContainerColor
import com.kurobello.tallybook.core.ui.theme.OnboardingTokens
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import org.jetbrains.compose.resources.Font
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.google_sans_medium
import tallybook.shared.generated.resources.google_sign_in_g
import tallybook.shared.generated.resources.onboarding_continue_google

@Composable
internal fun GoogleSignInButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
  val font = Font(Res.font.google_sans_medium, FontWeight.Medium)
  val fontFamily = remember(font) { FontFamily(font) }
  val interactionSource = remember { MutableInteractionSource() }
  val isPressed by interactionSource.collectIsPressedAsState()
  val tapFeedback = rememberTallybookTapFeedback()
  val contentColor =
      if (enabled) OnboardingTokens.googleContent else TallybookTheme.colors.foreground.disabled
  TallybookSurface(
      modifier =
          modifier
              .dropShadow(
                  shape = RoundedCornerShape(TallybookTheme.radii.radius18),
                  shadow =
                      Shadow(
                          radius = OnboardingTokens.googleShadowRadius,
                          color = OnboardingTokens.googleShadowColor,
                          offset = DpOffset(0.dp, OnboardingTokens.googleShadowOffsetY),
                      ),
              )
              .defaultMinSize(
                  minWidth = TallybookTheme.dimensions.minimumTouchTarget,
                  minHeight = TallybookTheme.dimensions.minimumTouchTarget,
              )
              .clickable(
                  interactionSource = interactionSource,
                  indication = null,
                  enabled = enabled,
                  role = Role.Button,
                  onClick = {
                    tapFeedback.trigger()
                    onClick()
                  },
              ),
      style = googleSignInSurfaceStyle(isPressed, tapFeedback.isActive, contentColor),
  ) {
    GoogleSignInButtonContent(fontFamily, contentColor, modifier = Modifier.align(Alignment.Center))
  }
}

@Composable
private fun googleSignInSurfaceStyle(
    isPressed: Boolean,
    hasTapFeedback: Boolean,
    contentColor: Color,
): TallybookSurfaceStyle =
    TallybookSurfaceStyle(
        color =
            resolveTallybookSurfaceContainerColor(
                containerColor = OnboardingTokens.googleButtonContainer,
                pressedOverlay =
                    OnboardingTokens.googleContent.copy(
                        alpha = TallybookTheme.colors.interaction.pressedOverlay.alpha
                    ),
                isPressed = isPressed,
                hasTapFeedback = hasTapFeedback,
            ),
        contentColor = contentColor,
        shape = RoundedCornerShape(TallybookTheme.radii.radius18),
        border = null,
    )

@Composable
private fun GoogleSignInButtonContent(
    fontFamily: FontFamily,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
  Row(
      modifier =
          modifier.padding(
              horizontal = OnboardingTokens.googleHorizontalPadding,
              vertical = TallybookTheme.spacing.space12,
          ),
      horizontalArrangement = Arrangement.spacedBy(OnboardingTokens.googleLogoTextSpacing),
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Image(
        painter = painterResource(Res.drawable.google_sign_in_g),
        contentDescription = null,
        modifier = Modifier.size(OnboardingTokens.googleLogo),
    )
    TallybookText(
        text = stringResource(Res.string.onboarding_continue_google),
        color = contentColor,
        style = OnboardingTokens.googleButtonText(fontFamily).copy(textAlign = TextAlign.Center),
    )
  }
}
