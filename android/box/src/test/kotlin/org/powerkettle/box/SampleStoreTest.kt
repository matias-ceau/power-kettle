package org.powerkettle.box

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Failing flash sectors, as in `firmware/test/test_store`; the rest is checked by the shared trace. */
class SampleStoreTest {
    private fun push(st: SampleStore, i: Long) = st.push(i, ShortArray(6) { (i + it).toShort() }, 0)

    @Test
    fun aBadSectorCostsOnlyItsOwnRoom() {
        for (ahead in listOf(false, true)) for (bad in 0 until 8) {
            val st = SampleStore(8, 4, 8, 4, 3) { it != bad }
            var lost = 0L
            for (i in 0L until 200) {
                push(st, i)
                if (ahead) st.service()
                lost += st.takeLost()
                if (i < 28) assertEquals(0, lost, "sector $bad, sample $i")
                if (i >= 60) assertTrue(st.backlog() >= 8 + 5 * 4, "sector $bad: backlog ${st.backlog()}")
            }
            assertEquals(200, lost + st.backlog())
            assertEquals(lost, st.oldest()) // only the oldest went
            val out = ShortArray(19 * 6)
            var next = lost
            while (next < 200) {
                val n = st.peek(out, 19)
                assertTrue(n > 0)
                assertEquals(next, st.peekFirst)
                for (k in 0 until n) assertEquals((next + k).toShort(), out[k * 6])
                st.advance(st.peekFirst, n)
                next += n
            }
        }
    }

    @Test
    fun aDeadFlashDoesNotCostWhatIsHeld() {
        var works = true
        val st = SampleStore(8, 4, 8, 4, 3) { works }
        for (i in 0L until 24) push(st, i)
        works = false
        repeat(100) { assertFalse(st.service()) }
        assertEquals(0, st.takeLost())
        assertEquals(24, st.backlog())
    }
}
