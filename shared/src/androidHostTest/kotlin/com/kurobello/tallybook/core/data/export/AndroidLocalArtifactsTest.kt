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

class AndroidLocalArtifactsTest {
  private lateinit var cache: File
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
  }

  @AfterTest
  fun tearDown() {
    cache.deleteRecursively()
  }

  private fun artifacts(exports: File) =
      AndroidLocalArtifacts(exports, Dispatchers.Unconfined, reporter)

  @Test
  fun `clearing deletes every file under the exports folder and keeps the folder`() = runBlocking {
    val exports = cache.resolve("exports").apply { mkdirs() }
    exports.resolve("tallybook-2026-03-04.csv").writeText("a,b")
    exports.resolve("nested").apply { mkdirs() }.resolve("old.csv").writeText("c")
    val sibling = cache.resolve("other.txt").apply { writeText("keep") }

    assertIs<DataOutcome.Success<Unit>>(artifacts(exports).clearExports())

    assertTrue(exports.listFiles().orEmpty().isEmpty())
    assertTrue(sibling.exists())
    assertTrue(failures.isEmpty())
  }

  @Test
  fun `a missing exports folder is a success`() = runBlocking {
    assertIs<DataOutcome.Success<Unit>>(artifacts(cache.resolve("exports")).clearExports())
    assertFalse(cache.resolve("exports").exists())
  }

  @Test
  fun `a folder that cannot be read is a reported failure`() = runBlocking {
    val notAFolder = cache.resolve("exports").apply { writeText("x") }

    assertIs<DataOutcome.Failure>(artifacts(notAFolder).clearExports())

    assertEquals(listOf(DataOperation.EXPORT_CLEAR), failures)
  }
}
