package com.kurobello.tallybook.core.data.dataset

import com.kurobello.tallybook.core.data.sync.SyncStateStore
import com.kurobello.tallybook.core.data.sync.choice.AndroidProtectedCopyStore
import com.kurobello.tallybook.core.data.sync.choice.ProtectedCopyName
import com.kurobello.tallybook.core.database.FileDatabaseDriverFactory
import com.kurobello.tallybook.core.database.TallybookDatabase
import com.kurobello.tallybook.core.model.DataOutcome
import com.kurobello.tallybook.core.model.dataset.Dataset
import com.kurobello.tallybook.core.model.dataset.DatasetId
import com.kurobello.tallybook.core.model.sync.AssociationState
import java.io.File
import kotlin.test.assertIs
import kotlin.time.Instant
import kotlinx.coroutines.Dispatchers

/** What an erasure leaves on a phone, written to and read from one folder. */
internal class LocalDataBed(val directory: File) {
  val copiesDirectory = File(directory, ProtectedCopyName.DIRECTORY)
  val protectedCopies = AndroidProtectedCopyStore(copiesDirectory, Dispatchers.Unconfined)

  /**
   * A database, with sidecars unless told, whose `sync_state` names [dataset]'s subject unless
   * told.
   */
  fun writeDatabase(
      dataset: Dataset.Google,
      association: AssociationState? = AssociationState.Ready,
      owner: String = dataset.subject,
      sidecars: Boolean = true,
  ) {
    val driver = FileDatabaseDriverFactory(directory).createDriver(dataset)
    try {
      val database = TallybookDatabase(driver)
      if (association != null) {
        val store = SyncStateStore(database, Dispatchers.Unconfined)
        database.transaction { with(store) { this@transaction.create(owner, association) } }
      }
    } finally {
      driver.close()
    }
    if (sidecars) SIDECARS.forEach { File(directory, "${databaseName(dataset)}$it").writeText("x") }
  }

  fun databaseFile(dataset: Dataset): File = File(directory, databaseName(dataset))

  fun exists(dataset: Dataset): Boolean = databaseFile(dataset).exists()

  suspend fun saveCopy(owner: Dataset.Google, at: Instant = AT): File {
    val saved = protectedCopies.save(owner, byteArrayOf(1, 2, 3), at)
    assertIs<DataOutcome.Success<*>>(saved)
    return copiesDirectory.resolve(ProtectedCopyName.format(owner, at))
  }

  fun copiesOf(subject: String): List<File> =
      copiesDirectory.listFiles().orEmpty().filter {
        it.name.startsWith(ProtectedCopyName.ownerTag(subject))
      }

  /** Name to content of every file of [datasets] and every copy tagged with [subject]. */
  fun snapshot(subject: String, datasets: List<Dataset.Google>): Map<String, List<Byte>> {
    val names = datasets.map(::databaseName)
    val databaseFiles =
        directory.listFiles().orEmpty().filter { file ->
          names.any { file.name == it || file.name.startsWith("$it-") }
        }
    return (databaseFiles + copiesOf(subject)).associate { it.name to it.readBytes().toList() }
  }

  fun idsOnDisk(): List<DatasetId> =
      directory.listFiles().orEmpty().mapNotNull {
        Regex("tallybook-(.+)\\.db")
            .matchEntire(it.name)
            ?.groupValues
            ?.get(1)
            ?.let(DatasetId::parse)
      }

  private fun databaseName(dataset: Dataset) = "tallybook-${dataset.id}.db"

  companion object {
    val AT: Instant = Instant.parse("2026-03-04T05:06:07Z")
    val SIDECARS = listOf("-wal", "-shm", "-journal")
  }
}
