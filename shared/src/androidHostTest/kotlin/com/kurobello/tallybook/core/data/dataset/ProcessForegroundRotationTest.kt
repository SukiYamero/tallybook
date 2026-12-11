package com.kurobello.tallybook.core.data.dataset

import androidx.activity.ComponentActivity
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ActivityController
import org.robolectric.shadows.ShadowLooper

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
internal class ProcessForegroundRotationTest {
  private var launched: ActivityController<ComponentActivity>? = null

  @Before fun startProcessLifecycle() = attachProcessLifecycle()

  private fun launch(): ActivityController<ComponentActivity> =
      Robolectric.buildActivity(ComponentActivity::class.java).setup().also { launched = it }

  @After
  fun leaveProcess() {
    launched?.pause()?.stop()?.destroy()
    ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
  }

  @Test
  fun `recreating the Activity never reports a background`() = runTest {
    val foreground = AppForeground()
    foreground.followProcess()
    val seen = mutableListOf<Boolean>()
    backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
      foreground.isForeground.toList(seen)
    }
    val activity = launch()
    assertTrue(foreground.isForeground.value)

    activity.recreate()
    ShadowLooper.idleMainLooper()

    assertTrue(foreground.isForeground.value)
    assertEquals(listOf(false, true), seen)
  }

  @Test
  fun `leaving the last Activity reports a background once the process lifecycle settles`() =
      runTest {
        val foreground = AppForeground()
        foreground.followProcess()
        val activity = launch()
        assertTrue(foreground.isForeground.value)

        activity.pause().stop()
        ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)

        assertFalse(foreground.isForeground.value)
      }
}
