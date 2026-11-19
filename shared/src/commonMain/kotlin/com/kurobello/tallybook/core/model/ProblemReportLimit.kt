package com.kurobello.tallybook.core.model

import kotlinx.datetime.LocalDate

const val PROBLEM_REPORTS_PER_DAY = 2

/** Reports handed over on [date], the device's civil day at the moment of sending. */
data class ProblemReportCount(val date: LocalDate, val count: Int)

fun canSendProblemReport(sent: ProblemReportCount?, today: LocalDate): Boolean =
    sent == null || sent.date != today || sent.count < PROBLEM_REPORTS_PER_DAY
