package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext

/**
 * Keeps the copies as files in [directory], which must sit under `noBackupFilesDir` so Auto Backup
 * and device transfer never carry the person's data to another phone.
 */
class AndroidProtectedCopyStore(
    private val directory: File,
    private val dispatcher: CoroutineDispatcher,
) : ProtectedCopyStore {

  override suspend fun save(
      owner: Dataset.Google,
      bytes: ByteArray,
      at: Instant,
  ): DataOutcome<ProtectedCopy.Owned> = io {
    val name = ProtectedCopyName.format(owner, at)
    if (!directory.isDirectory && !directory.mkdirs()) {
      throw IOException("No protected-copies folder")
    }
    // The rename is what makes the copy appear: a crash mid-write leaves an unrecognized `.tmp`.
    val temp = directory.resolve("$name.tmp")
    try {
      FileOutputStream(temp).use {
        it.write(bytes)
        it.fd.sync()
      }
      Files.move(temp.toPath(), directory.resolve(name).toPath(), StandardCopyOption.ATOMIC_MOVE)
    } finally {
      temp.delete()
    }
    checkNotNull(ProtectedCopyName.parse(name)) { "Generated an unparsable copy name" }
  }

  override suspend fun list(): DataOutcome<List<ProtectedCopy>> = io {
    if (!directory.exists()) {
      emptyList()
    } else {
      val files = directory.listFiles() ?: throw IOException("Cannot read the protected copies")
      files.map { ProtectedCopyName.classify(it.name) }
    }
  }

  override suspend fun deleteFor(
      subject: String,
      legacyDatasetIds: Set<DatasetId>,
  ): DataOutcome<Unit> = io {
    // Every file is tried, so one stubborn copy never keeps the others of the account on disk.
    val kept = ownedBy(subject, legacyDatasetIds).count { !it.delete() && it.exists() }
    if (kept > 0) throw IOException("Could not delete $kept protected copies")
  }

  override suspend fun hasAny(
      subject: String,
      legacyDatasetIds: Set<DatasetId>,
  ): DataOutcome<Boolean> = io { ownedBy(subject, legacyDatasetIds).isNotEmpty() }

  private fun ownedBy(subject: String, legacyDatasetIds: Set<DatasetId>): List<File> {
    if (!directory.exists()) return emptyList()
    val tag = ProtectedCopyName.ownerTag(subject)
    val files = directory.listFiles() ?: throw IOException("Cannot read the protected copies")
    return files.filter { ProtectedCopyName.isOwnedBy(it.name, tag, legacyDatasetIds) }
  }

  private suspend fun <T> io(block: () -> T): DataOutcome<T> =
      withContext(dispatcher) {
        try {
          DataOutcome.Success(block())
        } catch (error: IOException) {
          DataOutcome.Failure(DataError.Local(error))
        }
      }
}
