package com.kurobello.tallybook.core.data.export

import java.io.File
import java.io.IOException

/**
 * The export folder, `<root>/<owner key>/<file>`. An export written before the folders existed sits
 * directly under [root] and was always the guest's, so only a [ExportOwner.Guest] touches it.
 */
internal class AndroidExportFiles(private val root: File) {

  /** Replaces [owner]'s previous export with [csv] and returns the new file. */
  fun write(owner: ExportOwner, fileName: String, csv: String): File {
    val directory = root.resolve(owner.key)
    // Only the newest copy of the person's financial data stays on disk.
    if (directory.exists()) deleteAll(listOf(directory)).throwIfKept()
    if (owner == ExportOwner.Guest) deleteAll(legacyEntries()).throwIfKept()
    if (!directory.mkdirs() && !directory.isDirectory) throw IOException("No exports folder")
    return directory.resolve(fileName).apply { writeText(csv, Charsets.UTF_8) }
  }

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
