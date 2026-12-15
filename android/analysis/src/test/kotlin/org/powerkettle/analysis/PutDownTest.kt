package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Scenarios whose batch result (and the live `finish()`, the batch of the live analyser) changed
 * with algorithm 2 and is therefore checked against `truth.json` instead of the Python oracle
 * (which counts 5, algorithm 1): `put_down`, whose last rep is put down from the top. The stage
 * checks (motion arrays, anchors) and the live events still compare with Python.
 */
val RESULT_CHECKED_AGAINST_TRUTH: Set<String> = setOf("put_down")

/** Rep count, kinds and hands equal to the simulator's truth; power within 10 % of the truth's. */
fun assertRepsMatchTruth(sc: String, result: SessionResult) {
    val truth = truthReps(sc)
    val reps = result.sets.flatMap { it.reps }
    assertEquals(truth.size, reps.size, "$sc rep count")
    assertEquals(truth.map { it.kind }, reps.map { it.kind }, "$sc kinds")
    assertEquals(truth.map { it.hand }, reps.map { it.hand }, "$sc hands")
    for ((k, t) in truth.withIndex()) {
        assertTrue(abs(reps[k].powerW - t.powerW) <= 0.1 * t.powerW, "$sc rep $k power ${reps[k].powerW} vs truth ${t.powerW}")
    }
}

/**
 * Task 15 (algorithm 2): a final rep put down from the top (low -> top -> floor rest, no closing
 * backswing) counts in batch, as it does live. Scenario `put_down`: six snatches, the last one
 * lowered straight to the floor.
 */
class PutDownTest {
    private val sc = "put_down"
    private val truth = truthReps(sc)
    private val batch = analyseRun(scenarioRun(sc))
    private val reps = batch.sets.flatMap { it.reps }

    @Test
    fun batchFindsAllSixSnatches() {
        assertEquals(6, truth.size)
        assertRepsMatchTruth(sc, batch)
        assertEquals("2", batch.algorithmVersion)
    }

    @Test
    fun onlyTheLastRepIsFlaggedPutDownAndEndsAtTheFloorRest() {
        val last = reps.last()
        assertTrue("put_down" in last.flags, "flags ${last.flags}")
        for (r in reps.dropLast(1)) assertFalse("put_down" in r.flags, "flags ${r.flags}")
        // iEnd: the first sample of the floor rest that follows (as the simulator's truth), not a low
        val anchors = runChain(sc).anchors
        val rest = anchors.first { it.kind == AnchorKind.REST && it.i0 > last.iTopEnd }
        assertEquals(rest.i0, last.iEnd)
        assertTrue(abs(last.iEnd - truth.last().iEnd) <= 20, "iEnd ${last.iEnd} vs truth ${truth.last().iEnd}")
        assertTrue(last.iEnd > last.iTopEnd)
        assertTrue(last.workEccJ.isNaN())
        assertTrue(last.cycleS.isNaN())
        assertTrue(last.powerW.isFinite() && last.peakPowerW.isFinite() && last.workConJ.isFinite())
        for (r in reps.dropLast(1)) assertTrue(r.workEccJ.isFinite() && r.cycleS.isFinite())
        assertEquals(1, batch.sets.size)
        assertEquals(6, batch.sets[0].reps.size)
    }

    @Test
    fun liveCountEqualsBatchCount() {
        val run = scenarioRun(sc)
        val live = liveFor(run)
        val liveReps = feedAll(live, run).events.count { it.second is RepEvent }
        assertEquals(reps.size, liveReps)
        assertRepsMatchTruth(sc, live.finish())
    }
}
