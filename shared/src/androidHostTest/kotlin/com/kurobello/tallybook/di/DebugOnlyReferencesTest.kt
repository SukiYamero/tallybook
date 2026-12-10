package com.kurobello.tallybook.di

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The poison-file tooling must stay reachable only from the debug Sync tools: the raw Drive create
 * is a function production code could otherwise call by accident.
 */
class DebugOnlyReferencesTest {

  @Test
  fun `only debug sync code calls the raw Drive create`() {
    val callers =
        sourcesMentioning("createRaw")
            .map { it.invariantSeparatorsPath.substringAfter("src/") }
            .filterNot { it.startsWith("commonTest") || it.startsWith("androidHostTest") }

    assertEquals(
        listOf(
            "commonMain/kotlin/com/kurobello/tallybook/core/network/google/DriveRawCreate.kt",
            "commonMain/kotlin/com/kurobello/tallybook/di/SyncDebugModule.kt",
        ),
        callers.sorted(),
    )
  }

  @Test
  fun `the poison tooling is named only by debug code`() {
    val allowed = listOf("/core/data/sync/debug/", "/feature/synctools/", "/di/SyncDebugModule.kt")
    val strays =
        listOf("PoisonFiles", "PoisonKind", "LocalReadout").flatMap { name ->
          sourcesMentioning(name)
              .map { "/" + it.invariantSeparatorsPath }
              .filter { path ->
                !path.startsWith("/src/commonTest/") &&
                    !path.startsWith("/src/androidHostTest/") &&
                    allowed.none { it in path }
              }
        }

    assertTrue(strays.isEmpty(), "Outside the debug Sync tools: $strays")
  }

  @Test
  fun `the account store reset, the erasure holds and the whole folder wipe are named only by debug code`() {
    val allowed = listOf("/core/data/sync/debug/", "/feature/synctools/", "/di/SyncDebugModule.kt")
    val strays =
        listOf(
                "DeviceAccountStoreReset",
                "ErasureDelayableCheckpoints",
                "canResetAccountStore",
                "AccountDriveTools",
                "deleteEveryFile",
                "AllFilesWipe",
                "canWipeAll",
            )
            .flatMap { name ->
              sourcesMentioning(name)
                  .map { "/" + it.invariantSeparatorsPath }
                  .filter { path ->
                    !path.startsWith("/src/commonTest/") &&
                        !path.startsWith("/src/androidHostTest/") &&
                        allowed.none { it in path }
                  }
            }

    assertTrue(strays.isEmpty(), "Outside the debug Sync tools: $strays")
  }

  private fun sourcesMentioning(name: String): List<File> =
      File("src")
          .walkTopDown()
          .filter { it.isFile && it.extension == "kt" && name in it.readText() }
          .toList()
}
