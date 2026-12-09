package com.kurobello.tallybook.core.data.dataset

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether the app is in the foreground, as the platform reports it for the whole process rather
 * than for one Activity: recreating an Activity (rotation) is not a background. Dataset switches
 * observed from storage wait for it: a switch needs the shell to leave composition, and the window
 * recomposer is paused while the Activity is stopped. [SessionForegroundRelay] turns its edges into
 * the open session's lifecycle callbacks.
 */
class AppForeground {
  val isForeground: StateFlow<Boolean>
    field = MutableStateFlow(false)

  fun set(foreground: Boolean) {
    isForeground.value = foreground
  }
}
