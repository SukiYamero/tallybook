package com.kurobello.tallybook.core.data.export

private const val COMMA = ','

/**
 * The separators a spreadsheet expects, which follow the region of the phone that opens the file.
 */
data class CsvFormat(val fieldSeparator: Char, val decimalSeparator: Char) {
  companion object {
    val COMMA_SEPARATED = CsvFormat(fieldSeparator = COMMA, decimalSeparator = '.')
    val SEMICOLON_SEPARATED = CsvFormat(fieldSeparator = ';', decimalSeparator = COMMA)

    fun forDecimalSeparator(separator: Char): CsvFormat =
        if (separator == COMMA) SEMICOLON_SEPARATED else COMMA_SEPARATED
  }
}
