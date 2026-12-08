package com.kurobello.tallybook.feature.driveprobe.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.network.google.DriveProbeResult
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.dataset.LocalDatasetScope
import com.kurobello.tallybook.core.ui.layout.TallybookScreenFrame
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.driveprobe.viewmodel.DriveProbeActions
import com.kurobello.tallybook.feature.driveprobe.viewmodel.DriveProbeUiState
import com.kurobello.tallybook.feature.driveprobe.viewmodel.DriveProbeViewModel
import org.koin.compose.viewmodel.koinViewModel

@Composable
internal fun DriveProbeRoute(modifier: Modifier = Modifier) {
  val viewModel: DriveProbeViewModel = koinViewModel(scope = LocalDatasetScope.current)
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  DriveProbeScreen(uiState = uiState, actions = viewModel, modifier = modifier)
}

@Composable
internal fun DriveProbeScreen(
    uiState: DriveProbeUiState,
    actions: DriveProbeActions,
    modifier: Modifier = Modifier,
) {
  TallybookScreenFrame(modifier = modifier) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space16),
    ) {
      item(key = "title") {
        TallybookText(
            text = DRIVE_PROBE_TITLE,
            modifier = Modifier.semantics { heading() },
            style = TallybookTheme.typography.headline,
        )
      }
      item(key = "run") {
        TallybookButton(
            onClick = actions::onRun,
            enabled = uiState.canRun,
            modifier = Modifier.fillMaxWidth(),
        ) {
          TallybookText(text = runLabel(uiState))
        }
      }
      uiState.error?.let { error ->
        item(key = "error") { TallybookText(text = "Probe could not start: ${error.name}") }
      }
      uiState.report?.let { report ->
        items(report.results, key = { it.behavior.name }) { result -> ProbeResultRow(result) }
        item(key = "cleanup") { TallybookText(text = cleanupLabel(report.leftoverFiles)) }
      }
    }
  }
}

@Composable
private fun ProbeResultRow(result: DriveProbeResult) {
  TallybookText(
      text = "${result.behavior.name}: ${result.verdict.name}",
      style = TallybookTheme.typography.bodyEmphasis,
  )
  TallybookText(text = result.observation, style = TallybookTheme.typography.bodySmall)
}

private fun runLabel(state: DriveProbeUiState): String =
    when {
      state.isRunning -> "Running..."
      !state.hasAccount -> "Link a Google account first"
      else -> "Run probe"
    }

private fun cleanupLabel(leftoverFiles: Int): String =
    if (leftoverFiles == 0) "Cleanup: complete"
    else "Cleanup: $leftoverFiles probe file(s) may remain in appDataFolder"

internal const val DRIVE_PROBE_TITLE = "Drive contract probe"
