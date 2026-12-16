package org.powerkettle.analysis

import kotlin.test.Test
import kotlin.test.assertEquals

class PyFormatTest {
    /** Python's `format(x, ".<d>f")`: the exact binary value, half to even (Java's `%.1f` says 0.3 and 0.4). */
    @Test
    fun fixedRoundsTheExactValueHalfToEven() {
        assertEquals("0.2", pyFixed(0.25, 1)) // an exact tie: to even
        assertEquals("0.3", pyFixed(0.35, 1)) // 0.34999999999999997...
        assertEquals("2", pyFixed(2.5, 0))
        assertEquals("-0.0", pyFixed(-0.04, 1))
        assertEquals("1.50", pyFixed(1.5, 2))
        assertEquals("nan", pyFixed(Double.NaN, 1))
        assertEquals("inf", pyFixed(Double.POSITIVE_INFINITY, 1))
        assertEquals("-inf", pyFixed(Double.NEGATIVE_INFINITY, 1))
    }

    /** Python's `format(x, "g")` in the plain-notation range. */
    @Test
    fun gKeepsSixSignificantDigits() {
        assertEquals("32", pyG(32.0))
        assertEquals("12.5", pyG(12.5))
        assertEquals("0.1", pyG(0.1))
        assertEquals("1000.12", pyG(1000.125)) // an exact tie: to even
        assertEquals("nan", pyG(Double.NaN))
        assertEquals("-inf", pyG(Double.NEGATIVE_INFINITY))
    }
}
