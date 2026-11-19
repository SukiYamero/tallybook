package com.kurobello.tallybook.core.model

const val PROBLEM_REPORT_MESSAGE_MAX = 1_000

private val EMAIL_SHAPE = Regex("[^@\\s]+@[^@\\s]+\\.[^@\\s]+")

/** A blank email is allowed because replying is optional. */
fun isValidProblemReportEmail(email: String): Boolean {
  val trimmed = email.trim()
  return trimmed.isEmpty() || EMAIL_SHAPE.matches(trimmed)
}
