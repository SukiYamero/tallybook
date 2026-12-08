package com.kurobello.tallybook.core.ui.dataset

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import com.kurobello.tallybook.core.data.SeedLocalizer
import com.kurobello.tallybook.core.data.dataset.SessionKey
import com.kurobello.tallybook.core.model.AppLocale

/**
 * Localizes the open session's seeded categories on entry and whenever [appLocale] changes. Place
 * it inside the locale provider's content: effects run after the composition that made the locale
 * the process default, so seed names resolve in it.
 */
@Composable
fun SeedLocalizationEffect(
    seedLocalizer: SeedLocalizer,
    appLocale: AppLocale?,
    sessionKey: SessionKey,
) {
  LaunchedEffect(appLocale, sessionKey) { seedLocalizer.localize() }
}
