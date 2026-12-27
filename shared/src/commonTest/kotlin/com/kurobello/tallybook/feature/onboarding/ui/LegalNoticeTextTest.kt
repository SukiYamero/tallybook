package com.kurobello.tallybook.feature.onboarding.ui

import androidx.compose.ui.text.LinkAnnotation
import kotlin.test.Test
import kotlin.test.assertEquals

class LegalNoticeTextTest {
  private val links =
      listOf(LegalLink("Terms", "https://terms.test"), LegalLink("Privacy", "https://privacy.test"))

  @Test
  fun placeholdersBecomeLinkedLabels() {
    val text = legalNoticeText("Accept the %1\$s and the %2\$s", links)

    assertEquals("Accept the Terms and the Privacy", text.text)
    assertEquals(
        listOf(
            Triple(11, 16, "https://terms.test"),
            Triple(25, 32, "https://privacy.test"),
        ),
        text.urlRanges(),
    )
  }

  @Test
  fun translationsMayReorderThePlaceholders() {
    val text = legalNoticeText("%2\$s, %1\$s", links)

    assertEquals("Privacy, Terms", text.text)
    assertEquals(
        listOf(Triple(0, 7, "https://privacy.test"), Triple(9, 14, "https://terms.test")),
        text.urlRanges(),
    )
  }

  @Test
  fun unknownPlaceholderStaysAsWritten() {
    val text = legalNoticeText("See %3\$s", links)

    assertEquals("See %3\$s", text.text)
    assertEquals(emptyList(), text.urlRanges())
  }

  private fun androidx.compose.ui.text.AnnotatedString.urlRanges() =
      getLinkAnnotations(0, length).map { range ->
        Triple(range.start, range.end, (range.item as LinkAnnotation.Url).url)
      }
}
