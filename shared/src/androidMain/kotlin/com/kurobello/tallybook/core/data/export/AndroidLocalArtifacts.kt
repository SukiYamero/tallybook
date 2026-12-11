package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.runLocalDataOperation
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher

class AndroidLocalArtifacts(
    private val exportsDirectory: File,
    private val ioDispatcher: CoroutineDispatcher,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : LocalArtifacts {

  override suspend fun clearExports(owner: ExportOwner): DataOutcome<Unit> =
      runLocalDataOperation(ioDispatcher, failures, DataOperation.EXPORT_CLEAR) {
        AndroidExportFiles(exportsDirectory).clear(owner)
      }
}
