package com.kurobello.tallybook

import com.kurobello.tallybook.core.ui.devtools.DevelopmentTools

enum class AppLaunchMode {
  Standard,
  UiCatalog,
}

fun resolveAppLaunchMode(
    developmentTools: DevelopmentTools?,
    uiCatalogRequested: Boolean,
): AppLaunchMode =
    if (developmentTools != null && uiCatalogRequested) {
      AppLaunchMode.UiCatalog
    } else {
      AppLaunchMode.Standard
    }
