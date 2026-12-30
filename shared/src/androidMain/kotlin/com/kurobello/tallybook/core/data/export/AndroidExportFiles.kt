package com.kurobello.tallybook.core.data.export

import java.io.File
import java.io.IOException

internal const val EXPORTS_DIRECTORY = "exports"

/**
 * The app-private export copies, `<root>/<owner key>/<file>`. A copy sitting directly under [root]
 * was always the guest's, so only a [ExportOwner.Guest] touches it.
 */
internal class AndroidExportFiles(private val root: File) {

  /** Tries every entry of [owner], so one stubborn file never keeps the rest on disk. */
  fun clear(owner: ExportOwner) {
    if (!root.exists()) return
    val entries =
        when (owner) {
          ExportOwner.Guest -> listOf(root.resolve(owner.key)) + legacyEntries()
          is ExportOwner.Account -> listOf(root.resolve(owner.key))
        }
    deleteAll(entries.filter { it.exists() }).throwIfKept()
  }

  private fun legacyEntries(): List<File> {
    if (!root.exists()) return emptyList()
    val entries = root.listFiles() ?: throw IOException("Cannot read the exports")
    return entries.filterNot { it.isDirectory && ExportOwner.isOwnerKey(it.name) }
  }

  private fun deleteAll(entries: List<File>): Int = entries.count { !it.deleteRecursively() }

  private fun Int.throwIfKept() {
    if (this > 0) throw IOException("Could not delete $this export files")
  }
}
