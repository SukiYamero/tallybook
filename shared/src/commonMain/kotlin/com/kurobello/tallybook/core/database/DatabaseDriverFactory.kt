package com.kurobello.tallybook.core.database

import app.cash.sqldelight.db.SqlDriver
import com.kurobello.tallybook.core.model.dataset.Dataset

// A plain interface, not an expect class: the Android binding needs a Context that iOS has no
// analogue for, tests substitute an in-memory driver, and expect/actual classes are still Beta in
// Kotlin 2.4 (they warn unless -Xexpect-actual-classes is on).
internal interface DatabaseDriverFactory {
  fun createDriver(dataset: Dataset): SqlDriver

  /** The caller closes the dataset's driver first; a dataset without files is already deleted. */
  fun deleteDatabase(dataset: Dataset)
}
