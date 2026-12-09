package com.kurobello.tallybook.core.data

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlinx.datetime.LocalDate

class OccurrenceIdsTest {

  private val anchor = LocalDate(2026, 1, 31)
  private val occurrence = LocalDate(2026, 2, 28)

  @Test
  fun theSameInputsGiveTheSameId() {
    assertEquals(
        occurrenceMovimientoId("rec-1", anchor, occurrence),
        occurrenceMovimientoId("rec-1", anchor, occurrence),
    )
  }

  @Test
  fun anyOfTheThreeInputsChangingChangesTheId() {
    val base = occurrenceMovimientoId("rec-1", anchor, occurrence)

    assertNotEquals(base, occurrenceMovimientoId("rec-2", anchor, occurrence))
    assertNotEquals(base, occurrenceMovimientoId("rec-1", LocalDate(2026, 2, 28), occurrence))
    assertNotEquals(base, occurrenceMovimientoId("rec-1", anchor, LocalDate(2026, 3, 31)))
  }

  // Computed independently with SHA-256 of "occ\nrec-1\n2026-01-31\n2026-02-28"; devices on every
  // platform and release must keep producing it.
  @Test
  fun aGoldenValuePinsTheAlgorithm() {
    assertEquals(
        "occ-8038f91312462b3665f69ee39a58c35f",
        occurrenceMovimientoId("rec-1", anchor, occurrence),
    )
  }
}
