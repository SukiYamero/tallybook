package com.kurobello.tallybook.feature.home

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.dataset.LocalDatasetScope
import com.kurobello.tallybook.core.ui.layout.TallybookScreenFrame
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.driveprobe.ui.DRIVE_PROBE_TITLE
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.viewmodel.koinViewModel
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.category_comida
import tallybook.shared.generated.resources.ui_catalog_title

@Suppress("LongParameterList")
@Composable
internal fun HomeRoute(
    onAddMovimiento: () -> Unit,
    bottomBarClearance: Dp,
    onOpenCatalog: (() -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    viewModel: HomeViewModel = koinViewModel(scope = LocalDatasetScope.current),
    onOpenMovimiento: ((String) -> Unit)? = null,
    onOpenAccounts: (() -> Unit)? = null,
    onOpenStatistics: (() -> Unit)? = null,
    onOpenRecurrentes: (() -> Unit)? = null,
    onOpenBudgets: (() -> Unit)? = null,
    onOpenDriveProbe: (() -> Unit)? = null,
) {
  val state = rememberHomeRouteState(viewModel)
  HomeScreen(
      uiState = state.value,
      onAddMovimiento = onAddMovimiento,
      onRetry = viewModel::retry,
      onOpenCatalog = onOpenCatalog,
      onSearch = onSearch,
      modifier = modifier,
      bottomBarClearance = bottomBarClearance,
      onOpenMovimiento = onOpenMovimiento,
      onOpenAccounts = onOpenAccounts,
      onOpenStatistics = onOpenStatistics,
      onOpenRecurrentes = onOpenRecurrentes,
      onOpenBudgets = onOpenBudgets,
      onOpenDriveProbe = onOpenDriveProbe,
  )
}

@Suppress("LongParameterList")
@Composable
internal fun HomeScreen(
    uiState: HomeUiState,
    onAddMovimiento: () -> Unit,
    onRetry: () -> Unit,
    onOpenCatalog: (() -> Unit)? = null,
    onSearch: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    bottomBarClearance: Dp = TallybookTheme.spacing.space0,
    onOpenMovimiento: ((String) -> Unit)? = null,
    onOpenAccounts: (() -> Unit)? = null,
    onOpenStatistics: (() -> Unit)? = null,
    onOpenRecurrentes: (() -> Unit)? = null,
    onOpenBudgets: (() -> Unit)? = null,
    onOpenDriveProbe: (() -> Unit)? = null,
) {
  val presentation by rememberHomePresentation(uiState)
  val renderedState = presentation.state
  val contentListState = rememberLazyListState()
  // Loading/error placeholders must not consume the retained content scroll position.
  val pendingListState = remember { LazyListState() }
  TallybookScreenFrame(
      modifier = modifier,
      windowInsets =
          WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
      bottomPaddingFloor = TallybookTheme.spacing.space0,
  ) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        state =
            if (!renderedState.hasSnapshot || renderedState.error != null) pendingListState
            else contentListState,
        contentPadding =
            PaddingValues(bottom = bottomBarClearance + TallybookTheme.spacing.space16),
    ) {
      item { HomeHeader() }
      item {
        HomeSearch(
            onClick = onSearch,
            modifier = Modifier.padding(bottom = TallybookTheme.spacing.space18),
        )
      }
      when {
        renderedState.error != null -> item { HomeError(onRetry) }
        !renderedState.hasSnapshot -> homeLoading(presentation.showLoading)
        renderedState.isEmpty -> {
          homeBalance(renderedState, onOpenAccounts)
          homeRecurrentes(renderedState, onOpenRecurrentes)
          homeBudgets(renderedState, onOpenBudgets)
          item { HomeEmpty(onAddMovimiento) }
        }
        else -> {
          homeBalance(renderedState, onOpenAccounts)
          homeRecurrentes(renderedState, onOpenRecurrentes)
          homeBudgets(renderedState, onOpenBudgets)
          homeStatistics(renderedState, onOpenStatistics)
          homePopulated(renderedState, onOpenMovimiento, onSearch)
        }
      }
      homeDevelopmentTools(onOpenCatalog, onOpenDriveProbe)
    }
  }
}

