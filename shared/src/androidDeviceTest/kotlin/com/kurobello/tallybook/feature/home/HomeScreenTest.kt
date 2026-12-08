package com.kurobello.tallybook.feature.home

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.kurobello.tallybook.core.model.Categoria
import com.kurobello.tallybook.core.model.CategoryIcon
import com.kurobello.tallybook.core.model.CategoryTint
import com.kurobello.tallybook.core.model.Change
import com.kurobello.tallybook.core.model.Cuenta
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.Direction
import com.kurobello.tallybook.core.model.MedioPago
import com.kurobello.tallybook.core.model.Moneda
import com.kurobello.tallybook.core.model.Money
import com.kurobello.tallybook.core.model.Movimiento
import com.kurobello.tallybook.core.model.MovimientoSummary
import com.kurobello.tallybook.core.model.TipoMovimiento
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDate
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Rule
import org.junit.Test
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.app_name
import tallybook.shared.generated.resources.home_add_first
import tallybook.shared.generated.resources.home_empty_title
import tallybook.shared.generated.resources.home_load_error_title
import tallybook.shared.generated.resources.home_month_expenses
import tallybook.shared.generated.resources.home_recent
import tallybook.shared.generated.resources.home_search_placeholder
import tallybook.shared.generated.resources.home_statistics_open
import tallybook.shared.generated.resources.home_statistics_title
import tallybook.shared.generated.resources.home_today_expenses
import tallybook.shared.generated.resources.loading
import tallybook.shared.generated.resources.navigation_add_movement
import tallybook.shared.generated.resources.navigation_history
import tallybook.shared.generated.resources.navigation_home
import tallybook.shared.generated.resources.navigation_profile
import tallybook.shared.generated.resources.navigation_statistics
import tallybook.shared.generated.resources.retry
import tallybook.shared.generated.resources.statistics_pace_above
import tallybook.shared.generated.resources.statistics_pace_even
import tallybook.shared.generated.resources.statistics_share
import tallybook.shared.generated.resources.statistics_share_item
import tallybook.shared.generated.resources.ui_catalog_title
import tallybook.shared.generated.resources.unknown_category

class HomeScreenTest {

  @get:Rule val composeRule = createComposeRule()

  @Test
  fun realMovementRowEmitsItsStoredId() {
    var opened: String? = null
    composeRule.setContent {
      TallybookTheme { HomeScreen(populatedState, {}, {}, onOpenMovimiento = { opened = it }) }
    }
    composeRule.onNodeWithText("Comida").performClick()
    composeRule.runOnIdle { assertEquals(movimiento.id, opened) }
  }

  @Test
  fun outerShellKeepsBrandAndSearchVisibleWhileLoading() {
    val appName = localizedString(Res.string.app_name)
    val searchPlaceholder = localizedString(Res.string.home_search_placeholder)
    composeRule.setContent { TallybookTheme { HostedHomeScreen(HomeUiState.loading(), {}, {}) } }

    composeRule
        .onNodeWithText(appName)
        .assertIsDisplayed()
        .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
    composeRule.onNodeWithText(searchPlaceholder).assertIsDisplayed()
  }

  @Test
  fun outerShellBaselineHeightsGrowForLargeText() {
    val appName = localizedString(Res.string.app_name)
    val searchPlaceholder = localizedString(Res.string.home_search_placeholder)
    var deviceDensity: Density? = null
    composeRule.setContent {
      val currentDensity = LocalDensity.current
      deviceDensity = currentDensity
      CompositionLocalProvider(
          LocalDensity provides Density(currentDensity.density, fontScale = 3f)
      ) {
        TallybookTheme { HostedHomeScreen(HomeUiState.loading(), {}, {}) }
      }
    }

    val density = checkNotNull(deviceDensity)
    val headerHeight =
        with(density) {
          composeRule.onNodeWithText(appName).fetchSemanticsNode().size.height.toDp()
        }
    val searchHeight =
        with(density) {
          composeRule.onNodeWithText(searchPlaceholder).fetchSemanticsNode().size.height.toDp()
        }

    assertTrue(headerHeight > 44.dp)
    assertTrue(searchHeight > 46.dp)
  }

