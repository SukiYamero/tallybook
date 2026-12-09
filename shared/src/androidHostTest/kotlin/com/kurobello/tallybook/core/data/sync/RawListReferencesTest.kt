package com.kurobello.tallybook.core.data.sync

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The raw Drive listing still shows the datasets an erase marker names, so only the code that acts
 * on an erase may read it. Everything else goes through `OwnerDrive.listing()`.
 */
class RawListReferencesTest {

  @Test
  fun `only the owner drive, the erasure and the debug tools read the raw listing`() {
    val rawList = listOf(Regex("""\blist\(it\)"""), Regex("""\.list\("""), Regex("""listingRaw"""))
    val readers =
        File("src")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .map { it.invariantSeparatorsPath.substringAfter("src/") }
            .filterNot { it.substringBefore('/').endsWith("Test") }
            .filter { path -> rawList.any { it.containsMatchIn(File("src/$path").readText()) } }
            .toList()

    val base = "commonMain/kotlin/com/kurobello/tallybook/core/data"
    assertEquals(
        listOf(
            "$base/dataset/GoogleAccountErasure.kt",
            "$base/sync/CycleSupport.kt",
            "$base/sync/DriveErasure.kt",
        ),
        readers.filterNot { it.startsWith("$base/sync/debug/") }.sorted(),
    )
  }
}
