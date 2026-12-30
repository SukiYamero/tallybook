package com.kurobello.tallybook.core.ui.navigation

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavEntry
import androidx.navigation3.runtime.serialization.NavBackStackSerializer
import androidx.navigation3.ui.NavDisplay
import com.kurobello.tallybook.core.ui.catalog.UiCatalogRoute
import com.kurobello.tallybook.core.ui.dataset.LocalDatasetScope
import com.kurobello.tallybook.core.ui.feedback.DriveConnectedFeedback
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackKind
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackQueue
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackRoute
import com.kurobello.tallybook.core.ui.feedback.ManagementOutcome
import com.kurobello.tallybook.core.ui.feedback.ManagementSubject
import com.kurobello.tallybook.core.ui.layout.TallybookAppShell
import com.kurobello.tallybook.core.ui.movimiento.AddMovimientoSheetSession
import com.kurobello.tallybook.core.ui.movimiento.AddMovimientoSheetSessionLifecycle
import com.kurobello.tallybook.feature.history.ui.HistoryRoute
import com.kurobello.tallybook.feature.home.HomeRoute
import com.kurobello.tallybook.feature.movimientos.ui.AddMovimientoSheetRoute
import com.kurobello.tallybook.feature.movimientos.ui.ManageMovimientoRoute
import com.kurobello.tallybook.feature.movimientos.ui.rememberOpenMovimiento
import com.kurobello.tallybook.feature.movimientos.viewmodel.AddMovimientoViewModel
import com.kurobello.tallybook.feature.profile.ui.ProfileRoute
import com.kurobello.tallybook.feature.search.ui.SearchRoute
import com.kurobello.tallybook.feature.statistics.ui.StatisticsRoute
import com.kurobello.tallybook.feature.synctools.ui.SyncToolsRoute
import com.kurobello.tallybook.feature.transfers.ui.TransferSheetRoute
import com.kurobello.tallybook.feature.transfers.viewmodel.TransferEntry
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.KSerializer
import org.koin.compose.viewmodel.koinViewModel

@Composable
fun TallybookNavHost(
    startDestination: Destination = Home,
    developmentToolsEnabled: Boolean = false,
    onNavigated: (String) -> Unit = {},
    driveConnected: Flow<Unit> = emptyFlow(),
) {
  val navigation = rememberPrimaryNavigation(startDestination)
  val visible = navigation.value.secondary ?: navigation.value.selected
  LaunchedEffect(visible) { onNavigated(destinationName(visible)) }
  val sheetSession = remember { AddMovimientoSheetSession() }
  AddMovimientoSheetSessionLifecycle(sheetSession)
  val modals =
      remember(sheetSession, navigation) {
        PrimaryModalCoordinator(sheetSession) {
          navigation.value.selected == Search && navigation.value.secondary == null
        }
      }
  val managementOwner = rememberManagementOwner()
  val feedback = managementFeedbackQueue(managementOwner)
  val feedbackState by feedback.state.collectAsStateWithLifecycle()
  DriveConnectedFeedback(driveConnected, feedback)
  val management = rememberManageMovimientoViewModel(modals, managementOwner, feedback)
  val managementState by management.uiState.collectAsStateWithLifecycle()
  val transfers = rememberManageTransferenciaViewModel(modals, managementOwner, feedback)
  val transfersState by transfers.uiState.collectAsStateWithLifecycle()
  val navigator =
      remember(navigation, modals, developmentToolsEnabled) {
        PrimaryNavigator(navigation, modals, developmentToolsEnabled)
      }
  val openManagement = rememberOpenMovimiento(modals)
  val openTransfer = rememberOpenTransfer(modals)
  val openers =
      remember(openManagement, openTransfer) { ManagementOpeners(openManagement, openTransfer) }
  PrimaryShell(
      state = navigation.value,
      onAdd = navigator::openCreation,
      onSelect = navigator::select,
      overlay = { clearance ->
        ManagementFeedbackRoute(
            feedbackState,
            feedback,
            modals,
            clearance,
            onOpenBudgets = { navigator.showSecondary(Presupuestos) },
        )
      },
  ) { clearance ->
    PrimaryNavigationDisplay(navigator, clearance, openers, feedback)
  }
  AddMovimientoSessionRoute(sheetSession, feedback)
  ManageMovimientoRoute(managementState, management)
  TransferSheetRoute(transfersState, transfers)
}

