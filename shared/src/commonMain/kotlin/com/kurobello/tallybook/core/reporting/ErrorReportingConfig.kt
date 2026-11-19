package com.kurobello.tallybook.core.reporting

/** Build-time reporting settings; a blank [dsn] or a false [enabled] keeps reporting off. */
data class ErrorReportingConfig(
    val dsn: String,
    val environment: String,
    val enabled: Boolean,
    val release: String,
)
