package org.powerkettle.analysis

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode

/*
 * Python's number formatting, for messages and reports that must read as the Python analysis
 * writes them. Python formats the exact binary value of a float and rounds half to even; Java's
 * `%.1f` rounds the shortest decimal form half up, so the two differ on values such as 0.25 or
 * 0.125 (and on binary values just below a decimal tie).
 */

/**
 * Python's `format(x, ".<digits>f")`: the exact binary value rounded half to even; "nan", "inf",
 * "-inf", and the sign of a negative value that rounds to zero kept ("-0.0").
 */
fun pyFixed(x: Double, digits: Int): String {
    if (x.isNaN()) return "nan"
    if (x.isInfinite()) return if (x > 0) "inf" else "-inf"
    val s = BigDecimal(x).setScale(digits, RoundingMode.HALF_EVEN).toPlainString()
    val negative = x < 0 || (x == 0.0 && 1.0 / x < 0)
    return if (negative && !s.startsWith("-")) "-$s" else s
}

/**
 * Python's `format(x, "g")` (six significant digits, half to even on the exact binary value, no
 * trailing zeros) in its plain-notation range, 1e-4 <= |x| < 1e6 (beyond it Python writes an
 * exponent, this keeps plain digits); "nan", "inf", "-inf".
 */
fun pyG(x: Double): String {
    if (x.isNaN()) return "nan"
    if (x.isInfinite()) return if (x > 0) "inf" else "-inf"
    return BigDecimal(x).round(MathContext(6, RoundingMode.HALF_EVEN)).stripTrailingZeros().toPlainString()
}

/** Python's `str(float)` for the plain-notation values the messages use (`0.05`, `2.0`). */
internal fun pyStr(x: Double): String = x.toString()
