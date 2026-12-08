package com.kurobello.tallybook.core.data

import com.kurobello.tallybook.core.model.DataOutcome

/** Rewrites seeded category names in the process default language. */
class SeedLocalizer(
    private val categoriaRepository: CategoriaRepository,
    private val categorySeedProvider: CategorySeedProvider,
) {
  suspend fun localize(): DataOutcome<Unit> =
      categoriaRepository.localizeSeeded(categorySeedProvider.getCategories())
}
