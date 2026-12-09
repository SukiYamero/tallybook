package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.runLocalDataOperation
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import kotlinx.coroutines.CoroutineDispatcher
import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSTemporaryDirectory

private const val EXPORT_PREFIX = "tallybook-"
private const val EXPORT_SUFFIX = ".csv"

class IosLocalArtifacts(
    private val ioDispatcher: CoroutineDispatcher,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : LocalArtifacts {

  override suspend fun clearExports(): DataOutcome<Unit> =
      runLocalDataOperation(ioDispatcher, failures, DataOperation.EXPORT_CLEAR) {
        val directory: Path = NSTemporaryDirectory().trimEnd('/').toPath()
        val files =
            FileSystem.SYSTEM.listOrNull(directory).orEmpty().filter {
              it.name.startsWith(EXPORT_PREFIX) && it.name.endsWith(EXPORT_SUFFIX)
            }
        // Every file is tried, so one stubborn file never keeps the rest of the data on disk.
        val kept = files.count {
          try {
            FileSystem.SYSTEM.delete(it, mustExist = false)
            false
          } catch (_: IOException) {
            true
          }
        }
        if (kept > 0) throw IOException("Could not delete $kept export files")
      }
}
