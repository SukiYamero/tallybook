package com.kurobello.tallybook.core.data.dataset

import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner

/**
 * Makes [AppForeground] follow the process: started while any Activity is started. The process
 * lifecycle stops only after the last Activity has been stopped for a moment, so recreating an
 * Activity (rotation) or moving between two of them never reports a background. Call it from the
 * main thread.
 */
internal fun AppForeground.followProcess(
    lifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle
) {
  lifecycle.addObserver(
      object : DefaultLifecycleObserver {
        override fun onStart(owner: LifecycleOwner) = set(true)

        override fun onStop(owner: LifecycleOwner) = set(false)
      }
  )
}
