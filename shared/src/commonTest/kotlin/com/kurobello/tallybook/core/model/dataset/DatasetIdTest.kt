package com.kurobello.tallybook.core.model.dataset

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class DatasetIdTest {

  @Test
  fun parseAcceptsLowercaseDigitsAndHyphens() {
    assertEquals("guest", DatasetId.parse("guest")?.value)
    assertEquals("a1-b2", DatasetId.parse("a1-b2")?.value)
    assertEquals("0".repeat(64), DatasetId.parse("0".repeat(64))?.value)
  }

  @Test
  fun parseRejectsEmptyOversizedAndForeignCharacters() {
    listOf(
            "",
            "a".repeat(65),
            "Upper",
            "with space",
            "under_score",
            "dot.ted",
            "slash/es",
            "back\\slash",
            "accént",
            "trailing\n",
        )
        .forEach { assertNull(DatasetId.parse(it), "Accepted: '$it'") }
  }

  @Test
  fun randomIsValidUniqueAndNeverGuest() {
    val ids = List(50) { DatasetId.random() }

    assertEquals(ids.size, ids.toSet().size)
    ids.forEach {
      assertEquals(it, DatasetId.parse(it.value))
      assertNotEquals(DatasetId.GUEST, it)
    }
  }

  @Test
  fun guestIdIsTheFixedGuestLiteral() {
    assertEquals("guest", DatasetId.GUEST.value)
    assertEquals(Dataset.Guest.id, DatasetId.GUEST)
  }

  @Test
  fun googleDatasetRejectsTheGuestIdAndBlankSubjects() {
    assertFailsWith<IllegalArgumentException> { Dataset.Google(DatasetId.GUEST, "subject") }
    assertFailsWith<IllegalArgumentException> { Dataset.Google(DatasetId.random(), " ") }
    assertFailsWith<IllegalArgumentException> { Dataset.Google(DatasetId.random(), "") }
  }

  @Test
  fun googleDatasetStringKeepsTheIdAndOmitsTheSubject() {
    val dataset = Dataset.Google(DatasetId.parse("0a1b2c3d-4e5f")!!, "secret-subject")

    assertEquals("Google(id=0a1b2c3d-4e5f)", dataset.toString())
  }
}
