package com.kurobello.tallybook.core.data.sync.simulation

import com.kurobello.tallybook.core.data.export.AndroidLocalArtifacts
import com.kurobello.tallybook.core.data.export.ExportOwner
import com.kurobello.tallybook.core.data.export.LocalArtifacts
import com.kurobello.tallybook.core.data.export.seedExport
import com.kurobello.tallybook.core.model.DataOutcome
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher

/**
 * The production exports eraser over a folder of the simulated device, so an erasure's oracle can
 * look at real export files of the guest and of each account, and a record of whose exports it was
 * asked to clear.
 */
internal class SimLocalArtifacts(
    private val exportsDirectory: File,
    dispatcher: CoroutineDispatcher,
) : LocalArtifacts {
  private val production = AndroidLocalArtifacts(exportsDirectory, dispatcher)

  /** The owner of every clear, in order. */
  val clearedOwners = mutableListOf<ExportOwner>()

  /** How many times the exports were asked to be cleared. */
  val clears: Int
    get() = clearedOwners.size

  override suspend fun clearExports(owner: ExportOwner): DataOutcome<Unit> {
    clearedOwners += owner
    return production.clearExports(owner)
  }

  /** Leaves an app-private export copy of [owner] on the simulated device. */
  fun writeExport(owner: ExportOwner, csv: String, fileName: String = EXPORT_NAME) {
    seedExport(exportsDirectory, owner, fileName, csv)
  }

  /** Every file under the exports folder, by relative path, with its bytes. */
  fun snapshot(): Map<String, List<Byte>> =
      exportsDirectory
          .walkTopDown()
          .filter { it.isFile }
          .associate { it.relativeTo(exportsDirectory).path to it.readBytes().toList() }

  /** The files of one owner's folder. */
  fun filesOf(owner: ExportOwner): List<String> =
      exportsDirectory.resolve(owner.key).list().orEmpty().sorted()

  private companion object {
    const val EXPORT_NAME = "tallybook-2026-03-04.csv"
  }
}
