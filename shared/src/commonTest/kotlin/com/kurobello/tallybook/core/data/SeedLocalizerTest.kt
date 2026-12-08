package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.Categoria
import com.kurobello.tallybook.core.model.DataOutcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.test.runTest

class SeedLocalizerTest {
  @Test
  fun localizeRewritesTheSeededCatalogInTheResolvedLanguage() = runTest {
    val categorias = RecordingCategorias()
    val localizer =
        SeedLocalizer(categorias, CategorySeedProvider { it.key.removePrefix("string:") })

    assertIs<DataOutcome.Success<Unit>>(localizer.localize())

    val localized = categorias.localized.single()
    assertEquals(59, localized.size)
    assertEquals("category_comida", localized.first { it.id == "cat_comida" }.nombre)
  }
}

private class RecordingCategorias : CategoriaRepository by UnsupportedCategoriaRepository {
  val localized = mutableListOf<List<Categoria>>()

  override suspend fun localizeSeeded(categorias: List<Categoria>): DataOutcome<Unit> {
    localized += categorias
    return DataOutcome.Success(Unit)
  }
}
