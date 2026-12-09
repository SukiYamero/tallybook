package com.kurobello.tallybook.di

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import com.kurobello.tallybook.core.data.dataset.datasetScopeQualifier
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.ui.dataset.LocalDatasetScope
import org.koin.compose.KoinIsolatedContext
import org.koin.core.Koin
import org.koin.core.KoinApplication
import org.koin.core.scope.Scope

/**
 * The dataset scope as the controller creates it, without opening a database: scoped ViewModels
 * resolve their global dependencies through the root scope link.
 */
internal fun Koin.testDatasetScope(
    dataset: Dataset = Dataset.Guest,
    access: DatasetAccess = DatasetAccess.Linked,
): Scope =
    getOrCreateScope("test-dataset-${dataset.id}-$access", datasetScopeQualifier).also {
      if (it.getOrNull<Dataset>() == null) it.declare<Dataset>(dataset)
      if (it.getOrNull<DatasetAccess>() == null) it.declare<DatasetAccess>(access)
    }

@Composable
internal fun KoinDatasetContext(application: KoinApplication, content: @Composable () -> Unit) {
  KoinIsolatedContext(application) {
    CompositionLocalProvider(
        LocalDatasetScope provides application.koin.testDatasetScope(),
        content = content,
    )
  }
}
