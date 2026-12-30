package com.kurobello.tallybook.feature.statistics.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.ui.chart.DonutSlice
import com.kurobello.tallybook.core.ui.chart.TallybookDonut
import com.kurobello.tallybook.core.ui.theme.TallybookDimensions
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class DonutTotalHostTest {
  @get:Rule val composeRule = createComposeRule()

  @Test
  fun `a total of tens of millions of pesos shrinks to fit inside the donut`() {
    val layout = layoutOf(Money(1_679_940_000, Moneda.COP))

    val holeWidth =
        with(composeRule.density) { TallybookDimensions.chartDonutCenterMaxWidth.toPx() }
    assertEquals(1, layout.lineCount)
    assertFalse(layout.hasVisualOverflow)
    assertTrue(layout.getLineRight(0) - layout.getLineLeft(0) <= holeWidth)
  }

  private fun layoutOf(total: Money): TextLayoutResult {
    composeRule.setContent {
      TallybookTheme {
        TallybookDonut(listOf(DonutSlice(10_000, Color.Red)), contentDescription = "Summary") {
          DonutTotal(total.format())
        }
      }
    }
    val results = mutableListOf<TextLayoutResult>()
    composeRule.onNodeWithText(total.format(), useUnmergedTree = true).performSemanticsAction(
        SemanticsActions.GetTextLayoutResult
    ) {
      it(results)
    }
    return results.single()
  }
}