/** How primary destinations reopen records in the shell's management sheets. */
private class ManagementOpeners(
    val movimiento: (String) -> Unit,
    val transfer: (TransferEntry) -> Unit,
)

@Composable
private fun PrimaryShell(
    state: PrimaryNavigationState,
    onAdd: () -> Unit,
    onSelect: (Destination) -> Unit,
    overlay: @Composable (Dp) -> Unit,
    content: @Composable (Dp) -> Unit,
) {
  TallybookAppShell(
      overlay = overlay,
      bottomBar =
          if (state.secondary != null) null
          else
              ({
                TallybookBottomNavigation(
                    onAddMovement = onAdd,
                    selectedDestination = state.selected,
                    onSelectDestination = onSelect,
                )
              }),
      content = content,
  )
}

@Composable
private fun PrimaryNavigationDisplay(
    navigator: PrimaryNavigator,
    clearance: Dp,
    openers: ManagementOpeners,
    feedback: ManagementFeedbackQueue,
) {
  val state = navigator.state
  val entries =
      rememberPrimaryEntries(state) { destination ->
        NavEntry(destination, contentKey = primaryContentKey(destination)) {
          PrimaryRoute(destination, navigator, clearance, openers, feedback)
        }
      }
  NavDisplay(
      entries = state.displayedKeys.map { entries[state.retainedKeys.indexOf(it)] },
      onBack = navigator::back,
      transitionSpec = { navigationContentTransform() },
      popTransitionSpec = { navigationContentTransform() },
      predictivePopTransitionSpec = { navigationContentTransform() },
  )
}

@Composable
private fun PrimaryRoute(
    destination: Destination,
    navigator: PrimaryNavigator,
    clearance: Dp,
    openers: ManagementOpeners,
    feedback: ManagementFeedbackQueue,
) {
  val state = navigator.state
  when (destination) {
    Home ->
        HomeRoute(
            onAddMovimiento = navigator::openCreation,
            bottomBarClearance = clearance,
            onOpenCatalog = navigator.openCatalog,
            onSearch = navigator::openSearch,
            onOpenMovimiento = openers.movimiento,
            onOpenAccounts = { navigator.openSecondary(Accounts) },
            onOpenStatistics = { navigator.select(Statistics) },
            onOpenRecurrentes = { navigator.openSecondary(Recurrentes) },
            onOpenBudgets = { navigator.openSecondary(Presupuestos) },
            onOpenSyncTools = navigator.openSyncTools,
        )
    History ->
        HistoryRoute(
            navigator::openCreation,
            clearance,
            onOpenMovimiento = openers.movimiento,
            onOpenTransferencia = { id -> openers.transfer(TransferEntry.Existing(id)) },
        )
    Search ->
        SearchRoute(
            onAdd = navigator::openCreation,
            onOpenMovimiento = openers.movimiento,
            onOpenTransferencia = { id -> openers.transfer(TransferEntry.Existing(id)) },
            bottomBarClearance = clearance,
            modals = navigator.modals,
            focusRequest = navigator.focusRequest,
            onFocusAcknowledged = navigator::acknowledgeFocus,
            searchFilterRequest = navigator.searchFilterRequest,
            onSearchFilterRequestHandled = navigator::acknowledgeSearchFilter,
            active = state.selected == Search && state.secondary == null,
        )
    Statistics -> StatisticsDestination(navigator, clearance)
    Profile ->
        ProfileRoute(
            bottomBarClearance = clearance,
            modals = navigator.modals,
            active = state.selected == Profile && state.secondary == null,
            onOpenSecondary = navigator::openSecondary,
            feedback = feedback,
        )
    UiCatalog -> UiCatalogRoute()
    SyncTools -> SyncToolsRoute()
    Categories,
    Tags,
    GoogleLink -> ProfileSecondaryDestination(destination, navigator)
    Accounts -> AccountsDestination(navigator, openers.transfer)
    Recurrentes -> RecurrentesDestination(navigator, feedback)
    Presupuestos -> PresupuestosDestination(navigator)
  }
}

