package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome

private val PATH_SEPARATORS = charArrayOf('/', '\\')

enum class ExportDestination {
  DOWNLOADS,
  SHARE_SHEET,
}

interface MovimientoExporter {

  /**
   * Writes [csv] as UTF-8 to a file named [fileName] where the platform hands it to the person.
   * [ExportDestination.DOWNLOADS] adds a file to the Downloads folder, never replacing one.
   * [ExportDestination.SHARE_SHEET] writes an app-private file in [owner]'s export folder,
   * replacing that owner's previous one, and only means the sheet was presented: the platforms do
   * not report a cancelled sheet back reliably.
   */
  suspend fun export(
      owner: ExportOwner,
      fileName: String,
      csv: String,
  ): DataOutcome<ExportDestination>
}

// The name is joined onto a platform directory, so a separator or dot segment would escape it.
internal fun invalidExportFileName(fileName: String): DataOutcome.Failure? =
    if (fileName.isBlank() || fileName.startsWith('.') || fileName.any { it in PATH_SEPARATORS }) {
      DataOutcome.Failure(DataError.InvalidInput("Invalid export file name: '$fileName'"))
    } else {
      null
    }
