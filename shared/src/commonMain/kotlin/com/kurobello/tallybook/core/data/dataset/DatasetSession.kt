package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetAccess
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlinx.coroutines.CoroutineScope
import org.koin.core.qualifier.named
import org.koin.core.scope.Scope

/** Qualifier of the Koin scope that holds everything bound to one open dataset. */
val datasetScopeQualifier = named("DatasetScope")

/** Qualifier of the session's job scope, declared in the Koin scope before the session opens. */
val sessionJobsQualifier = named("SessionJobs")

/** Identifies one shell composition; the epoch never repeats within a controller. */
data class SessionKey(val datasetId: DatasetId, val epoch: Long)

/** Implemented by session-scoped components that follow the app's foreground state. */
interface SessionLifecycleListener {
  /** Called once, after the session is published as open and before any shell attaches. */
  fun onOpen() = Unit

  fun onForeground()

  fun onBackground()

  companion object {
    /** For a session that has nothing to do on lifecycle changes. */
    val None: SessionLifecycleListener =
        object : SessionLifecycleListener {
          override fun onForeground() = Unit

          override fun onBackground() = Unit
        }
  }
}

class DatasetSession
internal constructor(
    val dataset: Dataset,
    val access: DatasetAccess,
    val epoch: Long,
    val scope: Scope,
    val jobs: CoroutineScope,
) {
  val key: SessionKey = SessionKey(dataset.id, epoch)

  /** Only a linked Google session has a sync coordinator and the pieces built on it. */
  val syncsToDrive: Boolean = dataset is Dataset.Google && access == DatasetAccess.Linked

  internal fun onOpen() = listeners().forEach(SessionLifecycleListener::onOpen)

  fun onForeground() = listeners().forEach(SessionLifecycleListener::onForeground)

  fun onBackground() = listeners().forEach(SessionLifecycleListener::onBackground)

  private fun listeners(): List<SessionLifecycleListener> = scope.getAll()
}
