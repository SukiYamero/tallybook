package com.kurobello.tallybook.core.data.export

import com.kurobello.tallybook.core.data.DataFailureReporter
import com.kurobello.tallybook.core.model.DataOperation
import com.kurobello.tallybook.core.model.DataOutcome
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeFalse

private val ACCOUNT_A = ExportOwner.Account("subject-a")
private val ACCOUNT_B = ExportOwner.Account("subject-b")

class AndroidLocalArtifactsTest {
  private lateinit var cache: File
  private lateinit var exports: File
  private val failures = mutableListOf<DataOperation>()

  private val reporter =
      object : DataFailureReporter {
        override fun onWrite(operation: DataOperation) = Unit

        override fun onFailure(operation: DataOperation, cause: Throwable) {
          failures += operation
        }
      }

  @BeforeTest
  fun setUp() {
    cache = Files.createTempDirectory("exports").toFile()
    exports = cache.resolve("exports")
  }

  @AfterTest
  fun tearDown() {
    cache.walkTopDown().forEach { it.setWritable(true) }
    cache.deleteRecursively()
  }

  private fun artifacts(root: File = exports) =
      AndroidLocalArtifacts(root, Dispatchers.Unconfined, reporter)

  private fun write(owner: ExportOwner, name: String, content: String): File =
      AndroidExportFiles(exports).write(owner, name, content)

  private fun legacyFile(name: String = "tallybook-2026-03-04.csv"): File =
      exports.apply { mkdirs() }.resolve(name).apply { writeText("legacy") }

  @Test
  fun `clearing an account leaves the guest and another account byte identical`() = runBlocking {
    val guest = write(ExportOwner.Guest, "tallybook-guest.csv", "guest,rows")
    val b = write(ACCOUNT_B, "tallybook-b.csv", "b,rows")
    val a = write(ACCOUNT_A, "tallybook-a.csv", "a,rows")

    assertIs<DataOutcome.Success<Unit>>(artifacts().clearExports(ACCOUNT_A))

    assertFalse(a.exists())
    assertFalse(exports.resolve(ACCOUNT_A.key).exists())
    assertEquals("guest,rows", guest.readText())
    assertEquals("b,rows", b.readText())
    assertTrue(failures.isEmpty())
  }

  @Test
  fun `clearing the guest removes its folder and legacy entries and leaves every account`() =
      runBlocking {
        val guest = write(ExportOwner.Guest, "tallybook-guest.csv", "guest,rows")
        val legacy = legacyFile()
        val legacyFolder =
            exports.resolve("nested").apply { mkdirs() }.resolve("old.csv").apply { writeText("c") }
        val a = write(ACCOUNT_A, "tallybook-a.csv", "a,rows")
        val b = write(ACCOUNT_B, "tallybook-b.csv", "b,rows")

        assertIs<DataOutcome.Success<Unit>>(artifacts().clearExports(ExportOwner.Guest))

        assertFalse(guest.exists())
        assertFalse(legacy.exists())
        assertFalse(exports.resolve("nested").exists())
        assertEquals("a,rows", a.readText())
        assertEquals("b,rows", b.readText())
      }

  @Test
  fun `a legacy file that happens to be named like an owner folder is not an owner folder`() =
      runBlocking {
        val lookalike =
            exports.apply { mkdirs() }.resolve("0123456789abcdef").apply { writeText("x") }

        assertIs<DataOutcome.Success<Unit>>(artifacts().clearExports(ExportOwner.Guest))

        assertFalse(lookalike.exists())
      }

  @Test
  fun `clearing an account never touches a legacy file`() = runBlocking {
    val legacy = legacyFile()
    write(ACCOUNT_A, "tallybook-a.csv", "a")

    assertIs<DataOutcome.Success<Unit>>(artifacts().clearExports(ACCOUNT_A))

    assertEquals("legacy", legacy.readText())
  }

  @Test
  fun `a missing exports folder is a success for every owner`() = runBlocking {
    assertIs<DataOutcome.Success<Unit>>(artifacts().clearExports(ExportOwner.Guest))
    assertIs<DataOutcome.Success<Unit>>(artifacts().clearExports(ACCOUNT_A))
    assertFalse(exports.exists())
  }

  @Test
  fun `an account without a folder is a success and keeps the others`() = runBlocking {
    val guest = write(ExportOwner.Guest, "tallybook-guest.csv", "guest,rows")

    assertIs<DataOutcome.Success<Unit>>(artifacts().clearExports(ACCOUNT_A))

    assertEquals("guest,rows", guest.readText())
  }

  @Test
  fun `a folder that cannot be read is a reported failure`() = runBlocking {
    val notAFolder = exports.apply { writeText("x") }

    assertIs<DataOutcome.Failure>(artifacts(notAFolder).clearExports(ExportOwner.Guest))

    assertEquals(listOf(DataOperation.EXPORT_CLEAR), failures)
  }

  @Test
  fun `one undeletable entry is reported and does not keep the rest`() = runBlocking {
    val guest = write(ExportOwner.Guest, "tallybook-guest.csv", "guest,rows")
    val legacy = legacyFile()
    val stubborn = exports.resolve("locked").apply { mkdirs() }
    stubborn.resolve("kept.csv").writeText("kept")
    stubborn.setWritable(false)
    assumeFalse("the owner of the file can delete in a read-only folder", stubborn.canWrite())

    assertIs<DataOutcome.Failure>(artifacts().clearExports(ExportOwner.Guest))

    assertFalse(guest.exists())
    assertFalse(legacy.exists())
    assertTrue(stubborn.resolve("kept.csv").exists())
    assertEquals(listOf(DataOperation.EXPORT_CLEAR), failures)
  }
}
