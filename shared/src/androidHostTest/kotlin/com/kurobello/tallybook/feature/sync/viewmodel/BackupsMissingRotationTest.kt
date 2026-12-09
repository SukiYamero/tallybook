package com.kurobello.tallybook.feature.sync.viewmodel

import androidx.activity.ComponentActivity
import com.kurobello.tallybook.core.data.dataset.AppForeground
import com.kurobello.tallybook.core.data.dataset.LocalEraseResult
import com.kurobello.tallybook.core.data.dataset.TransitionState
import com.kurobello.tallybook.core.data.dataset.attachProcessLifecycle
import com.kurobello.tallybook.core.data.dataset.followProcess
import com.kurobello.tallybook.core.model.sync.SyncStatus
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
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
internal class BackupsMissingRotationTest {
  private var launched: ActivityController<ComponentActivity>? = null

  @Before fun startProcessLifecycle() = attachProcessLifecycle()

  @After
  fun leaveProcess() {
    launched?.pause()?.stop()?.destroy()
    ShadowLooper.idleMainLooper(1, TimeUnit.SECONDS)
  }

  @Test
  fun `a dismissed choice stays dismissed when the Activity is recreated`() = runTest {
    val foreground = AppForeground().apply { followProcess() }
    val activity =
        Robolectric.buildActivity(ComponentActivity::class.java).setup().also { launched = it }
    val viewModel = BackupsMissingViewModel(RotationGateway(), foreground, backgroundScope)
    runCurrent()
    assertEquals(BackupsMissingStep.Choice, viewModel.uiState.value.step)
    viewModel.onNotNow()
    runCurrent()
    assertNull(viewModel.uiState.value.step)

    activity.recreate()
    ShadowLooper.idleMainLooper()
    runCurrent()

    assertTrue(foreground.isForeground.value)
    assertNull(viewModel.uiState.value.step)
  }
}

private class RotationGateway : BackupsMissingGateway {
  override val status = MutableStateFlow<SyncStatus?>(SyncStatus.BackupsMissing)
  override val transition = MutableStateFlow<TransitionState>(TransitionState.Idle(null))

  override suspend fun backUpAgain() = Unit

  override fun erase(): Deferred<LocalEraseResult?> = CompletableDeferred(LocalEraseResult.Erased)
}