  @Test
  fun loadingExposesLocalizedProgressAndAddAction() {
    val loadingDescription = localizedString(Res.string.loading)
    val addMovementLabel = localizedString(Res.string.navigation_add_movement)
    composeRule.setContent { TallybookTheme { HostedHomeScreen(HomeUiState.loading(), {}, {}) } }

    composeRule.mainClock.advanceTimeBy(240)
    composeRule.onNodeWithContentDescription(loadingDescription).assertIsDisplayed()
    composeRule.onNodeWithText("$ 000.000").assertDoesNotExist()
    composeRule.onNodeWithContentDescription(addMovementLabel).assertIsDisplayed()
  }

  @Test
  fun bottomNavigationShowsMonetaActionsWithHomeSelected() {
    val homeLabel = localizedString(Res.string.navigation_home)
    val navigationLabels =
        listOf(
            homeLabel,
            localizedString(Res.string.navigation_history),
            localizedString(Res.string.navigation_add_movement),
            localizedString(Res.string.navigation_statistics),
            localizedString(Res.string.navigation_profile),
        )
    composeRule.setContent { TallybookTheme { HostedHomeScreen(HomeUiState.loading(), {}, {}) } }

    navigationLabels.forEach { label ->
      composeRule.onNodeWithContentDescription(label).assertIsDisplayed()
    }
    composeRule.onNodeWithContentDescription(homeLabel).assertIsSelected()
  }

  @Test
  fun everyPrimaryDestinationIsASelectableTabAndOnlyHomeIsSelected() {
    val otherDestinations =
        listOf(
            Res.string.navigation_history,
            Res.string.navigation_statistics,
            Res.string.navigation_profile,
        )
    composeRule.setContent { TallybookTheme { HostedHomeScreen(HomeUiState.loading(), {}, {}) } }

    composeRule
        .onNodeWithContentDescription(localizedString(Res.string.navigation_home))
        .assertHasClickAction()
        .assertIsSelected()
    otherDestinations.forEach { label ->
      composeRule
          .onNodeWithContentDescription(localizedString(label))
          .assertHasClickAction()
          .assert(SemanticsMatcher.expectValue(SemanticsProperties.Selected, false))
    }
    composeRule
        .onNodeWithContentDescription(localizedString(Res.string.navigation_add_movement))
        .assertHasClickAction()
  }

  @Test
  fun emptyStateTitleIsAHeading() {
    val emptyTitle = localizedString(Res.string.home_empty_title)
    composeRule.setContent { TallybookTheme { HostedHomeScreen(emptyState, {}, {}) } }

    composeRule
        .onNodeWithText(emptyTitle)
        .assertIsDisplayed()
        .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
  }

  @Test
  fun emptyCtaAndBottomNavigationInvokeTheSameAddCallback() {
    var additions = 0
    val emptyCtaLabel = localizedString(Res.string.home_add_first)
    val navigationAddLabel = localizedString(Res.string.navigation_add_movement)
    composeRule.setContent {
      TallybookTheme { HostedHomeScreen(emptyState, { additions += 1 }, {}) }
    }

    composeRule.onNodeWithText(emptyCtaLabel).performClick()
    composeRule.onNodeWithContentDescription(navigationAddLabel).performClick()

    composeRule.runOnIdle { assertEquals(2, additions) }
  }

  @Test
  fun errorRendersRetryThatInvokesTheRetryCallback() {
    var retries = 0
    val retryLabel = localizedString(Res.string.retry)
    composeRule.setContent {
      TallybookTheme {
        HostedHomeScreen(
            HomeUiState.error(DataError.Local(IllegalStateException())),
            {},
            { retries += 1 },
        )
      }
    }

    composeRule.onNodeWithText(retryLabel).performClick()

    composeRule.runOnIdle { assertEquals(1, retries) }
  }

  @Test
  fun debugCatalogActionInvokesTheCatalogCallback() {
    var catalogOpenings = 0
    val catalogLabel = localizedString(Res.string.ui_catalog_title)
    composeRule.setContent {
      TallybookTheme {
        HostedHomeScreen(
            uiState = HomeUiState.loading(),
            onAddMovimiento = {},
            onRetry = {},
            onOpenCatalog = { catalogOpenings += 1 },
        )
      }
    }

    composeRule.onNodeWithText(catalogLabel).performClick()

    composeRule.runOnIdle { assertEquals(1, catalogOpenings) }
  }

