package com.kurobello.tallybook.feature.profile.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.unit.Dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.kurobello.tallybook.core.ui.dataset.LocalDatasetScope
import com.kurobello.tallybook.core.ui.feedback.ManagementFeedbackQueue
import com.kurobello.tallybook.core.ui.feedback.ManagementOutcome
import com.kurobello.tallybook.core.ui.navigation.Destination
import com.kurobello.tallybook.core.ui.navigation.DestinationModalController
import com.kurobello.tallybook.core.ui.navigation.PrimaryModalCoordinator
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileActions
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileEffect
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileSheetKind
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileUiState
import com.kurobello.tallybook.feature.profile.viewmodel.ProfileViewModel
import kotlin.time.Clock
import kotlinx.coroutines.flow.Flow
import org.koin.compose.viewmodel.koinViewModel

@Composable
@Suppress("LongParameterList")
internal fun ProfileRoute(
    bottomBarClearance: Dp,
    modals: PrimaryModalCoordinator,
    active: Boolean,
    onOpenSecondary: (Destination) -> Unit,
    feedback: ManagementFeedbackQueue,
    modifier: Modifier = Modifier,
) {
  val viewModel: ProfileViewModel = koinViewModel(scope = LocalDatasetScope.current)
  val state = viewModel.uiState.collectAsStateWithLifecycle()
  val uiState by state
  val controller = remember(viewModel, state) { ProfileSheetController(viewModel, state) }
  DisposableEffect(modals, controller, active) {
    if (active) modals.attach(controller)
    onDispose { modals.detach(controller) }
  }
  val actions =
      remember(viewModel, modals, controller) {
        object : ProfileActions by viewModel {
          override fun onOpenSheet(kind: ProfileSheetKind): Boolean {
            controller.requested = kind
            return modals.tryOpenDestinationModal(controller)
          }
        }
      }
  val lifecycle = LocalLifecycleOwner.current.lifecycle
  val uriHandler = LocalUriHandler.current
  LaunchedEffect(viewModel, lifecycle, feedback, uriHandler) {
    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
      viewModel.effects.collectProfileEffects(uriHandler, feedback::enqueue)
    }
  }
  // Read again when the tab returns or the status changes, so a relative time is never stale
  // without a ticking clock that would make a live region announce every minute.
  val now = remember(active, uiState.backup.status) { Clock.System.now() }
  ProfileScreen(
      uiState,
      actions,
      onOpenSecondary,
      bottomBarClearance,
      rememberAccountEntries(),
      now,
      modifier,
  )
}

internal suspend fun Flow<ProfileEffect>.collectProfileEffects(
    uriHandler: UriHandler,
    onFeedback: (ManagementOutcome) -> Unit,
) = collect { effect ->
  when (effect) {
    is ProfileEffect.Feedback -> onFeedback(effect.outcome)
    is ProfileEffect.OpenUri -> uriHandler.openFirstAvailable(effect.uri, effect.fallbackUri)
  }
}

// A phone with no app that opens the link throws; the status line already says what to do.
private fun UriHandler.openFirstAvailable(uri: String, fallbackUri: String?) {
  try {
    openUri(uri)
  } catch (_: IllegalArgumentException) {
    if (fallbackUri == null) return
    try {
      openUri(fallbackUri)
    } catch (_: IllegalArgumentException) {}
  }
}

private class ProfileSheetController(
    private val viewModel: ProfileViewModel,
    private val state: State<ProfileUiState>,
) : DestinationModalController {
  var requested: ProfileSheetKind = ProfileSheetKind.CURRENCY

  // Reads the snapshot State so shell feedback recomposes when a sheet opens or hides.
  override val hasActiveSession: Boolean
    get() = state.value.sheet != null

  override fun open(): Boolean = viewModel.onOpenSheet(requested)
}
