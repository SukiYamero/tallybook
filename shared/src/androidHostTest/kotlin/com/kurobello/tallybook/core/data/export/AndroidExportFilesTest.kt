package com.kurobello.tallybook.core.data.export

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val ACCOUNT_A = ExportOwner.Account("subject-a")
private val ACCOUNT_B = ExportOwner.Account("subject-b")

class AndroidExportFilesTest {
  private lateinit var cache: File
  private lateinit var exports: File

  @BeforeTest
  fun setUp() {
    cache = Files.createTempDirectory("export-files").toFile()
    exports = cache.resolve("exports")
  }

  @AfterTest
  fun tearDown() {
    cache.deleteRecursively()
  }

  private fun names(folder: File): List<String> = folder.list().orEmpty().sorted()

  @Test
  fun `the exports of the guest and two accounts coexist in three folders`() {
    val files = AndroidExportFiles(exports)

    files.write(ExportOwner.Guest, "tallybook-2026-03-04.csv", "g")
    files.write(ACCOUNT_A, "tallybook-2026-03-04.csv", "a")
    files.write(ACCOUNT_B, "tallybook-2026-03-04.csv", "b")

    assertEquals(
        listOf("guest", ACCOUNT_A.key, ACCOUNT_B.key).sorted(),
        names(exports),
    )
    assertEquals("g", exports.resolve("guest/tallybook-2026-03-04.csv").readText())
    assertEquals("a", exports.resolve("${ACCOUNT_A.key}/tallybook-2026-03-04.csv").readText())
    assertEquals("b", exports.resolve("${ACCOUNT_B.key}/tallybook-2026-03-04.csv").readText())
  }

  @Test
  fun `each owner keeps only its newest export and the others stay`() {
    val files = AndroidExportFiles(exports)
    files.write(ExportOwner.Guest, "tallybook-2026-03-04.csv", "g1")
    files.write(ACCOUNT_A, "tallybook-2026-03-04.csv", "a1")

    files.write(ACCOUNT_A, "tallybook-2026-03-05.csv", "a2")
    files.write(ExportOwner.Guest, "tallybook-2026-03-06.csv", "g2")

    assertContentEquals(listOf("tallybook-2026-03-05.csv"), names(exports.resolve(ACCOUNT_A.key)))
    assertContentEquals(listOf("tallybook-2026-03-06.csv"), names(exports.resolve("guest")))
  }

  @Test
  fun `a guest write removes the legacy files under the root and an account write keeps them`() {
    val files = AndroidExportFiles(exports)
    val legacy = exports.apply { mkdirs() }.resolve("tallybook-2026-01-01.csv")
    legacy.writeText("legacy")

    files.write(ACCOUNT_A, "tallybook-2026-03-04.csv", "a")
    assertTrue(legacy.exists())

    files.write(ExportOwner.Guest, "tallybook-2026-03-04.csv", "g")
    assertFalse(legacy.exists())
    assertEquals("a", exports.resolve("${ACCOUNT_A.key}/tallybook-2026-03-04.csv").readText())
  }

  @Test
  fun `no subject appears in a path`() {
    val file = AndroidExportFiles(exports).write(ACCOUNT_A, "tallybook-2026-03-04.csv", "a")

    assertFalse(file.path.contains("subject-a"))
    assertEquals(ACCOUNT_A.key, file.parentFile?.name)
  }

  @Test
  fun `the file provider path covers the exports folder and its owner subfolders`() {
    val paths = File("../androidApp/src/main/res/xml/exports_paths.xml").readText()

    assertTrue(Regex("""<cache-path[^>]*path="exports/"""").containsMatchIn(paths), paths)
  }

  @Test
  fun `a root that is a file fails the write instead of hiding it`() {
    exports.writeText("not a folder")

    assertFailsWith<IOException> {
      AndroidExportFiles(exports).write(ExportOwner.Guest, "tallybook-2026-03-04.csv", "g")
    }
  }
}
