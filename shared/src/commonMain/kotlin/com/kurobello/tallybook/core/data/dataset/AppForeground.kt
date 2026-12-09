package com.kurobello.tallybook.core.data.dataset

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Whether an Activity of this process is started. Dataset switches observed from storage wait for
 * it: a switch needs the shell to leave composition, and the window recomposer is paused while the
 * Activity is stopped.
 */
class AppForeground {
  val isForeground: StateFlow<Boolean>
    field = MutableStateFlow(false)

  fun set(foreground: Boolean) {
    isForeground.value = foreground
  }
}