  @Test
  fun errorStateBecomesAPoliteLiveRegion() {
    val errorTitle = localizedString(Res.string.home_load_error_title)
    var uiState by mutableStateOf(HomeUiState.loading())
    composeRule.setContent { TallybookTheme { HostedHomeScreen(uiState, {}, {}) } }

    composeRule.runOnIdle { uiState = HomeUiState.error(DataError.Local(IllegalStateException())) }

    composeRule
        .onNodeWithText(errorTitle)
        .assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.LiveRegion,
                LiveRegionMode.Polite,
            )
        )
  }

  @Test
  fun populatedStateShowsRecentMovimientoAndItsCategory() {
    val recentMovementsLabel = localizedString(Res.string.home_recent)
    composeRule.setContent { TallybookTheme { HostedHomeScreen(populatedState, {}, {}) } }

    composeRule.onNodeWithText("Comida").assertIsDisplayed()
    composeRule.onNodeWithText(recentMovementsLabel).assertIsDisplayed()
    composeRule.onNodeWithText("-$\u00A01,00").assertIsDisplayed()
  }

  @Test
  fun balanceCardFooterShowsTodaysGastos() {
    val footer = runBlocking {
      getString(Res.string.home_today_expenses, Money(4_500, Moneda.COP).format())
    }
    composeRule.setContent { TallybookTheme { HostedHomeScreen(populatedState, {}, {}) } }

    composeRule.onNodeWithText(footer, useUnmergedTree = true).assertIsDisplayed()
  }

  @Test
  fun recentMovementsSearchActionOpensSearch() {
    var searches = 0
    composeRule.setContent {
      TallybookTheme { HomeScreen(populatedState, {}, {}, onSearch = { searches += 1 }) }
    }

    composeRule
        .onNodeWithContentDescription(localizedString(Res.string.home_search_placeholder))
        .assertHasClickAction()
        .performClick()
    composeRule.runOnIdle { assertEquals(1, searches) }
  }

  @Test
  fun withoutASearchCallbackRecentMovementsShowsNoSearchAction() {
    composeRule.setContent { TallybookTheme { HomeScreen(populatedState, {}, {}) } }

    composeRule.onNodeWithText(localizedString(Res.string.home_recent)).assertIsDisplayed()
    composeRule
        .onNodeWithContentDescription(localizedString(Res.string.home_search_placeholder))
        .assertDoesNotExist()
  }

  @Test
  fun statisticsCardFollowsTheBalanceAndItsTapOpensStatistics() {
    var opened = 0
    val title = localizedString(Res.string.home_statistics_title)
    composeRule.setContent {
      TallybookTheme {
        HomeScreen(
            statisticsState(pace = Change(15, Direction.Up)),
            {},
            {},
            onOpenStatistics = { opened += 1 },
        )
      }
    }

    composeRule.onNodeWithText(title, useUnmergedTree = true).assertIsDisplayed()
    composeRule.onNodeWithText(legend("Comida", 60), useUnmergedTree = true).assertIsDisplayed()
    composeRule
        .onNodeWithText(
            legend(localizedString(Res.string.unknown_category), 25),
            useUnmergedTree = true,
        )
        .assertIsDisplayed()
    composeRule
        .onNodeWithText(
            runBlocking { getString(Res.string.statistics_pace_above, "15") },
            useUnmergedTree = true,
        )
        .assertIsDisplayed()
    val expenses =
        composeRule
            .onNodeWithText(localizedString(Res.string.home_month_expenses), useUnmergedTree = true)
            .fetchSemanticsNode()
            .boundsInRoot
    val card =
        composeRule.onNodeWithText(title, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    assertTrue(card.top > expenses.bottom)

    composeRule
        .onNode(hasClickLabel(localizedString(Res.string.home_statistics_open)))
        .assertHasClickAction()
        .performClick()
    composeRule.runOnIdle { assertEquals(1, opened) }
  }

  @Test
  fun statisticsCardWithoutPaceShowsNoPaceLine() {
    composeRule.setContent {
      TallybookTheme { HomeScreen(statisticsState(pace = null), {}, {}, onOpenStatistics = {}) }
    }

    composeRule
        .onNodeWithText(localizedString(Res.string.home_statistics_title), useUnmergedTree = true)
        .assertIsDisplayed()
    composeRule
        .onNodeWithText(localizedString(Res.string.statistics_pace_even), useUnmergedTree = true)
        .assertDoesNotExist()
    composeRule
        .onNodeWithText(
            runBlocking { getString(Res.string.statistics_pace_above, "15") },
            useUnmergedTree = true,
        )
        .assertDoesNotExist()
  }

  @Test
  fun withoutMonthStatisticsHomeShowsNoCard() {
    composeRule.setContent { TallybookTheme { HomeScreen(populatedState, {}, {}) } }

    composeRule
        .onNodeWithText(localizedString(Res.string.home_statistics_title), useUnmergedTree = true)
        .assertDoesNotExist()
  }

  private fun hasClickLabel(label: String) =
      SemanticsMatcher("onClick label is $label") {
        it.config.getOrNull(SemanticsActions.OnClick)?.label == label
      }

  private fun legend(nombre: String, percent: Int): String = runBlocking {
    getString(
        Res.string.statistics_share_item,
        nombre,
        getString(Res.string.statistics_share, percent),
    )
  }

  private fun localizedString(resource: StringResource): String = runBlocking {
    getString(resource)
  }

  private companion object {
    val categoria =
        Categoria(
            id = "food",
            nombre = "Comida",
            padreId = null,
            icono = CategoryIcon.UTENSILS,
            color = CategoryTint.AMBER,
        )
    val movimiento =
        Movimiento(
            id = "movement",
            tipo = TipoMovimiento.GASTO,
            monto = Money(100, Moneda.COP),
            fecha = LocalDate(2026, 9, 15),
            categoriaId = categoria.id,
            titulo = null,
            descripcion = null,
            createdAt = Instant.parse("2026-09-15T00:00:00Z"),
            cuentaId = Cuenta.defaultCashId(Moneda.COP),
            medio = MedioPago.EFECTIVO,
        )
    val emptyState =
        HomeUiState.ready(
            HomeContent(
                summary = HomeUiState.emptySummary(Moneda.COP),
                recent = emptyList(),
                categoriasById = emptyMap(),
                totalBalance = Money(0, Moneda.COP),
                todayGastos = Money(0, Moneda.COP),
            )
        )
    val populatedState =
        HomeUiState.ready(
            HomeContent(
                summary = MovimientoSummary(Money(100, Moneda.COP), Money(100, Moneda.COP)),
                recent = listOf(movimiento),
                categoriasById = mapOf(categoria.id to categoria),
                totalBalance = Money(250_000, Moneda.COP),
                todayGastos = Money(4_500, Moneda.COP),
            )
        )

    fun statisticsState(pace: Change?) =
        HomeUiState.ready(
            HomeContent(
                summary = MovimientoSummary(Money(100, Moneda.COP), Money(100, Moneda.COP)),
                recent = listOf(movimiento),
                categoriasById = mapOf(categoria.id to categoria),
                totalBalance = Money(250_000, Moneda.COP),
                todayGastos = Money(4_500, Moneda.COP),
                statistics =
                    HomeStatistics(
                        top =
                            listOf(
                                HomeCategoryShare(categoria.id, 6_000),
                                HomeCategoryShare("deleted", 2_500),
                            ),
                        otherBasisPoints = 1_500,
                        pace = pace,
                    ),
            )
        )
  }
}

@androidx.compose.runtime.Composable
private fun HostedHomeScreen(
    uiState: HomeUiState,
    onAddMovimiento: () -> Unit,
    onRetry: () -> Unit,
    onOpenCatalog: (() -> Unit)? = null,
    modifier: androidx.compose.ui.Modifier = androidx.compose.ui.Modifier,
) {
  com.kurobello.tallybook.core.ui.layout.TallybookAppShell(
      modifier = modifier.fillMaxSize(),
      bottomBar = {
        com.kurobello.tallybook.core.ui.navigation.TallybookBottomNavigation(
            onAddMovement = onAddMovimiento,
            onSelectDestination = {},
        )
      },
  ) { clearance ->
    HomeScreen(uiState, onAddMovimiento, onRetry, onOpenCatalog, bottomBarClearance = clearance)
  }
}
