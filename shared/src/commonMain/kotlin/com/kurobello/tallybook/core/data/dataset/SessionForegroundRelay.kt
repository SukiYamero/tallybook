package com.kurobello.tallybook.core.data.dataset

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.koin.core.scope.Scope

/**
 * Tells the open session's [SessionLifecycleListener]s when the app enters and leaves the
 * foreground, once per [AppForeground] edge. It runs on the application scope instead of in the
 * shell's composition: an Activity recreation (rotation) disposes and rebuilds the shell without
 * the app having left, and a background that arrives after the last Activity is gone still has to
 * flush.
 *
 * A session opened while the app is in the foreground hears it at once; a new key on the same scope
 * ([ActiveDatasetController.bumpEpoch]) is not a new foreground.
 */
class SessionForegroundRelay(
    private val controller: ActiveDatasetController,
    private val foreground: AppForeground,
    private val scope: CoroutineScope,
) {
  private val started = MutableStateFlow(false)

  /** Idempotent: the Activity composes it on every start over a live process. */
  fun start() {
    if (started.compareAndSet(expect = false, update = true)) scope.launch { relay() }
  }

  private suspend fun relay() {
    var scopeHeard: Scope? = null
    var heardForeground = false
    combine(controller.active, foreground.isForeground) { active, inForeground ->
          (active as? ActiveDataset.Open)?.session to inForeground
        }
        .collect { (session, inForeground) ->
          if (session?.scope !== scopeHeard) {
            scopeHeard = session?.scope
            heardForeground = false
          }
          if (session != null && inForeground != heardForeground) {
            heardForeground = inForeground
            deliver(session, inForeground)
          }
        }
  }

  // Holding the shell reference keeps a close from closing the scope under the listeners.
  private fun deliver(session: DatasetSession, inForeground: Boolean) {
    if (!controller.attachShell(session.key)) return
    try {
      if (inForeground) session.onForeground() else session.onBackground()
    } finally {
      controller.releaseShell(session.key)
    }
  }
}
