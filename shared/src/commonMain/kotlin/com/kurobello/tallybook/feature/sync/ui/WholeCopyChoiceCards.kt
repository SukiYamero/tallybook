package com.kurobello.tallybook.feature.sync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import com.kurobello.tallybook.core.ui.component.TallybookSurface
import com.kurobello.tallybook.core.ui.component.TallybookSurfaceStyle
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.sync.viewmodel.CopyAge
import com.kurobello.tallybook.feature.sync.viewmodel.CopyCard
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.choice_card_age_days
import tallybook.shared.generated.resources.choice_card_age_hours
import tallybook.shared.generated.resources.choice_card_age_minutes
import tallybook.shared.generated.resources.choice_card_age_now
import tallybook.shared.generated.resources.choice_card_currencies
import tallybook.shared.generated.resources.choice_card_device
import tallybook.shared.generated.resources.choice_card_drive
import tallybook.shared.generated.resources.choice_card_drive_unreadable
import tallybook.shared.generated.resources.choice_count_categorias
import tallybook.shared.generated.resources.choice_count_cuentas
import tallybook.shared.generated.resources.choice_count_movimientos

// One node per card, so a screen reader announces a copy as a whole: who it is, then its contents.
@Composable
internal fun CopyCardView(title: String, card: CopyCard) {
  CardSurface {
    TallybookText(text = title, style = TallybookTheme.typography.bodyEmphasis)
    CardLine(copyAgeText(card.age))
    CardLine(
        pluralStringResource(
            Res.plurals.choice_count_movimientos,
            card.counts.movimientos,
            card.counts.movimientos,
        )
    )
    CardLine(
        pluralStringResource(
            Res.plurals.choice_count_cuentas,
            card.counts.cuentas,
            card.counts.cuentas,
        )
    )
    CardLine(
        pluralStringResource(
            Res.plurals.choice_count_categorias,
            card.counts.categorias,
            card.counts.categorias,
        )
    )
    if (card.currencies.isNotEmpty()) {
      CardLine(
          stringResource(Res.string.choice_card_currencies, card.currencies.joinToString(", "))
      )
    }
    card.device?.let { CardLine(stringResource(Res.string.choice_card_device, it)) }
  }
}

@Composable
internal fun NoDriveCopyCard() {
  CardSurface {
    TallybookText(
        text = stringResource(Res.string.choice_card_drive),
        style = TallybookTheme.typography.bodyEmphasis,
    )
    CardLine(stringResource(Res.string.choice_card_drive_unreadable))
  }
}

@Composable
private fun CardSurface(content: @Composable () -> Unit) {
  TallybookSurface(
      modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
      style =
          TallybookSurfaceStyle(
              color = TallybookTheme.colors.surface.raised,
              contentColor = TallybookTheme.colors.foreground.primary,
              shape = RoundedCornerShape(TallybookTheme.radii.radius16),
              border = null,
          ),
  ) {
    Column(
        modifier = Modifier.padding(TallybookTheme.spacing.space16),
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4),
    ) {
      content()
    }
  }
}

@Composable
private fun CardLine(text: String) {
  TallybookText(
      text = text,
      color = TallybookTheme.colors.foreground.secondary,
      style = TallybookTheme.typography.body,
  )
}

@Composable
private fun copyAgeText(age: CopyAge): String =
    when (age) {
      CopyAge.JustNow -> stringResource(Res.string.choice_card_age_now)
      is CopyAge.Minutes ->
          pluralStringResource(Res.plurals.choice_card_age_minutes, age.count, age.count)
      is CopyAge.Hours ->
          pluralStringResource(Res.plurals.choice_card_age_hours, age.count, age.count)
      is CopyAge.Days ->
          pluralStringResource(Res.plurals.choice_card_age_days, age.count, age.count)
    }
