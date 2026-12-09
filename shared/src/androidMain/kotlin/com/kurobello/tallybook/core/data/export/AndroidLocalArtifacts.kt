package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.runLocalDataOperation
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher

class AndroidLocalArtifacts(
    private val exportsDirectory: File,
    private val ioDispatcher: CoroutineDispatcher,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : LocalArtifacts {

  override suspend fun clearExports(): DataOutcome<Unit> =
      runLocalDataOperation(ioDispatcher, failures, DataOperation.EXPORT_CLEAR) {
        if (exportsDirectory.exists()) {
          val files = exportsDirectory.listFiles() ?: throw IOException("Cannot read the exports")
          // Every file is tried, so one stubborn file never keeps the rest of the data on disk.
          val kept = files.count { !it.deleteRecursively() }
          if (kept > 0) throw IOException("Could not delete $kept export files")
        }
      }
}
