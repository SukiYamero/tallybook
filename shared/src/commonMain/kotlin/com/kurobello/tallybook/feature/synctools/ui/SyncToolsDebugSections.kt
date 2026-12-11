package com.kurobello.tallybook.feature.synctools.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.Modifier
import com.kurobello.tallybook.core.data.sync.debug.PoisonKind
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookChoicePill
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.component.TallybookTextField
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsActions
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsUiState

internal fun LazyListScope.readoutSection(uiState: SyncToolsUiState) {
  itemsIndexed(readoutLines(uiState.local), key = { index, _ -> "readout-$index" }) { _, line ->
    TallybookText(text = line, style = TallybookTheme.typography.bodyEmphasis)
  }
}

internal fun LazyListScope.wipeAllSection(uiState: SyncToolsUiState, actions: SyncToolsActions) {
  item(key = "wipe-all-title") { SectionTitle("Drive folder (debug only)") }
  item(key = "wipe-all-note") { TallybookText(text = WIPE_ALL_NOTE) }
  item(key = "wipe-all") {
    TallybookButton(
        onClick = actions::onWipeAllDriveFiles,
        enabled = uiState.canWipeAll,
        modifier = Modifier.fillMaxWidth(),
    ) {
      TallybookText(text = wipeAllLabel(uiState))
    }
    uiState.lastWipeAll?.let { TallybookText(text = wipeAllResult(it)) }
  }
}

internal fun LazyListScope.poisonSection(uiState: SyncToolsUiState, actions: SyncToolsActions) {
  item(key = "poison-title") { SectionTitle("Poison files (debug only)") }
  item(key = "poison-note") { TallybookText(text = POISON_NOTE) }
  PoisonKind.entries.forEach { kind ->
    item(key = "poison-${kind.code}") {
      TallybookButton(
          onClick = { actions.onUploadPoison(kind) },
          enabled = uiState.canRun,
          modifier = Modifier.fillMaxWidth(),
      ) {
        TallybookText(text = poisonUploadLabel(kind, uiState))
      }
    }
  }
  markerSection(uiState, actions)
  item(key = "poison-upload-result") {
    uiState.lastPoisonUpload?.let { TallybookText(text = poisonUploadResult(it.kind, it.result)) }
  }
  item(key = "poison-delete") {
    TallybookButton(
        onClick = actions::onDeletePoisonFiles,
        enabled = uiState.canRun,
        modifier = Modifier.fillMaxWidth(),
    ) {
      TallybookText(text = poisonDeleteLabel(uiState))
    }
    uiState.lastPoisonDelete?.let { TallybookText(text = poisonDeleteResult(it)) }
  }
}

private fun LazyListScope.markerSection(uiState: SyncToolsUiState, actions: SyncToolsActions) {
  item(key = "marker-target") {
    TallybookTextField(
        value = uiState.markerTarget,
        onValueChange = actions::onMarkerTargetChange,
        label = "Dataset ID the marker names",
        modifier = Modifier.fillMaxWidth(),
    )
  }
  if (uiState.listedDatasetIds.isNotEmpty()) {
    item(key = "marker-listed") {
      ChoiceGroup(label = "Or pick a listed dataset") {
        uiState.listedDatasetIds.forEach { id ->
          TallybookChoicePill(
              label = "...${id.value.takeLast(ID_SUFFIX)}",
              selected = uiState.markerTarget == id.value,
              onClick = { actions.onMarkerTargetChange(id.value) },
          )
        }
      }
    }
  }
  item(key = "marker-plant") {
    TallybookButton(
        onClick = actions::onPlantEraseMarker,
        enabled = uiState.canRun && uiState.markerTarget.isNotBlank(),
        modifier = Modifier.fillMaxWidth(),
    ) {
      TallybookText(text = poisonUploadLabel(null, uiState))
    }
  }
}

internal fun LazyListScope.accountStoreSection(
    uiState: SyncToolsUiState,
    actions: SyncToolsActions,
) {
  if (!uiState.canResetAccountStore) return
  item(key = "account-store-title") { SectionTitle("Device account store (debug only)") }
  item(key = "account-store-note") { TallybookText(text = ACCOUNT_STORE_NOTE) }
  item(key = "account-store-reset") {
    TallybookButton(onClick = actions::onResetAccountStore, modifier = Modifier.fillMaxWidth()) {
      TallybookText(text = accountStoreResetLabel(uiState))
    }
    uiState.lastAccountStoreReset?.let { TallybookText(text = accountStoreResetResult(it)) }
  }
}

private const val ID_SUFFIX = 4

internal const val ACCOUNT_STORE_NOTE =
    "Removes only a retained-datasets document or owed sign-out that cannot be read, so a " +
        "developer is not forced to clear the app's data. A readable store is never changed. " +
        "The dataset files stay on the phone."
