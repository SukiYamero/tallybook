package com.kurobello.tallybook.feature.profile.viewmodel

import com.kurobello.tallybook.core.model.PROBLEM_REPORT_MESSAGE_MAX
import com.kurobello.tallybook.core.model.isValidProblemReportEmail

internal enum class ProblemReportAvailability {
  CHECKING,
  OPEN,
  LIMIT_REACHED,
}

internal enum class ProblemReportMessageError {
  BLANK,
  TOO_LONG,
}

internal data class ProblemReportForm(
    val message: String = "",
    val email: String = "",
    val availability: ProblemReportAvailability = ProblemReportAvailability.CHECKING,
    val isSending: Boolean = false,
    val sendFailed: Boolean = false,
    val isMessageEdited: Boolean = false,
    val isEmailTouched: Boolean = false,
) {
  val trimmedMessage: String
    get() = message.trim()

  val messageError: ProblemReportMessageError?
    get() =
        when {
          trimmedMessage.isEmpty() -> ProblemReportMessageError.BLANK
          trimmedMessage.length > PROBLEM_REPORT_MESSAGE_MAX -> ProblemReportMessageError.TOO_LONG
          else -> null
        }

  /** An untouched empty field is not an error yet; Send simply stays disabled. */
  val visibleMessageError: ProblemReportMessageError?
    get() = messageError?.takeIf { it == ProblemReportMessageError.TOO_LONG || isMessageEdited }

  val isEmailValid: Boolean
    get() = isValidProblemReportEmail(email)

  /** A half-typed address is not an error until the person leaves the field or tries to send. */
  val showsEmailError: Boolean
    get() = isEmailTouched && !isEmailValid

  val canSend: Boolean
    get() =
        availability == ProblemReportAvailability.OPEN &&
            !isSending &&
            messageError == null &&
            isEmailValid
}
