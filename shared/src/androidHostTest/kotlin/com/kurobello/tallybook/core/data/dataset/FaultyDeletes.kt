package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.database.DatabaseDriverFactory
import com.kurobello.tallybook.core.model.dataset.Dataset
import java.io.IOException

/** Real files whose database deletes fail for the datasets [failing] names. */
internal class FaultyDeletes(private val delegate: DatabaseDriverFactory) :
    DatabaseDriverFactory by delegate {
  var failing: (Dataset) -> Boolean = { false }

  override fun deleteDatabase(dataset: Dataset) {
    if (failing(dataset)) throw IOException("disk")
    delegate.deleteDatabase(dataset)
  }
}
