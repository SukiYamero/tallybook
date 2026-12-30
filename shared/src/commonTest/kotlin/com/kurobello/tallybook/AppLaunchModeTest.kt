package com.kurobello.tallybook

import com.kurobello.tallybook.core.ui.navigation.Home
import com.kurobello.tallybook.core.ui.navigation.UiCatalog
import com.kurobello.tallybook.devtools.TallybookDevelopmentTools
import kotlin.test.Test
import kotlin.test.assertEquals

class AppLaunchModeTest {

  @Test
  fun launchModeMatrixRequiresBothDevelopmentAndRequest() {
    val cases =
        listOf(
            Triple(null, false, AppLaunchMode.Standard),
            Triple(null, true, AppLaunchMode.Standard),
            Triple(TallybookDevelopmentTools, false, AppLaunchMode.Standard),
            Triple(TallybookDevelopmentTools, true, AppLaunchMode.UiCatalog),
        )

    cases.forEach { (tools, requested, expected) ->
      assertEquals(expected, resolveAppLaunchMode(tools, requested))
    }
  }

  @Test
  fun releaseModeIgnoresCatalogRequest() {
    assertEquals(
        AppLaunchMode.Standard,
        resolveAppLaunchMode(developmentTools = null, uiCatalogRequested = true),
    )
  }

  @Test
  fun developmentModeHonorsCatalogRequest() {
    assertEquals(
        AppLaunchMode.UiCatalog,
        resolveAppLaunchMode(TallybookDevelopmentTools, uiCatalogRequested = true),
    )
  }

  @Test
  fun standardLaunchStartsAtHome() {
    assertEquals(Home, startDestinationFor(AppLaunchMode.Standard))
  }

  @Test
  fun catalogLaunchStartsAtUiCatalog() {
    assertEquals(UiCatalog, startDestinationFor(AppLaunchMode.UiCatalog))
  }
}
