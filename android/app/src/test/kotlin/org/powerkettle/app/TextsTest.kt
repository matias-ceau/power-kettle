package org.powerkettle.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TextsTest {
    private val clean = SessionSummary("a", 0.0, 60.0, 24_000, 1, 0, 0, 0, 0, closedAfterKill = false, simulated = false, finished = true)

    @Test
    fun everyKindOfLossHasALine() {
        assertEquals(emptyList(), lossLines(clean))
        for (s in listOf(
            clean.copy(gaps = 1, missing = 1),
            clean.copy(runs = 2),
            clean.copy(lostBetweenRuns = 5),
            clean.copy(lostAtEnd = 1),
            clean.copy(lostAtEnd = null, closedAfterKill = true),
            clean.copy(finished = false),
            clean.copy(problem = "x"),
        )) assertEquals(1, lossLines(s).size, "$s")
        assertEquals("2 gaps: 12000 samples (30 s) missing", lossLines(clean.copy(gaps = 2, missing = 12_000)).single())
    }

    @Test
    fun theLinkLineSaysWhereTheSamplesAre() {
        val p = Progress("a", 0.0, false, 0, 1, 0, 0, 0, behind = 40, stopping = false)
        assertEquals("Connected", linkText(RecorderState(Link.CONNECTED, session = p), 0.0))
        assertTrue("catching up" in linkText(RecorderState(Link.CONNECTED, session = p.copy(behind = 30_000)), 0.0))
        val away = RecorderState(Link.RETRY_WAIT, linkLostMs = 0.0, session = p)
        assertTrue("keeps recording" in linkText(away, 60_000.0))
        assertTrue("being lost" in linkText(away, 600_000.0))
        assertTrue("nothing is being saved" in linkText(away.copy(storageProblem = "full"), 0.0))
    }

    /** Its own notification: an update of the quiet one makes no sound. */
    @Test
    fun aStorageProblemIsAnAlertOnlyWhileItLasts() {
        val fine = RecorderState(session = Progress("a", 0.0, false, 0, 0, 0, 0, 0, 0, false))
        assertNull(problemAlert(fine))
        assertNull(problemAlert(RecorderState(message = "x")))
        assertEquals("Free some storage: No space left on device", problemAlert(fine.copy(storageProblem = "No space left on device")))
    }

    @Test
    fun clocks() {
        assertEquals(listOf("0:00", "1:05", "1:01:01"), listOf(-3.0, 65.9, 3661.0).map(::clock))
    }
}
