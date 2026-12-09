package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

private val OWNER = Dataset.Google(checkNotNull(DatasetId.parse("0a1b2c3d-4e5f")), "subject-A")
private val AT = Instant.parse("2026-03-04T05:06:07Z")

private fun sha16(subject: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(subject.encodeToByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(16)

private fun withStore(block: suspend (File, AndroidProtectedCopyStore) -> Unit) {
  val parent = Files.createTempDirectory("tallybook-protected").toFile()
  try {
    val directory = parent.resolve(ProtectedCopyName.DIRECTORY)
    runBlocking { block(parent, AndroidProtectedCopyStore(directory, Dispatchers.Unconfined)) }
  } finally {
    parent.deleteRecursively()
  }
}

class ProtectedCopyStoreTest {

  @Test
  fun `a saved copy is named after its owner tag, dataset and UTC time and lists back`() =
      withStore { parent, store ->
        val saved = store.save(OWNER, byteArrayOf(1, 2, 3), AT)

        val expected = ProtectedCopy.Owned(sha16("subject-A"), OWNER.id, AT)
        assertEquals(expected, assertIs<DataOutcome.Success<ProtectedCopy.Owned>>(saved).data)
        val file = parent.resolve("protected-copies").listFiles().orEmpty().single()
        assertEquals("${sha16("subject-A")}-0a1b2c3d-4e5f-20260304T050607.tallybook.gz", file.name)
        assertEquals(listOf<Byte>(1, 2, 3), file.readBytes().toList())
        assertEquals(
            listOf<ProtectedCopy>(expected),
            assertIs<DataOutcome.Success<List<ProtectedCopy>>>(store.list()).data,
        )
      }

  @Test
  fun `the name never carries the subject itself`() = withStore { parent, store ->
    store.save(OWNER, byteArrayOf(1), AT)

    val name = parent.resolve("protected-copies").listFiles().orEmpty().single().name
    assertFalse("subject-A" in name)
    assertEquals(sha16("subject-A"), name.take(16))
  }

  @Test
  fun `two accounts of the same dataset get different tags`() {
    val other = Dataset.Google(OWNER.id, "subject-B")

    assertTrue(ProtectedCopyName.format(OWNER, AT) != ProtectedCopyName.format(other, AT))
  }

  @Test
  fun `a name that does not parse is listed as unrecognized and never deleted by name`() =
      withStore { parent, store ->
        store.save(OWNER, byteArrayOf(1), AT)
        val directory = parent.resolve("protected-copies")
        directory.resolve("notes.txt").writeText("x")
        directory
            .resolve("zzzzzzzzzzzzzzzz-0a1b2c3d-4e5f-20260304T050607.tallybook.gz")
            .writeText("x")
        directory.resolve("${sha16("s")}-0a1b2c3d-4e5f-20261304T050607.tallybook.gz").writeText("x")

        val listed = assertIs<DataOutcome.Success<List<ProtectedCopy>>>(store.list()).data

        assertEquals(1, listed.filterIsInstance<ProtectedCopy.Owned>().size)
        assertEquals(3, listed.count { it == ProtectedCopy.Unrecognized })
      }

  @Test
  fun `parsing round-trips a dataset id with hyphens and rejects an invalid one`() {
    val name = ProtectedCopyName.format(OWNER, AT)

    assertEquals(OWNER.id, ProtectedCopyName.parse(name)?.datasetId)
    assertNull(ProtectedCopyName.parse(name.replace("0a1b2c3d-4e5f", "UPPER")))
    assertNull(ProtectedCopyName.parse("$name.tmp"))
  }

  @Test
  fun `deleteAll removes the copies and nothing outside the folder`() = withStore { parent, store ->
    store.save(OWNER, byteArrayOf(1), AT)
    parent.resolve("tallybook-dataset.db").writeText("database")
    parent.resolve("protected-copies").resolve("stray.bin").writeText("x")

    assertIs<DataOutcome.Success<Unit>>(store.deleteAll())

    assertEquals(
        emptyList(),
        assertIs<DataOutcome.Success<List<ProtectedCopy>>>(store.list()).data,
    )
    assertEquals("database", parent.resolve("tallybook-dataset.db").readText())
  }

  @Test
  fun `a failing write is a failure and leaves no file behind`() = withStore { parent, store ->
    // A file where the folder should be makes the write fail on any machine.
    parent.resolve("protected-copies").writeText("not a folder")

    val saved = store.save(OWNER, byteArrayOf(1), AT)

    assertIs<DataOutcome.Failure>(saved)
    assertEquals(listOf("protected-copies"), parent.listFiles().orEmpty().map { it.name })
  }

  @Test
  fun `listing before any copy is an empty list`() = withStore { _, store ->
    assertEquals(
        emptyList(),
        assertIs<DataOutcome.Success<List<ProtectedCopy>>>(store.list()).data,
    )
  }
}