@Composable
private fun StatisticsDestination(navigator: PrimaryNavigator, clearance: Dp) {
  StatisticsRoute(
      onOpenSearch = navigator::showStatisticsFilter,
      onOpenCreation = navigator::openCreation,
      clearance = clearance,
      modals = navigator.modals,
      active = navigator.state.selected == Statistics && navigator.state.secondary == null,
  )
}

@Composable
private fun AddMovimientoSessionRoute(
    sheetSession: AddMovimientoSheetSession,
    feedback: ManagementFeedbackQueue,
) {
  if (sheetSession.hasBeenOpened) {
    val origin = sheetSession.token
    key(origin) {
      CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
        val viewModel: AddMovimientoViewModel =
            koinViewModel(
                key = sheetSession.viewModelKey,
                viewModelStoreOwner = sheetSession.viewModelStoreOwner,
                scope = LocalDatasetScope.current,
            )
        AddMovimientoSheetRoute(
            visible = sheetSession.isVisible,
            onDismiss = { if (sheetSession.token == origin) sheetSession.dismiss() },
            onHidden = { sheetSession.onSheetHidden(origin) },
            onBudgetNotice = { notice ->
              feedback.enqueue(
                  ManagementOutcome(
                      ManagementSubject.Presupuesto,
                      ManagementFeedbackKind.BudgetNotice,
                      budget = notice,
                  )
              )
            },
            viewModel = viewModel,
        )
      }
    }
  }
}

internal fun primaryContentKey(destination: Destination): String =
    when (destination) {
      Home -> "primary-home"
      History -> "primary-history"
      Search -> "primary-search"
      Statistics -> "primary-statistics"
      Profile -> "primary-profile"
      UiCatalog -> "ui-catalog"
      SyncTools -> "sync-tools"
      Categories -> "secondary-categories"
      Tags -> "secondary-tags"
      GoogleLink -> "secondary-google-link"
      Accounts -> "secondary-accounts"
      Recurrentes -> "secondary-recurrentes"
      Presupuestos -> "secondary-presupuestos"
    }

/** Stable lowercase names for breadcrumbs; never derived from `toString()`. */
internal fun destinationName(destination: Destination): String =
    when (destination) {
      Home -> "home"
      History -> "history"
      Search -> "search"
      Statistics -> "statistics"
      Profile -> "profile"
      UiCatalog -> "ui-catalog"
      SyncTools -> "sync-tools"
      Categories -> "categories"
      Tags -> "tags"
      GoogleLink -> "google-link"
      Accounts -> "accounts"
      Recurrentes -> "recurrentes"
      Presupuestos -> "presupuestos"
    }

internal fun destinationBackStackSerializer(): KSerializer<NavBackStack<Destination>> =
    NavBackStackSerializer(Destination.serializer())

internal fun navigationContentTransform(): ContentTransform =
    fadeIn(
        animationSpec =
            tween(
                durationMillis = NAVIGATION_FADE_IN_DURATION_MILLIS,
                delayMillis = NAVIGATION_FADE_OUT_DURATION_MILLIS,
            )
    ) togetherWith
        fadeOut(animationSpec = tween(durationMillis = NAVIGATION_FADE_OUT_DURATION_MILLIS))

private const val NAVIGATION_FADE_OUT_DURATION_MILLIS = 90
private const val NAVIGATION_FADE_IN_DURATION_MILLIS = 220
