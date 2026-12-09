package com.kurobello.tallybook.core.data.sync

/**
 * The body of `SyncRemote.createEraseMarker` in a fake that does not model markers: a test that
 * reaches it needs a fake with real marker behavior, and fails loudly instead of passing on a
 * default answer.
 */
internal fun unsupportedMarkerCreate(): Nothing =
    error("This fake does not model erase markers; use one with real marker behavior")
