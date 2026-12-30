package com.kurobello.tallybook.feature.synctools.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kurobello.tallybook.core.data.sync.debug.AssociationDelayableCheckpoints
import com.kurobello.tallybook.core.data.sync.debug.CycleDelayableCheckpoints
import com.kurobello.tallybook.core.data.sync.debug.DriveReading
import com.kurobello.tallybook.core.data.sync.debug.ErasureDelayableCheckpoints
import com.kurobello.tallybook.core.data.sync.debug.SyncOverrides
import com.kurobello.tallybook.core.data.sync.debug.label
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookChoicePill
import com.kurobello.tallybook.core.ui.component.TallybookSwitchRow
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.dataset.LocalDatasetScope
import com.kurobello.tallybook.core.ui.devtools.SYNC_TOOLS_TITLE
import com.kurobello.tallybook.core.ui.layout.TallybookScreenFrame
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsActions
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsRun
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsUiState
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsViewModel
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import org.koin.compose.viewmodel.koinViewModel

internal const val NO_GOOGLE_DATASET = "No Google dataset open"

private const val THREE_CHANGES = 3
private const val TEN_CHANGES = 10
private val ThresholdChoices = listOf(null, 1, THREE_CHANGES, TEN_CHANGES)
private val DelayChoices = listOf(10.seconds, 20.seconds, 45.seconds, 90.seconds)

@Composable
internal fun SyncToolsRoute(modifier: Modifier = Modifier) {
  val viewModel: SyncToolsViewModel = koinViewModel(scope = LocalDatasetScope.current)
  val uiState by viewModel.uiState.collectAsStateWithLifecycle()
  SyncToolsScreen(uiState = uiState, actions = viewModel, modifier = modifier)
}

@Composable
internal fun SyncToolsScreen(
    uiState: SyncToolsUiState,
    actions: SyncToolsActions,
    modifier: Modifier = Modifier,
) {
  TallybookScreenFrame(modifier = modifier) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space8),
    ) {
      item(key = "title") {
        TallybookText(
            text = SYNC_TOOLS_TITLE,
            modifier = Modifier.semantics { heading() },
            style = TallybookTheme.typography.headline,
        )
      }
      if (!uiState.hasGoogleDataset) {
        item(key = "none") { TallybookText(text = NO_GOOGLE_DATASET) }
        wipeAllSection(uiState, actions)
        accountStoreSection(uiState, actions)
      } else {
        readoutSection(uiState)
        runControls(uiState, actions)
        wipeAllSection(uiState, actions)
        localSection(uiState)
        driveSection(uiState)
        poisonSection(uiState, actions)
        overridesSection(uiState.overrides, actions)
        accountStoreSection(uiState, actions)
      }
    }
  }
}

private fun LazyListScope.runControls(uiState: SyncToolsUiState, actions: SyncToolsActions) {
  item(key = "status") {
    val running = uiState.running?.let { " (running ${it.name.lowercase()})" }.orEmpty()
    TallybookText(text = "Status: ${uiState.statusCode ?: "unknown"}$running")
    uiState.lastRunCode?.let { TallybookText(text = "Last run ended: $it") }
  }
  item(key = "run-cycle") {
    TallybookButton(
        onClick = actions::onRunCycle,
        enabled = uiState.canRun,
        modifier = Modifier.fillMaxWidth(),
    ) {
      TallybookText(
          text = if (uiState.running == SyncToolsRun.Cycle) "Running..." else "Run cycle now"
      )
    }
  }
  item(key = "run-compaction") {
    TallybookButton(
        onClick = actions::onRunCompaction,
        enabled = uiState.canRun,
        modifier = Modifier.fillMaxWidth(),
    ) {
      TallybookText(
          text =
              if (uiState.running == SyncToolsRun.Compaction) "Running..." else "Run compaction now"
      )
    }
  }
  item(key = "wipe") {
    TallybookButton(
        onClick = actions::onDeleteDriveFiles,
        enabled = uiState.canRun,
        modifier = Modifier.fillMaxWidth(),
    ) {
      TallybookText(text = wipeLabel(uiState))
    }
    uiState.lastWipe?.let { TallybookText(text = wipeResult(it)) }
  }
  item(key = "refresh") {
    TallybookButton(
        onClick = actions::onRefresh,
        enabled = uiState.canRefresh,
        modifier = Modifier.fillMaxWidth(),
    ) {
      TallybookText(text = if (uiState.refreshing) "Refreshing..." else "Refresh")
    }
  }
}

private fun LazyListScope.localSection(uiState: SyncToolsUiState) {
  item(key = "local-title") { SectionTitle("Local state") }
  itemsIndexed(localLines(uiState.local), key = { index, _ -> "local-$index" }) { _, line ->
    TallybookText(text = line)
  }
}

