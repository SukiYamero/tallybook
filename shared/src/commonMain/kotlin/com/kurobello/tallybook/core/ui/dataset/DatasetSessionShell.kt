package com.kurobello.tallybook.core.ui.dataset

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.RememberObserver
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.defaultViewModelCreationExtras
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.rememberViewModelStoreOwner
import com.kurobello.tallybook.core.data.dataset.ActiveDataset
import com.kurobello.tallybook.core.data.dataset.ActiveDatasetController
import com.kurobello.tallybook.core.data.dataset.DatasetSession
import com.kurobello.tallybook.core.data.dataset.SessionKey

/**
 * Renders [content] inside the open session [sessionKey]: its own ViewModel store, its scope in
 * [LocalDatasetScope] and its lifecycle callbacks. A new key, a close, or a session that is not
 * open shows [loading] and disposes the content with every ViewModel, draft and Undo it held.
 */
@Composable
fun DatasetSessionShell(
    controller: ActiveDatasetController,
    sessionKey: SessionKey,
    loading: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
  // Android's window recomposer pauses while the Activity is stopped, so a close requested in the
  // background completes at the next start (or when the Activity is destroyed). Collecting without
  // the lifecycle keeps the latest state ready for that first frame.
  val active by controller.active.collectAsState()
  val session = (active as? ActiveDataset.Open)?.session?.takeIf { it.key == sessionKey }
  if (session == null) {
    loading()
  } else {
    key(session.key) { OpenSessionShell(controller, session, loading, content) }
  }
}

@Composable
internal fun OpenSessionShell(
    controller: ActiveDatasetController,
    session: DatasetSession,
    loading: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
  // Declared before the owner: forgotten in reverse order, so the store clears before the release
  // lets a pending close run.
  val attachment = remember { ShellAttachment(controller, session.key) }
  if (!attachment.attached) {
    loading()
    return
  }
  val owner = rememberSessionViewModelStoreOwner()
  LifecycleResumeEffect(session) {
    session.onForeground()
    onPauseOrDispose {}
  }
  LifecycleEventEffect(Lifecycle.Event.ON_STOP) { session.onBackground() }
  CompositionLocalProvider(
      LocalViewModelStoreOwner provides owner,
      LocalDatasetScope provides session.scope,
      content = content,
  )
}

@Composable
private fun rememberSessionViewModelStoreOwner(): ViewModelStoreOwner {
  val parent = requireNotNull(LocalViewModelStoreOwner.current)
  // Intent extras may contain newly copied Bundles on every read of the same Activity.
  val extras = remember(parent) { parent.defaultViewModelCreationExtras }
  return rememberViewModelStoreOwner(parent = parent, defaultCreationExtras = extras)
}

/**
 * Attaches while the shell composes, before anything resolves from the scope: a `DisposableEffect`
 * would attach after the composition, when a close that saw no shell may already have closed it.
 * The observer callbacks release it when the composition is disposed or abandoned.
 */
private class ShellAttachment(
    private val controller: ActiveDatasetController,
    private val key: SessionKey,
) : RememberObserver {
  val attached: Boolean = controller.attachShell(key)

  override fun onRemembered() = Unit

  override fun onForgotten() = release()

  override fun onAbandoned() = release()

  private fun release() {
    if (attached) controller.releaseShell(key)
  }
}
