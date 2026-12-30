package com.kurobello.tallybook.core.data.dataset

import kotlinx.coroutines.flow.emptyFlow

/** For tests that do not look at the "Drive connected" confirmation. */
internal fun unwatchedDriveNotice() = DriveConnectedNotice(emptyFlow(), emptyFlow(), emptyFlow())
