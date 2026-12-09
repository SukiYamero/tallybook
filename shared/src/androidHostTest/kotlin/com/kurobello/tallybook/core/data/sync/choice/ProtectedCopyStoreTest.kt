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
import kotlin.time.Duration.Companion.seconds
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
        directory.resolve("${sha16("s")}-0a1b2c3d-4e5f-20261304T050607.tallybook.gz").writeText("x")
        directory.resolve("${sha16("s")}-UPPER-20260304T050607.tallybook.gz").writeText("x")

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

  @Test
  fun `deleting for a subject removes exactly the files tagged with its hash, whatever the dataset`() =
      withStore { parent, store ->
        val former = Dataset.Google(checkNotNull(DatasetId.parse("9f8e7d6c-5b4a")), "subject-A")
        val other = Dataset.Google(checkNotNull(DatasetId.parse("0a1b2c3d-4e5f")), "subject-B")
        store.save(OWNER, byteArrayOf(1), AT)
        store.save(former, byteArrayOf(1), AT)
        store.save(OWNER, byteArrayOf(1), AT.plus(1.seconds))
        store.save(other, byteArrayOf(2), AT)
        val kept = parent.resolve("protected-copies").resolve("notes.txt").apply { writeText("x") }
        val otherFile =
            parent.resolve("protected-copies").listFiles().orEmpty().single {
              it.name.startsWith(sha16("subject-B"))
            }

        assertIs<DataOutcome.Success<Unit>>(store.deleteFor("subject-A"))

        val left = parent.resolve("protected-copies").listFiles().orEmpty().map { it.name }.toSet()
        assertEquals(setOf(kept.name, otherFile.name), left)
        assertEquals(listOf<Byte>(2), otherFile.readBytes().toList())
      }

  @Test
  fun `the name regex agrees with the naming for dataset ids with hyphens`() =
      withStore { parent, store ->
        val hyphenated =
            Dataset.Google(
                checkNotNull(DatasetId.parse("3f2a1b0c-aaaa-bbbb-cccc-1234567890ab")),
                "s-1",
            )
        store.save(hyphenated, byteArrayOf(1), AT)

        val parsed =
            ProtectedCopyName.parse(
                parent.resolve("protected-copies").listFiles().orEmpty().single().name
            )

        assertEquals(ProtectedCopy.Owned(sha16("s-1"), hyphenated.id, AT), parsed)
        assertIs<DataOutcome.Success<Unit>>(store.deleteFor("s-1"))
        assertTrue(parent.resolve("protected-copies").listFiles().orEmpty().isEmpty())
      }

  @Test
  fun `hasAny tells whether the subject has a copy and is false without the folder`() =
      withStore { _, store ->
        assertEquals(false, assertIs<DataOutcome.Success<Boolean>>(store.hasAny("subject-A")).data)
        assertIs<DataOutcome.Success<Unit>>(store.deleteFor("subject-A"))

        store.save(OWNER, byteArrayOf(1), AT)

        assertEquals(true, assertIs<DataOutcome.Success<Boolean>>(store.hasAny("subject-A")).data)
        assertEquals(false, assertIs<DataOutcome.Success<Boolean>>(store.hasAny("subject-B")).data)
      }

  @Test
  fun `a pre-tag copy is attributed by dataset id only and is kept otherwise`() =
      withStore { parent, store ->
        val directory = parent.resolve("protected-copies").apply { mkdirs() }
        val named =
            directory.resolve("0a1b2c3d-4e5f-20260304T050607.tallybook.gz").apply { writeText("x") }
        val foreign =
            directory.resolve("9f8e7d6c-5b4a-20260304T050607.tallybook.gz").apply { writeText("x") }

        assertEquals(
            listOf<ProtectedCopy>(
                ProtectedCopy.PreTag(OWNER.id, AT),
                ProtectedCopy.PreTag(checkNotNull(DatasetId.parse("9f8e7d6c-5b4a")), AT),
            ),
            assertIs<DataOutcome.Success<List<ProtectedCopy>>>(store.list()).data.sortedBy {
              (it as ProtectedCopy.PreTag).datasetId
            },
        )
        assertEquals(false, assertIs<DataOutcome.Success<Boolean>>(store.hasAny("subject-A")).data)
        store.deleteFor("subject-A")
        assertTrue(named.exists() && foreign.exists())

        assertEquals(
            true,
            assertIs<DataOutcome.Success<Boolean>>(store.hasAny("subject-A", setOf(OWNER.id))).data,
        )
        store.deleteFor("subject-A", setOf(OWNER.id))

        assertFalse(named.exists())
        assertTrue(foreign.exists())
      }

  @Test
  fun `an unfinished write of the subject's copy goes with it and another account's stays`() =
      withStore { parent, store ->
        val directory = parent.resolve("protected-copies").apply { mkdirs() }
        val mine =
            directory.resolve("${ProtectedCopyName.format(OWNER, AT)}.tmp").apply { writeText("x") }
        val theirs =
            directory
                .resolve("${sha16("subject-B")}-0a1b2c3d-4e5f-20260304T050607.tallybook.gz.tmp")
                .apply { writeText("x") }

        store.deleteFor("subject-A")

        assertFalse(mine.exists())
        assertTrue(theirs.exists())
      }

  @Test
  fun `a copy that cannot be deleted is a failure after the others were deleted`() =
      withStore { parent, store ->
        store.save(OWNER, byteArrayOf(1), AT)
        // A folder with a child cannot be deleted by `File.delete`, on any machine.
        val stuck =
            parent
                .resolve("protected-copies")
                .resolve(ProtectedCopyName.format(OWNER, AT.plus(1.seconds)))
        stuck.mkdirs()
        stuck.resolve("child").writeText("x")

        assertIs<DataOutcome.Failure>(store.deleteFor("subject-A"))

        assertEquals(
            listOf(stuck.name),
            parent.resolve("protected-copies").listFiles().orEmpty().map { it.name },
        )
      }
}
