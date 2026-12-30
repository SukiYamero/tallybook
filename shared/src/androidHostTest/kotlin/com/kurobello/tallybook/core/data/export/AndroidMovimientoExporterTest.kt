package com.kurobello.tallybook.core.data.export

import android.content.Context
import android.provider.MediaStore
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

private const val FILE_NAME = "tallybook-2026-03-04.csv"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidMovimientoExporterTest {

  private val context: Context = RuntimeEnvironment.getApplication()
  private lateinit var downloads: FakeDownloadsProvider
  private val reported = mutableListOf<DataOperation>()

  private val failures =
      object : DataFailureReporter {
        override fun onWrite(operation: DataOperation) = Unit

        override fun onFailure(operation: DataOperation, cause: Throwable) {
          reported += operation
        }
      }

  @Before
  fun setUp() {
    downloads =
        Robolectric.buildContentProvider(FakeDownloadsProvider::class.java)
            .create(MediaStore.AUTHORITY)
            .get()
    downloads.directory = context.cacheDir.resolve("downloads").apply { mkdirs() }
  }

  private fun export(csv: String) = runBlocking {
    AndroidMovimientoExporter(context, Dispatchers.Unconfined, failures)
        .export(ExportOwner.Guest, FILE_NAME, csv)
  }

  @Test
  fun `a saved export is published in Downloads and a second one keeps the first`() {
    assertEquals(DataOutcome.Success(ExportDestination.DOWNLOADS), export("Categoría;1,50"))
    assertEquals(DataOutcome.Success(ExportDestination.DOWNLOADS), export("second"))

    val rows = downloads.rows.values.toList()
    assertEquals(listOf("Categoría;1,50", "second"), rows.map { it.file.readText() })
    val first = rows.first().values
    assertEquals(FILE_NAME, first.getAsString(MediaStore.MediaColumns.DISPLAY_NAME))
    assertEquals("text/csv", first.getAsString(MediaStore.MediaColumns.MIME_TYPE))
    assertEquals("Download", first.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
    assertEquals(0, first.getAsInteger(MediaStore.MediaColumns.IS_PENDING))
    assertTrue(reported.isEmpty())
  }

  @Test
  fun `a write failure deletes the pending row and is reported once`() {
    downloads.failsToOpen = true

    assertIs<DataOutcome.Failure>(export("a,b"))

    assertTrue(downloads.rows.isEmpty())
    assertEquals(listOf(DataOperation.EXPORT_WRITE), reported)
  }
}
