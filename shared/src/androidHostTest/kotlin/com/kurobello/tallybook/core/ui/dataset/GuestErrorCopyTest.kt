package com.kurobello.tallybook.core.ui.dataset

import com.kurobello.tallybook.core.data.dataset.TEST_GOOGLE_DATASET
import com.kurobello.tallybook.core.model.DataError
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import tallybook.shared.generated.resources.Res
import tallybook.shared.generated.resources.dataset_guest_error_body
import tallybook.shared.generated.resources.dataset_store_error_body

class GuestErrorCopyTest {
  private val local = DataError.Local(IllegalStateException())

  @Test
  fun `an unreadable store gets the copy that names the reset`() {
    assertEquals(
        Res.string.dataset_store_error_body.key,
        guestErrorBody(DataError.RetainedStoreUnreadable(local)).key,
    )
  }

  @Test
  fun `every other unreadable account keeps the generic copy`() {
    listOf(local, DataError.RetainedDatasetFileMissing(TEST_GOOGLE_DATASET)).forEach {
      assertEquals(Res.string.dataset_guest_error_body.key, guestErrorBody(it).key)
    }
  }

  @Test
  fun `the store copy of every locale names the Android reset and the blocked copy is gone`() {
    val resources = File("src/commonMain/composeResources")

    listOf("values", "values-en", "values-es-rAR", "values-pt-rBR").forEach { folder ->
      val text = File(resources, "$folder/dataset_strings.xml").readText()
      val body =
          text.substringAfter("name=\"dataset_store_error_body\">").substringBefore("</string>")

      assertTrue(body.contains("Tallybook") && body.contains("→"), folder)
      assertFalse(text.contains("dataset_blocked"), folder)
    }
  }
}
