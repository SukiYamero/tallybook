package com.kurobello.tallybook.core.ui.feedback

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.flow.Flow

/** Queues each owed "Drive connected" confirmation with the shell's other feedback. */
@Composable
internal fun DriveConnectedFeedback(due: Flow<Unit>, queue: ManagementFeedbackQueue) {
  LaunchedEffect(due, queue) {
    due.collect {
      queue.enqueue(
          ManagementOutcome(
              ManagementSubject.DriveConnection,
              ManagementFeedbackKind.DriveConnected,
          )
      )
    }
  }
}
