@file:Suppress("MagicNumber")

package com.kurobello.tallybook.core.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal object OnboardingTokens {
  const val heroViewportFraction = 0.72f
  const val welcomeGlowAlphaOnLight = 0.6f
  const val welcomeGlowAlphaOnDark = 0.22f
  val welcomeGlowCenterY = 40.dp
  val welcomeGlowRadius = 160.dp
  const val brandMarkGlowAlpha = 0.55f
  val brandMarkGlowRadius = 28.dp
  val brandMarkGlowOffsetY = 8.dp

  const val permissionTintAlpha = 0.15f
  val driveDot = 6.dp
  val driveDotSpacing = 6.dp

  val brandMark = 84.dp
  val brandIcon = 40.dp
  val driveMark = 78.dp
  val driveLogo = 40.dp
  const val driveContentVerticalBias = 0.35f
  val permissionIconContainer = 40.dp

  val welcomeTitle: TextStyle
    @Composable
    @ReadOnlyComposable
    get() =
        TallybookTheme.typography.headline.copy(
            fontSize = TallybookTypeScale.size30,
            lineHeight = 36.sp,
        )

  // Google's button and Drive logo keep their approved colors independently of the app palette.
  val googleContainer = Color(0xFFFFFFFF)
  val googleContent = Color(0xFF1F1F1F)
  val googleShadowColor = Color(0x14000000)
  val googleShadowRadius = 12.dp
  val googleShadowOffsetY = 3.dp
  val googleLogo = 20.dp
  val googleHorizontalPadding = 12.dp
  val googleLogoTextSpacing = 10.dp

  fun googleButtonText(fontFamily: FontFamily): TextStyle =
      TextStyle(
          fontFamily = fontFamily,
          fontWeight = FontWeight.Medium,
          fontSize = TallybookTypeScale.size14,
          lineHeight = TallybookTypeScale.size20,
      )
}
