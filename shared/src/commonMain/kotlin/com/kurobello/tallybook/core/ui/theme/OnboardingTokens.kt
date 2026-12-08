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
  const val welcomeHeroViewportFraction = 0.5f

  val brandMark = 84.dp
  val brandIcon = 40.dp
  val driveMark = 60.dp
  val driveIcon = 28.dp
  val permissionIconContainer = 40.dp

  val welcomeTitle: TextStyle
    @Composable
    @ReadOnlyComposable
    get() =
        TallybookTheme.typography.headline.copy(
            fontSize = TallybookTypeScale.size30,
            lineHeight = 36.sp,
        )

  // Google requires its approved button colors and spacing independently of the app palette.
  val googleContainer = Color(0xFFFFFFFF)
  val googleContent = Color(0xFF1F1F1F)
  val googleBorder = Color(0xFF747775)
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
