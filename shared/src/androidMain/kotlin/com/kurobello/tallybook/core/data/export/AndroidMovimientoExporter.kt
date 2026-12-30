package com.kurobello.tallybook.core.data.export

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.data.runLocalDataOperation
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import java.io.IOException
import kotlinx.coroutines.CoroutineDispatcher

private const val CSV_MIME_TYPE = "text/csv"
private const val PENDING = 1
private const val PUBLISHED = 0

class AndroidMovimientoExporter(
    context: Context,
    private val ioDispatcher: CoroutineDispatcher,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : MovimientoExporter {

  private val resolver: ContentResolver = context.applicationContext.contentResolver

  override suspend fun export(
      owner: ExportOwner,
      fileName: String,
      csv: String,
  ): DataOutcome<ExportDestination> =
      invalidExportFileName(fileName)
          ?: runLocalDataOperation(ioDispatcher, failures, DataOperation.EXPORT_WRITE) {
            saveToDownloads(fileName, csv)
            ExportDestination.DOWNLOADS
          }

  private fun saveToDownloads(fileName: String, csv: String) {
    val uri = insertPending(fileName)
    var isPublished = false
    try {
      val stream = resolver.openOutputStream(uri) ?: throw IOException("Cannot open the export")
      stream.use { it.write(csv.toByteArray(Charsets.UTF_8)) }
      publish(uri)
      isPublished = true
    } finally {
      if (!isPublished) resolver.delete(uri, null, null)
    }
  }

  private fun insertPending(fileName: String): Uri {
    val values =
        ContentValues().apply {
          put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
          put(MediaStore.MediaColumns.MIME_TYPE, CSV_MIME_TYPE)
          put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
          put(MediaStore.MediaColumns.IS_PENDING, PENDING)
        }
    val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    return resolver.insert(downloads, values) ?: throw IOException("Cannot create the export")
  }

  private fun publish(uri: Uri) {
    val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, PUBLISHED) }
    if (resolver.update(uri, values, null, null) == 0)
        throw IOException("Cannot publish the export")
  }
}
