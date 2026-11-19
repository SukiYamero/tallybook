package com.kurobello.tallybook.core.reporting

import com.kurobello.tallybook.core.model.DataOperation

data class ReportedFailure(val operation: DataOperation, val cause: Throwable)
