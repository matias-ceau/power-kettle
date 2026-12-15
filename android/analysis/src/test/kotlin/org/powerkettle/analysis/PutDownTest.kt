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
 * with algorithm 2 and is therefore checked against `truth.json` instead of the Python oracle
 * (which counts 5, algorithm 1): `put_down` and `put_down_swing`, whose last rep is put down from the top. The stage
 * checks (motion arrays, anchors) and the live events still compare with Python.
 */
val RESULT_CHECKED_AGAINST_TRUTH: Set<String> = setOf("put_down", "put_down_swing")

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
 * Scenarios whose batch result gains exactly one spurious put-down rep ("other", the last of its
 * set) next to the Python oracle's reps, pending Task 16: gap_pull: M3 heading bug -> its anchors
 * are garbled after the unbridged gap, and the low before the floor rest is followed by garbled
 * "top" motion that the shared top rule (`confirmTop`) confirms. The oracle's reps are otherwise
 * equal (compared without `index`, which shifts); sets and metrics are not compared.
 */
val KNOWN_EXTRA_PUT_DOWN_REP: Set<String> = setOf("gap_pull")

/** Checks [got] against the oracle's [expected] result up to the one extra put-down rep; returns that rep's index. */
fun assertOnlyExtraPutDownRep(sc: String, expected: kotlinx.serialization.json.JsonElement, got: SessionResult): Int {
    val reps = got.sets.flatMap { it.reps }
    val extra = reps.indices.filter { "put_down" in reps[it].flags }
    assertEquals(1, extra.size, "$sc: one put-down rep")
    val e = extra[0]
    assertEquals("other", reps[e].kind, "$sc extra rep kind")
    assertTrue(got.sets.any { it.reps.last() === reps[e] }, "$sc: the extra rep ends its set")
    val want = expected.jsonObject["reps"]!!.jsonArray
    val have = got.summary()["reps"]!!.jsonArray
    assertEquals(want.size + 1, have.size, "$sc rep count")
    var k = 0
    for ((i, r) in have.withIndex()) {
        if (i == e) continue
        fun noIndex(x: kotlinx.serialization.json.JsonElement) =
            kotlinx.serialization.json.JsonObject(x.jsonObject.filterKeys { it != "index" })
        Oracle.assertJsonClose(noIndex(want[k]), noIndex(r), "$sc rep $i")
        k++
    }
    return e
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
        assertEquals("2", batch.algorithmVersion)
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
