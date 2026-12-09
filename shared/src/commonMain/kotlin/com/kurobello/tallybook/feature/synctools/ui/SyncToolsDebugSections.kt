package com.kurobello.tallybook.feature.synctools.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.ui.Modifier
import com.kurobello.tallybook.core.data.sync.debug.PoisonKind
import com.kurobello.tallybook.core.ui.component.TallybookButton
import com.kurobello.tallybook.core.ui.component.TallybookText
import com.kurobello.tallybook.core.ui.theme.TallybookTheme
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsActions
import com.kurobello.tallybook.feature.synctools.viewmodel.SyncToolsUiState

internal fun LazyListScope.readoutSection(uiState: SyncToolsUiState) {
  itemsIndexed(readoutLines(uiState.local), key = { index, _ -> "readout-$index" }) { _, line ->
    TallybookText(text = line, style = TallybookTheme.typography.bodyEmphasis)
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
