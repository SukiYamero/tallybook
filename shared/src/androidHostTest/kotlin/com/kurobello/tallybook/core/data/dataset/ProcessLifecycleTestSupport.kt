package com.kurobello.tallybook.core.data.dataset

import android.content.Context
import androidx.lifecycle.ProcessLifecycleOwner
import org.robolectric.RuntimeEnvironment

/**
 * Starts the process lifecycle's Activity tracking for the test's Application. Its own initializer
 * refuses to run without the startup provider, which host tests have no manifest for, and the
 * attach step it calls is internal to the library.
 */
internal fun attachProcessLifecycle() {
  val attach =
      ProcessLifecycleOwner::class.java.declaredMethods.single {
        it.name.startsWith("init") && it.parameterTypes.contentEquals(arrayOf(Context::class.java))
      }
  attach.invoke(null, RuntimeEnvironment.getApplication())
}
