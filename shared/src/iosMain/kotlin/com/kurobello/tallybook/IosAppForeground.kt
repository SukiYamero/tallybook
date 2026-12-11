package com.kurobello.tallybook

import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.LifecycleStartEffect
import com.kurobello.tallybook.core.data.dataset.AppForeground
import org.koin.compose.koinInject

/** The single view controller's lifecycle is the app's: it is never recreated by a rotation. */
@Composable
internal fun IosAppForegroundEffect() {
  val foreground: AppForeground = koinInject()
  LifecycleStartEffect(foreground) {
    foreground.set(true)
    onStopOrDispose { foreground.set(false) }
  }
}
