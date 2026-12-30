package com.kurobello.tallybook.core.data.export

import java.io.File

/** Leaves an app-private export copy on disk for an erasure to find. */
internal fun seedExport(root: File, owner: ExportOwner, fileName: String, content: String): File =
    root.resolve(owner.key).apply { mkdirs() }.resolve(fileName).apply { writeText(content) }
