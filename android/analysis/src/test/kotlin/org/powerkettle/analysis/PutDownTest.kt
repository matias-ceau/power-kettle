package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * Scenarios whose batch result (and the live `finish()`, the batch of the live analyser) changed
 * with algorithm 2 or 3 and is therefore checked against `truth.json` instead of the Python oracle:
 * `put_down` and `put_down_swing`, whose last rep is put down from the top (the oracle, algorithm
 * 1, does not count it; their stage checks and live events still compare with Python), and the
 * scenarios of [CHANGED_BY_SPLIT] (a stretch split at an unbridged gap, algorithm 3).
 */
val RESULT_CHECKED_AGAINST_TRUTH: Set<String> = setOf("put_down", "put_down_swing") + CHANGED_BY_SPLIT.keys

/**
 * Scenario -> truth index of the rep whose pull holds an unbridged gap (`gap_pull`, Task 16): it
 * must be reported and flagged "gap"; its kind, hand and power are not compared (the data of its
 * pull is missing).
 */
val GAP_REP: Map<String, Int> = mapOf("gap_pull" to 3)

/**
 * Rep count, kinds and hands equal to the simulator's truth; power within 10 % of the truth's
 * (the rep of [GAP_REP]: reported and flagged "gap" only).
 */
fun assertRepsMatchTruth(sc: String, result: SessionResult) {
    val truth = truthReps(sc)
    val reps = result.sets.flatMap { it.reps }
    val gap = GAP_REP[sc]
    assertEquals(truth.size, reps.size, "$sc rep count")
    if (gap != null) assertTrue("gap" in reps[gap].flags, "$sc rep $gap flags ${reps[gap].flags}")
    val compared = truth.indices.filter { it != gap }
    assertEquals(compared.map { truth[it].kind }, compared.map { reps[it].kind }, "$sc kinds")
    assertEquals(compared.map { truth[it].hand }, compared.map { reps[it].hand }, "$sc hands")
    for (k in compared) {
        val t = truth[k]
        assertTrue(abs(reps[k].powerW - t.powerW) <= 0.1 * t.powerW, "$sc rep $k power ${reps[k].powerW} vs truth ${t.powerW}")
    }
}

/**
 * Task 15 (algorithm 2): a final rep put down from the top (low -> top -> floor rest, no closing
 * backswing) counts in batch, as it does live. Scenarios `put_down` (six snatches, the last one
 * lowered straight to the floor from its lockout) and `put_down_swing` (eight swings, likewise).
 */
class PutDownTest {
    private fun check(sc: String, n: Int, kind: String) {
        val truth = truthReps(sc)
        val batch = analyseRun(scenarioRun(sc))
        val reps = batch.sets.flatMap { it.reps }
        assertEquals(n, truth.size)
        assertRepsMatchTruth(sc, batch)
        assertEquals(ALGORITHM_VERSION, batch.algorithmVersion)
        assertEquals(1, batch.sets.size)

        val last = reps.last()
        assertEquals(kind, last.kind)
        assertTrue("put_down" in last.flags, "$sc flags ${last.flags}")
        for (r in reps.dropLast(1)) assertFalse("put_down" in r.flags, "$sc flags ${r.flags}")
        // iEnd: the first sample of the floor rest that follows (as the simulator's truth), not a low
        val rest = runChain(sc).anchors.first { it.kind == AnchorKind.REST && it.i0 > last.iTopEnd }
        assertEquals(rest.i0, last.iEnd)
        assertTrue(abs(last.iEnd - truth.last().iEnd) <= 20, "$sc iEnd ${last.iEnd} vs truth ${truth.last().iEnd}")
        assertTrue(last.workEccJ.isNaN() && last.cycleS.isNaN())
        assertTrue(last.powerW.isFinite() && last.peakPowerW.isFinite() && last.workConJ.isFinite())
        for (r in reps.dropLast(1)) assertTrue(r.workEccJ.isFinite() && r.cycleS.isFinite())

        // no side effect on the other reps: they equal the Python oracle's (algorithm 1) exactly
        val want = Oracle.json(sc, "result.json").jsonObject["reps"]!!.jsonArray
        val got = batch.summary()["reps"]!!.jsonArray
        assertEquals(n - 1, want.size)
        for (k in 0 until n - 1) Oracle.assertJsonClose(want[k], got[k], "$sc rep $k")

        // live counts the same reps, and its finish() is the batch
        val run = scenarioRun(sc)
        val live = liveFor(run)
        assertEquals(reps.size, feedAll(live, run).events.count { it.second is RepEvent }, "$sc live count")
        assertRepsMatchTruth(sc, live.finish())
    }

    @Test
    fun lockoutPutDown() = check("put_down", 6, "snatch")

    @Test
    fun swingPutDown() = check("put_down_swing", 8, "swing")
}
