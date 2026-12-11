package com.kurobello.tallybook.core.model.sync

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class ErasureStepsTest {

  @Test
  fun `the nine steps keep their names and numbers`() {
    assertEquals(
        mapOf(
            "Persisted" to 1,
            "SessionClosed" to 2,
            "GuestCopyErased" to 3,
            "DriveMarker" to 4,
            "FirstDelete" to 5,
            "DriveClean" to 6,
            "LocalFiles" to 7,
            "RecordCleared" to 8,
            "SignedOut" to 9,
        ),
        mapOf(
            "Persisted" to ErasureSteps.Persisted,
            "SessionClosed" to ErasureSteps.SessionClosed,
            "GuestCopyErased" to ErasureSteps.GuestCopyErased,
            "DriveMarker" to ErasureSteps.DriveMarker,
            "FirstDelete" to ErasureSteps.FirstDelete,
            "DriveClean" to ErasureSteps.DriveClean,
            "LocalFiles" to ErasureSteps.LocalFiles,
            "RecordCleared" to ErasureSteps.RecordCleared,
            "SignedOut" to ErasureSteps.SignedOut,
        ),
    )
    assertEquals((1..9).toList(), ErasureSteps.All)
    assertEquals(
        SyncCheckpoint.ErasureStep(ErasureSteps.DriveMarker),
        ErasureSteps.checkpoint(ErasureSteps.DriveMarker),
    )
  }

  /** A numeric literal would drift from the constants the moment a step is added or moved. */
  @Test
  fun `no source file builds an erasure checkpoint from a numeric literal`() {
    val literal = Regex("""ErasureStep\(\s*\d""")
    val offenders =
        File("src")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { literal.containsMatchIn(it.readText()) }
            .map { it.invariantSeparatorsPath }
            .toList()

    assertEquals(emptyList(), offenders)
  }
}