@Preview
@Composable
internal fun HomeLoadingPreview() {
  TallybookTheme { HomeScreen(HomeUiState.loading(), {}, {}) }
}

@Preview
@Composable
internal fun HomeEmptyPreview() {
  TallybookTheme {
    HomeScreen(
        HomeUiState.ready(
            HomeContent(
                summary = HomeUiState.emptySummary(com.kurobello.tallybook.core.model.Moneda.COP),
                todayGastos =
                    com.kurobello.tallybook.core.model.Money(
                        0,
                        com.kurobello.tallybook.core.model.Moneda.COP,
                    ),
                recent = emptyList(),
                categoriasById = emptyMap(),
                totalBalance =
                    com.kurobello.tallybook.core.model.Money(
                        0,
                        com.kurobello.tallybook.core.model.Moneda.COP,
                    ),
            )
        ),
        {},
        {},
    )
  }
}

@Preview
@Composable
internal fun HomeErrorPreview() {
  TallybookTheme {
    HomeScreen(
        HomeUiState.error(
            com.kurobello.tallybook.core.model.DataError.Local(
                IllegalStateException("Preview failure")
            )
        ),
        {},
        {},
    )
  }
}

@Preview
@Composable
@Suppress("MagicNumber")
internal fun HomePopulatedPreview() {
  val categoria =
      com.kurobello.tallybook.core.model.Categoria(
          id = "food",
          nombre = stringResource(Res.string.category_comida),
          padreId = null,
          icono = com.kurobello.tallybook.core.model.CategoryIcon.UTENSILS,
          color = com.kurobello.tallybook.core.model.CategoryTint.AMBER,
      )
  val movimiento =
      com.kurobello.tallybook.core.model.Movimiento(
          id = "preview",
          tipo = com.kurobello.tallybook.core.model.TipoMovimiento.GASTO,
          monto =
              com.kurobello.tallybook.core.model.Money(
                  10_000,
                  com.kurobello.tallybook.core.model.Moneda.COP,
              ),
          fecha = kotlinx.datetime.LocalDate(2026, 9, 15),
          categoriaId = categoria.id,
          titulo = null,
          descripcion = null,
          createdAt = kotlin.time.Instant.parse("2026-09-15T00:00:00Z"),
          cuentaId =
              com.kurobello.tallybook.core.model.Cuenta.defaultCashId(
                  com.kurobello.tallybook.core.model.Moneda.COP
              ),
          medio = com.kurobello.tallybook.core.model.MedioPago.EFECTIVO,
      )
  TallybookTheme {
    HomeScreen(
        HomeUiState.ready(
            HomeContent(
                summary =
                    com.kurobello.tallybook.core.model.MovimientoSummary(
                        movimiento.monto,
                        movimiento.monto,
                    ),
                todayGastos = movimiento.monto,
                recent = listOf(movimiento),
                categoriasById = mapOf(categoria.id to categoria),
                totalBalance =
                    com.kurobello.tallybook.core.model.Money(
                        1_250_000,
                        com.kurobello.tallybook.core.model.Moneda.COP,
                    ),
            )
        ),
        {},
        {},
    )
  }
}

private fun LazyListScope.homeDevelopmentTools(
    onOpenCatalog: (() -> Unit)?,
    onOpenDriveProbe: (() -> Unit)?,
) {
  onOpenCatalog?.let { open ->
    item {
      TallybookButton(onClick = open, modifier = Modifier.fillMaxWidth()) {
        TallybookText(text = stringResource(Res.string.ui_catalog_title))
      }
    }
  }
  onOpenDriveProbe?.let { open ->
    item {
      TallybookButton(onClick = open, modifier = Modifier.fillMaxWidth()) {
        TallybookText(text = DRIVE_PROBE_TITLE)
      }
    }
  }
}
