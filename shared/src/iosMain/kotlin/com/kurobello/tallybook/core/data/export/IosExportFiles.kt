package com.kurobello.tallybook.core.data.export

import okio.FileSystem
import okio.IOException
import okio.Path
import okio.Path.Companion.toPath
import platform.Foundation.NSTemporaryDirectory

private const val EXPORTS_DIRECTORY = "tallybook-exports"
private const val LEGACY_PREFIX = "tallybook-"
private const val LEGACY_SUFFIX = ".csv"

/**
 * The export folder, `tmp/tallybook-exports/<owner key>/<file>`. An export written before the
 * folders existed is a `tallybook-*.csv` directly in `tmp` and was always the guest's, so only a
 * [ExportOwner.Guest] touches it.
 */
internal class IosExportFiles(
    private val temporaryDirectory: Path = NSTemporaryDirectory().trimEnd('/').toPath(),
    private val fileSystem: FileSystem = FileSystem.SYSTEM,
) {
  private val root = temporaryDirectory / EXPORTS_DIRECTORY

  /** Replaces [owner]'s previous export folder with an empty one and returns its path. */
  fun prepare(owner: ExportOwner): Path {
    // Only the newest copy of the person's financial data stays on disk.
    clear(owner)
    return (root / owner.key).also { fileSystem.createDirectories(it) }
  }

  /** Tries every entry of [owner], so one stubborn file never keeps the rest on disk. */
  fun clear(owner: ExportOwner) {
    val entries =
        when (owner) {
          ExportOwner.Guest -> listOf(root / owner.key) + legacyEntries()
          is ExportOwner.Account -> listOf(root / owner.key)
        }
    val kept = entries.count { !delete(it) }
    if (kept > 0) throw IOException("Could not delete $kept export files")
  }

  private fun legacyEntries(): List<Path> {
    val inRoot =
        fileSystem.listOrNull(root).orEmpty().filterNot {
          ExportOwner.isOwnerKey(it.name) && fileSystem.metadataOrNull(it)?.isDirectory == true
        }
    val inTemporary =
        fileSystem.listOrNull(temporaryDirectory).orEmpty().filter {
          it.name.startsWith(LEGACY_PREFIX) && it.name.endsWith(LEGACY_SUFFIX)
        }
    return inRoot + inTemporary
  }

  private fun delete(path: Path): Boolean =
      try {
        fileSystem.deleteRecursively(path, mustExist = false)
        true
      } catch (_: IOException) {
        false
      }
}
