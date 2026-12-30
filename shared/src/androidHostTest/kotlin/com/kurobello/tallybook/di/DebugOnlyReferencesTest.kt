package com.kurobello.tallybook.di

import com.kurobello.tallybook.devtools.TallybookDevelopmentTools
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Release shrinking drops the development tools only while nothing else names them, and the raw
 * Drive create of the poison tooling is a function production code could otherwise call by
 * accident.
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

  @Test
  fun `shared production code names the development tools only in their implementation object`() {
    val allowed =
        listOf(
            "/core/ui/catalog/",
            "/core/data/sync/debug/",
            "/feature/synctools/",
            "/di/SyncDebugModule.kt",
            "/devtools/$implementationName.kt",
        )
    val production =
        File("src")
            .listFiles()
            .orEmpty()
            .filter { it.name.endsWith("Main") }
            .flatMap(::kotlinSources)

    val strays =
        production
            .map { it.invariantSeparatorsPath to it.readText() }
            .filter { (path, source) ->
              val names =
                  if (
                      path.endsWith("iosMain/kotlin/com/kurobello/tallybook/MainViewController.kt")
                  ) {
                    developmentToolNames
                  } else {
                    developmentToolNames + implementationName
                  }
              allowed.none { it in path } && names.any { it in source }
            }
            .map { (path, _) -> path }

    assertTrue(production.isNotEmpty())
    assertTrue(strays.isEmpty(), "These keep the development tools reachable: $strays")
  }

  @Test
  fun `the Android release sources never name the development tools`() {
    val sourceSets = listOf(File("../androidApp/src/main"), File("../androidApp/src/release"))
    sourceSets.forEach { assertTrue(kotlinSources(it).isNotEmpty(), "No sources in $it") }

    val names = developmentToolNames + implementationName
    val strays =
        sourceSets.flatMap(::kotlinSources).filter { file ->
          val source = file.readText()
          names.any { it in source }
        }

    assertTrue(strays.isEmpty(), "These keep the development tools reachable: $strays")
  }

  private val implementationName = checkNotNull(TallybookDevelopmentTools::class.simpleName)

  private val developmentToolNames =
      listOf("core.ui.catalog", "feature.synctools", "core.data.sync.debug", "syncDebugModule")

  private fun sourcesMentioning(name: String): List<File> =
      kotlinSources(File("src")).filter { name in it.readText() }

  private fun kotlinSources(root: File): List<File> =
      root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
}
