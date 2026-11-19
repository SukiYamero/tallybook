package com.kurobello.tallybook.core.data.export

import android.app.Application
import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AndroidMovimientoExportSharerTest {

  @Test
  fun `a chooser that cannot open reports export share once`() = runBlocking {
    val reported = mutableListOf<DataOperation>()
    val failures =
        object : DataFailureReporter {
          override fun onWrite(operation: DataOperation) = Unit

          override fun onFailure(operation: DataOperation, cause: Throwable) {
            reported += operation
          }
        }
    // The host test manifest declares no exports FileProvider, so building the URI is rejected.
    val sharer =
        AndroidMovimientoExportSharer(
            RuntimeEnvironment.getApplication() as Application,
            Dispatchers.Unconfined,
            failures,
        )

    val outcome = sharer.share("movimientos.csv", "a,b")

    assertIs<DataError.Unknown>(assertIs<DataOutcome.Failure>(outcome).error)
    assertEquals(listOf(DataOperation.EXPORT_SHARE), reported)
  }
}
