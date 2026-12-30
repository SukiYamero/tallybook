package com.kurobello.tallybook.core.data.export

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/** Stands in for MediaStore: it records what the app asked for, not how MediaStore stores it. */
internal class FakeDownloadsProvider : ContentProvider() {

  class Row(val values: ContentValues, val file: File)

  lateinit var directory: File
  var failsToOpen = false
  val rows = linkedMapOf<Long, Row>()
  private var nextId = 0L

  override fun onCreate(): Boolean = true

  override fun insert(uri: Uri, values: ContentValues?): Uri {
    val id = ++nextId
    rows[id] = Row(ContentValues(values), directory.resolve("row-$id"))
    return ContentUris.withAppendedId(uri, id)
  }

  override fun update(
      uri: Uri,
      values: ContentValues?,
      selection: String?,
      selectionArgs: Array<out String>?,
  ): Int {
    val row = rows[ContentUris.parseId(uri)] ?: return 0
    row.values.putAll(values)
    return 1
  }

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
      if (rows.remove(ContentUris.parseId(uri)) == null) 0 else 1

  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    if (failsToOpen) throw FileNotFoundException("The storage is full")
    val row = rows.getValue(ContentUris.parseId(uri))
    return ParcelFileDescriptor.open(row.file, ParcelFileDescriptor.parseMode(mode))
  }

  override fun query(
      uri: Uri,
      projection: Array<out String>?,
      selection: String?,
      selectionArgs: Array<out String>?,
      sortOrder: String?,
  ): Cursor? = null

  override fun getType(uri: Uri): String? = null
}
