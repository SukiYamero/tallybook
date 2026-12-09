package com.kurobello.tallybook.core.data.sync.choice

import com.kurobello.tallybook.core.model.DataError
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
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
      files.map { ProtectedCopyName.parse(it.name) ?: ProtectedCopy.Unrecognized }
    }
  }

  override suspend fun deleteAll(): DataOutcome<Unit> = io {
    if (directory.exists() && !directory.deleteRecursively()) {
      throw IOException("Could not remove the protected copies")
    }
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
