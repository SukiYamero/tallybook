package com.kurobello.tallybook.core.ui.dataset

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import com.kurobello.tallybook.core.data.CategoriaRepository
import com.kurobello.tallybook.core.data.CategorySeedProvider
import com.kurobello.tallybook.core.data.SeedLocalizer
import com.kurobello.tallybook.core.data.UnsupportedCategoriaRepository
import com.kurobello.tallybook.core.data.dataset.SessionKey
import com.kurobello.tallybook.core.model.AppLocale
import com.kurobello.tallybook.core.model.Categoria
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
internal class SeedLocalizationEffectHostTest {
  @Test
  fun `a locale change and a new session key each localize once`() = runTest {
    val categorias = LocaleRecordingCategorias()
    val locale = mutableStateOf<AppLocale?>(null)
    val sessionKey = mutableStateOf(SessionKey(DatasetId.GUEST, 1))
    val clock = EffectFrameClock()
    val recomposer = Recomposer(coroutineContext + clock)
    val job = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
    val composition = Composition(EffectApplier(), recomposer)
    val localizer = SeedLocalizer(categorias, CategorySeedProvider { it.key })
    composition.setContent {
      ProcessDefaultLocale(categorias, locale.value) {
        SeedLocalizationEffect(localizer, locale.value, sessionKey.value)
      }
    }

    fun change(block: () -> Unit) {
      block()
      Snapshot.sendApplyNotifications()
    }

    runCurrent()
    assertEquals(listOf<AppLocale?>(null), categorias.localizedIn)

    change { locale.value = AppLocale.EN }
    runCurrent()
    assertEquals(listOf(null, AppLocale.EN), categorias.localizedIn)

    change { sessionKey.value = SessionKey(DatasetId.GUEST, 2) }
    runCurrent()
    assertEquals(listOf(null, AppLocale.EN, AppLocale.EN), categorias.localizedIn)

    change {
      locale.value = AppLocale.EN
      sessionKey.value = SessionKey(DatasetId.GUEST, 2)
    }
    runCurrent()
    assertEquals(3, categorias.localizedIn.size)

    composition.dispose()
    recomposer.close()
    job.join()
  }
}

/** Mirrors `ProvideAppLocale`: the process default changes in composition, before the effects. */
@Composable
private fun ProcessDefaultLocale(
    categorias: LocaleRecordingCategorias,
    locale: AppLocale?,
    content: @Composable () -> Unit,
) {
  categorias.processDefault = locale
  content()
}

private class LocaleRecordingCategorias : CategoriaRepository by UnsupportedCategoriaRepository {
  var processDefault: AppLocale? = null
  val localizedIn = mutableListOf<AppLocale?>()

  override suspend fun localizeSeeded(categorias: List<Categoria>): DataOutcome<Unit> {
    localizedIn += processDefault
    return DataOutcome.Success(Unit)
  }
}

private class EffectApplier : AbstractApplier<Unit>(Unit) {
  override fun insertTopDown(index: Int, instance: Unit) = Unit

  override fun insertBottomUp(index: Int, instance: Unit) = Unit

  override fun remove(index: Int, count: Int) = Unit

  override fun move(from: Int, to: Int, count: Int) = Unit

  override fun onClear() = Unit
}

private class EffectFrameClock : MonotonicFrameClock {
  override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R = onFrame(0)
}
