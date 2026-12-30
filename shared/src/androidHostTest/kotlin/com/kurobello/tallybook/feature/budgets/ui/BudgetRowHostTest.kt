package com.kurobello.tallybook.feature.budgets.ui

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.model.BudgetState
import com.kurobello.tallybook.core.model.BudgetStatus
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Presupuesto
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

private const val NAME = "Supermercado"
private val ROW_WIDTH = 290.dp

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
internal class BudgetRowHostTest {
  @get:Rule val composeRule = createComposeRule()

  @Test
  fun `long amounts move under the category name instead of breaking it`() {
    show(spent = Money(71_230_000, Moneda.COP), monto = Money(90_000_000, Moneda.COP))

    val results = mutableListOf<TextLayoutResult>()
    composeRule.onNodeWithText(NAME, useUnmergedTree = true).performSemanticsAction(
        SemanticsActions.GetTextLayoutResult
    ) {
      it(results)
    }
    assertEquals(1, results.single().lineCount)
    assertTrue(amount(Moneda.COP).top >= name().bottom)
  }

  @Test
  fun `short amounts stay beside the category name`() {
    show(spent = Money(3_000, Moneda.USD), monto = Money(5_000, Moneda.USD))

    assertTrue(amount(Moneda.USD).top < name().bottom)
    assertTrue(amount(Moneda.USD).left >= name().right)
  }

  private fun name() = composeRule.onNodeWithText(NAME, useUnmergedTree = true).getBoundsInRoot()

  private fun amount(moneda: Moneda) =
      composeRule
          .onNodeWithText(
              if (moneda == Moneda.COP) Money(90_000_000, moneda).format()
              else Money(5_000, moneda).format(),
              substring = true,
              useUnmergedTree = true,
          )
          .getBoundsInRoot()

  private fun show(spent: Money, monto: Money) {
    val status =
        BudgetStatus(
            presupuesto = Presupuesto("p", "c", monto, Instant.fromEpochSeconds(0)),
            categoriaNombre = NAME,
            padreId = null,
            spent = spent,
            state = BudgetState.FINE,
            remaining = monto - spent,
            perDay = null,
            paceDay = null,
        )
    composeRule.setContent {
      TallybookTheme {
        BudgetRow(
            status = status,
            categoria = null,
            primaryMoneda = monto.moneda,
            onOpen = {},
            modifier = Modifier.width(ROW_WIDTH),
        )
      }
    }
  }
}
