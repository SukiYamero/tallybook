package com.kurobello.tallybook.core.model

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.datetime.LocalDate

class ProblemReportLimitTest {
  private val today = LocalDate(2026, 11, 19)

  @Test
  fun firstAndSecondAllowedThirdRefused() {
    assertTrue(canSendProblemReport(null, today))
    assertTrue(canSendProblemReport(ProblemReportCount(today, 1), today))
    assertFalse(canSendProblemReport(ProblemReportCount(today, PROBLEM_REPORTS_PER_DAY), today))
    assertFalse(canSendProblemReport(ProblemReportCount(today, PROBLEM_REPORTS_PER_DAY + 1), today))
  }

  @Test
  fun newDayResetsCount() {
    val yesterday = ProblemReportCount(LocalDate(2026, 11, 18), PROBLEM_REPORTS_PER_DAY)

    assertTrue(canSendProblemReport(yesterday, today))
  }

  @Test
  fun emailShapeAcceptsBlankAndSimpleAddressesOnly() {
    assertTrue(isValidProblemReportEmail(""))
    assertTrue(isValidProblemReportEmail("   "))
    assertTrue(isValidProblemReportEmail(" ana@example.com "))
    assertFalse(isValidProblemReportEmail("ana"))
    assertFalse(isValidProblemReportEmail("ana@example"))
    assertFalse(isValidProblemReportEmail("ana@@example.com"))
    assertFalse(isValidProblemReportEmail("a na@example.com"))
    assertFalse(isValidProblemReportEmail("ana@example."))
  }

  @Test
  fun emailLongerThanTheMaximumIsRefused() {
    val suffix = "@example.com"
    val atLimit = "a".repeat(PROBLEM_REPORT_EMAIL_MAX - suffix.length) + suffix

    assertTrue(isValidProblemReportEmail(atLimit))
    assertTrue(isValidProblemReportEmail(" $atLimit "))
    assertFalse(isValidProblemReportEmail("a$atLimit"))
  }
}