private fun LazyListScope.driveSection(uiState: SyncToolsUiState) {
  item(key = "drive-title") { SectionTitle("Drive inspector") }
  when (val reading = uiState.drive) {
    null -> item(key = "drive-none") { TallybookText(text = "Not read yet") }
    DriveReading.NoSyncState -> item(key = "drive-no-state") { TallybookText("No sync state") }
    is DriveReading.Failed ->
        item(key = "drive-failed") {
          TallybookText(text = "Could not read Drive: ${reading.outcome}")
        }
    is DriveReading.Inspected -> {
      itemsIndexed(driveSummary(reading.inspection), key = { index, _ -> "drive-$index" }) { _, line
        ->
        TallybookText(text = line)
      }
      val shown = reading.inspection.files.take(MAX_FILE_ROWS)
      itemsIndexed(shown, key = { index, _ -> "file-$index" }) { _, file ->
        TallybookText(text = fileRow(file), style = TallybookTheme.typography.bodySmall)
      }
      val hidden = reading.inspection.files.size - shown.size
      if (hidden > 0) item(key = "drive-more") { TallybookText(text = "+$hidden more files") }
    }
  }
}

private fun LazyListScope.overridesSection(overrides: SyncOverrides, actions: SyncToolsActions) {
  item(key = "overrides-title") { SectionTitle("Overrides (in memory, debug only)") }
  item(key = "threshold") {
    ChoiceGroup(label = "Compaction at this many uncovered changes") {
      ThresholdChoices.forEach { count ->
        TallybookChoicePill(
            label = count?.toString() ?: "Default (50)",
            selected = overrides.changeThreshold == count,
            onClick = { actions.onChangeThreshold(count) },
        )
      }
    }
  }
  delaySection(overrides, actions)
  item(key = "mismatch") {
    TallybookSwitchRow(
        label = "Force a canonical-hash mismatch",
        checked = overrides.forceHashMismatch,
        onCheckedChange = actions::onForceHashMismatch,
    )
  }
  item(key = "reset") {
    TallybookButton(onClick = actions::onResetOverrides, modifier = Modifier.fillMaxWidth()) {
      TallybookText(text = "Reset overrides")
    }
  }
}

private fun LazyListScope.delaySection(overrides: SyncOverrides, actions: SyncToolsActions) {
  item(key = "delay-at") {
    ChoiceGroup(label = "Hold the cycle after") {
      TallybookChoicePill(
          label = "Off",
          selected = overrides.delayAt == null,
          onClick = { actions.onDelayCheckpoint(null) },
      )
      CycleDelayableCheckpoints.forEach { point ->
        TallybookChoicePill(
            label = point.label(),
            selected = overrides.delayAt == point,
            onClick = { actions.onDelayCheckpoint(point) },
        )
      }
    }
  }
  item(key = "delay-association") {
    ChoiceGroup(label = "Hold the association after") {
      AssociationDelayableCheckpoints.forEach { point ->
        TallybookChoicePill(
            label = point.displayLabel(),
            selected = overrides.delayAt == point,
            onClick = { actions.onDelayCheckpoint(point) },
        )
      }
    }
  }
  item(key = "delay-erasure") {
    ChoiceGroup(label = "Hold the Google erasure after") {
      ErasureDelayableCheckpoints.forEach { point ->
        TallybookChoicePill(
            label = point.displayLabel(),
            selected = overrides.delayAt == point,
            onClick = { actions.onDelayCheckpoint(point) },
        )
      }
    }
  }
  item(key = "delay-for") {
    ChoiceGroup(label = "Hold for") {
      DelayChoices.forEach { duration ->
        TallybookChoicePill(
            label = duration.label(),
            selected = overrides.delay == duration,
            onClick = { actions.onDelayDuration(duration) },
        )
      }
    }
  }
  item(key = "delay-compaction") {
    TallybookSwitchRow(
        label = "Hold only inside a compaction",
        checked = overrides.delayOnlyInCompaction,
        onCheckedChange = actions::onDelayOnlyInCompaction,
    )
  }
}

@Composable
internal fun SectionTitle(text: String) {
  TallybookText(
      text = text,
      modifier = Modifier.semantics { heading() },
      style = TallybookTheme.typography.title,
  )
}

@Composable
internal fun ChoiceGroup(label: String, choices: @Composable () -> Unit) {
  TallybookText(text = label, style = TallybookTheme.typography.bodyEmphasis)
  FlowRow(
      modifier = Modifier.fillMaxWidth().selectableGroup(),
      horizontalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4),
      verticalArrangement = Arrangement.spacedBy(TallybookTheme.spacing.space4),
  ) {
    choices()
  }
}

private fun Duration.label(): String = "${inWholeSeconds}s"
