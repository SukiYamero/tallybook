package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import okio.IOException
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.create
import platform.Foundation.writeToFile
import platform.UIKit.UIActivityViewController
import platform.UIKit.UIApplication
import platform.UIKit.UIViewController
import platform.UIKit.UIWindowScene
import platform.UIKit.popoverPresentationController

class IosMovimientoExporter(
    private val ioDispatcher: CoroutineDispatcher,
    private val mainDispatcher: CoroutineDispatcher,
    private val failures: DataFailureReporter = DataFailureReporter.None,
) : MovimientoExporter {

  override suspend fun export(
      owner: ExportOwner,
      fileName: String,
      csv: String,
  ): DataOutcome<ExportDestination> {
    invalidExportFileName(fileName)?.let {
      return it
    }
    failures.onWrite(DataOperation.EXPORT_WRITE)
    val path = withContext(ioDispatcher) { writeUtf8(owner, fileName, csv) }
    return if (path != null) {
      withContext(mainDispatcher) { presentShareSheet(path) }
    } else {
      val failure = IllegalStateException("Could not write the export")
      failures.onFailure(DataOperation.EXPORT_WRITE, failure)
      DataOutcome.Failure(DataError.Local(failure))
    }
  }

  /**
   * The written file's path, or `null` when the owner's folder or the file could not be written.
   */
  @OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
  private fun writeUtf8(owner: ExportOwner, fileName: String, csv: String): String? {
    val directory =
        try {
          IosExportFiles().prepare(owner)
        } catch (_: IOException) {
          return null
        }
    val path = (directory / fileName).toString()
    val written =
        NSString.create(string = csv)
            .writeToFile(path, atomically = true, encoding = NSUTF8StringEncoding, error = null)
    return path.takeIf { written }
  }

  private fun presentShareSheet(path: String): DataOutcome<ExportDestination> {
    val presenter =
        topViewController()
            ?: return IllegalStateException("No view controller to present from").let {
              failures.onFailure(DataOperation.EXPORT_WRITE, it)
              DataOutcome.Failure(DataError.Unknown(it))
            }
    val sheet =
        UIActivityViewController(
            activityItems = listOf(NSURL.fileURLWithPath(path)),
            applicationActivities = null,
        )
    // iPad presents the sheet as a popover and raises an exception when it has no anchor.
    sheet.popoverPresentationController?.sourceView = presenter.view
    presenter.presentViewController(sheet, animated = true, completion = null)
    return DataOutcome.Success(ExportDestination.SHARE_SHEET)
  }

  private fun topViewController(): UIViewController? {
    val keyWindow =
        UIApplication.sharedApplication.connectedScenes
            .filterIsInstance<UIWindowScene>()
            .firstNotNullOfOrNull { it.keyWindow }
    var controller = keyWindow?.rootViewController
    while (controller?.presentedViewController != null) {
      controller = controller.presentedViewController
    }
    return controller
  }
}
