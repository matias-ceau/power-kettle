package org.powerkettle.analysis

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MatTest {
    @Test
    fun rowMajorAccess() {
        val m = Mat(2, 3)
        m[1, 2] = 7.0
        m.setRow(0, doubleArrayOf(1.0, 2.0, 3.0))
        assertEquals(7.0, m.data[5])
        assertContentEquals(doubleArrayOf(1.0, 2.0, 3.0), m.row(0))
        assertEquals(3.0, m[0, 2])
    }

    @Test
    fun sliceCopyNan() {
        val m = Mat(3, 2, doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0))
        val s = m.slice(1, 3)
        assertEquals(2, s.rows)
        assertContentEquals(doubleArrayOf(3.0, 4.0, 5.0, 6.0), s.data)
        s[0, 0] = 99.0 // a slice is a copy
        assertEquals(3.0, m[1, 0])
        val c = m.copy()
        c[0, 0] = -1.0
        assertEquals(1.0, m[0, 0])
        val n = Mat.nan(2, 2)
        assertTrue(n.data.all { it.isNaN() })
    }
}
