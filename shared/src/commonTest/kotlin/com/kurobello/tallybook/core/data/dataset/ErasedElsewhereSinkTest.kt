package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class ErasedElsewhereSinkTest {
  private val owner = Dataset.Google(DatasetId.parse("ds-own")!!, subject = "subject-123")
  private val named = setOf(DatasetId.parse("ds-named")!!)

  @Test
  fun theNoneSinkIgnoresARequest() {
    ErasedElsewhereSink.None.requested(owner, named, "Pixel 8")
  }

  @Test
  fun aSinkReceivesTheOwnerTheNamedIdsAndTheDevice() {
    val received = mutableListOf<ErasedElsewhereEvidence>()
    val sink = ErasedElsewhereSink { o, ids, device ->
      received += ErasedElsewhereEvidence(o, ids, device)
    }

    sink.requested(owner, named, "Pixel 8")

    assertEquals(listOf(ErasedElsewhereEvidence(owner, named, "Pixel 8")), received)
  }

  @Test
  fun theEvidenceToStringOmitsTheIdsTheDeviceAndTheSubject() {
    val text = ErasedElsewhereEvidence(owner, named, "Pixel 8").toString()

    assertFalse("Pixel" in text, text)
    assertFalse("ds-named" in text, text)
    assertFalse("subject-123" in text, text)
    assertFalse("ds-own" in text, text)
  }
}
