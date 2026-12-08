package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.CoroutineScope
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope

/** Qualifier of the Koin scope that holds everything bound to one open dataset. */
val datasetScopeQualifier = named("DatasetScope")

/** Identifies one shell composition; the epoch never repeats within a controller. */
data class SessionKey(val datasetId: DatasetId, val epoch: Long)

/** Implemented by session-scoped components that follow the app's foreground state. */
interface SessionLifecycleListener {
  fun onForeground()

  fun onBackground()
}

class DatasetSession
internal constructor(
    val dataset: Dataset,
    val epoch: Long,
    val scope: Scope,
    val jobs: CoroutineScope,
) {
  val key: SessionKey = SessionKey(dataset.id, epoch)

  fun onForeground() = listeners().forEach(SessionLifecycleListener::onForeground)

  fun onBackground() = listeners().forEach(SessionLifecycleListener::onBackground)

  private fun listeners(): List<SessionLifecycleListener> = scope.getAll()
}
