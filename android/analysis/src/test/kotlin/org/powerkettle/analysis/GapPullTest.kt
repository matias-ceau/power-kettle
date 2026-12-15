package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The scenarios with a stretch split at an unbridged gap (Task 16, algorithm 2; the Python oracle
 * keeps one θ plane per stretch). The oracle tests check that exactly these scenarios split.
 */
val SPLIT_AT_GAP: Set<String> = setOf("gap_before_calibration", "gap_open_end", "gap_pull")

/**
 * Of [SPLIT_AT_GAP], the scenarios whose stages and result change with the split, and why. In
 * their [splitRows] the stages are not compared with Python: the anchors there are checked against
 * the simulator's truth ([assertAnchorsMatchTruth]); every row and anchor outside is still
 * compared with Python. Their batch result and live `finish()` are checked against the truth
 * ([RESULT_CHECKED_AGAINST_TRUTH]), their live events up to the gap against Python's and the reps
 * sent after it against the truth ([assertLiveRepsMatchTruth]). `gap_before_calibration` (a gap in
 * a swing's descent, before the calibration window: it loses a pitch rotation, the heading after
 * it is 0.9° off) splits but keeps every stage and the result.
 */
val CHANGED_BY_SPLIT: Map<String, String> = mapOf(
    "gap_pull" to "the fix: the 0.4 s gap mid snatch pull turns the heading by 105°; the stretch's one θ plane " +
        "followed the heading after the gap and lost the reps before it (Python: 5 L reps, 3 of them garbled 'other')",
    "gap_open_end" to "the piece after the gap gets its own axis (1.1° from the piece before it), so the first pass " +
        "already finds the right anchors after the gap and the open region's tilt correction (from the anchored " +
        "segments) takes another path: q differs from the restart on (residual tilt vs the truth 0.34° mean, " +
        "Python 0.37°), apex by at most 2 mm, confidence by at most 0.004; same reps, kinds and flags",
)

/**
 * Rows of each stretch of [stretches] split at an unbridged gap, with the rests on either side
 * (velocity there is integrated towards the stretch's anchors), in a run of [n] rows.
 */
fun splitRows(stretches: List<Stretch>, n: Int): List<IntRange> {
    val out = ArrayList<IntRange>()
    var k = 0
    while (k < stretches.size) {
        var e = k + 1
        while (e < stretches.size && stretches[e].afterGap) e++
        if (e > k + 1) out.add((if (k > 0) stretches[k - 1].s1 else 0) until (if (e < stretches.size) stretches[e].s0 else n))
        k = e
    }
    return out
}

/** True for a row outside every range of [ranges]. */
fun outside(ranges: List<IntRange>): (Int) -> Boolean = { i -> ranges.none { i in it } }

/** The anchors (i0, i1, kind) of [anchors] that lie wholly outside [ranges]. */
fun anchorsOutside(anchors: List<Triple<Int, Int, String>>, ranges: List<IntRange>) =
    anchors.filter { a -> ranges.none { a.first <= it.last && a.second >= it.first } }

/**
 * The lows and tops of [anchors] in [rows] against the truth reps of [sc] with their low there:
 * a top within 20 samples of each rep's top and no other top; a low within 20 samples of each
 * rep's low and end (the next low, or the final backswing before the set-down) and no other low.
 */
fun assertAnchorsMatchTruth(sc: String, anchors: List<Anchor>, rows: IntRange) {
    val truth = truthReps(sc).filter { it.iLow in rows }
    val lows = anchors.filter { it.kind == AnchorKind.LOW && it.i0 in rows }.map { it.i0 }
    val tops = anchors.filter { (it.kind == AnchorKind.TOP_SWING || it.kind == AnchorKind.TOP_LOCKOUT) && it.i0 in rows }.map { it.i0 }
    val wantLows = (truth.map { it.iLow } + truth.map { it.iEnd }).distinct().sorted()
    assertEquals(wantLows.size, lows.size, "$sc lows in $rows: $lows vs truth $wantLows")
    for ((k, w) in wantLows.withIndex()) assertTrue(abs(lows[k] - w) <= 20, "$sc low ${lows[k]} vs truth $w")
    assertEquals(truth.size, tops.size, "$sc tops in $rows: $tops vs truth ${truth.map { it.iTop }}")
    for ((k, r) in truth.withIndex()) assertTrue(abs(tops[k] - r.iTop) <= 20, "$sc top ${tops[k]} vs truth ${r.iTop}")
}

/** The reps live sends for [sc] against its truth: count, kinds and hands (the rep of [GAP_REP]: flagged "gap" only). */
fun assertLiveRepsMatchTruth(sc: String, events: List<LiveEvent>) {
    val truth = truthReps(sc)
    val reps = events.filterIsInstance<RepEvent>()
    val gap = GAP_REP[sc]
    assertEquals(truth.size, reps.size, "$sc live rep count (kinds ${reps.map { it.kind + it.hand }})")
    if (gap != null) assertTrue("gap" in reps[gap].flags, "$sc live rep $gap flags ${reps[gap].flags}")
    for ((k, e) in reps.withIndex()) {
        if (k != gap) assertEquals(truth[k].kind to truth[k].hand, e.kind to e.hand, "$sc live rep $k kind, hand")
    }
}

/**
 * Task 16: an unbridged gap in the middle of a snatch pull (`gap_pull`: 0.4 s removed mid-pull of
 * the fourth left-hand rep) turns the heading (the rotation during the gap is lost). The stretch
 * is split at the gap's restart, each piece with its own motion axis and sign, so the reps before
 * the gap keep their θ plane: batch and live find every truth rep, the one holding the gap
 * reported and flagged "gap"; the right-hand set is unaffected (its reps equal the Python
 * oracle's); `gap_bridged` (0.1 s, bridged: no split) still equals the oracle.
 */
class GapPullTest {
    private val sc = "gap_pull"

    /** Index (in the truth) of the rep whose pull holds the gap: the fourth left-hand snatch. */
    private val gapRep: Int by lazy {
        val run = scenarioRun(sc)
        val truth = truthReps(sc)
        val f0 = run.sampleIndex[0]
        val (lastBefore, firstAfter) = run.gaps.single()
        val k = truth.indexOfFirst { it.iLow < lastBefore - f0 && firstAfter - f0 < it.iTop }
        check(k == GAP_REP[sc] && truth[k].hand == "L") { "gap in rep $k" }
        k
    }

    /** Sets, lows, kinds, hands, flags and power of [result] against the truth. */
    private fun checkAgainstTruth(what: String, result: SessionResult) {
        val truth = truthReps(sc)
        val reps = result.sets.flatMap { it.reps }
        assertEquals(truthSets(sc).size, result.sets.size, "$what set count")
        assertEquals(truth.size, reps.size, "$what rep count (kinds ${reps.map { it.kind + it.hand }})")
        assertTrue("gap" in reps[gapRep].flags, "$what gap rep flags ${reps[gapRep].flags}")
        for ((k, r) in reps.withIndex()) {
            assertTrue(abs(r.iLow - truth[k].iLow) <= 20, "$what rep $k low ${r.iLow} vs truth ${truth[k].iLow}")
            if (k == gapRep) continue
            assertEquals(truth[k].kind to truth[k].hand, r.kind to r.hand, "$what rep $k kind, hand")
            assertTrue("gap" !in r.flags && "put_down" !in r.flags, "$what rep $k flags ${r.flags}")
            assertTrue(abs(r.powerW - truth[k].powerW) <= 0.1 * truth[k].powerW,
                "$what rep $k power ${r.powerW} vs truth ${truth[k].powerW}")
        }
    }

    private fun hand(rep: JsonElement) = rep.jsonObject["hand"]!!.jsonPrimitive.content

    private fun noIndex(x: JsonElement) = JsonObject(x.jsonObject.filterKeys { it != "index" })

    @Test
    fun batchKeepsTheRepsAroundAMidPullGap() {
        val res = analyseRun(scenarioRun(sc))
        checkAgainstTruth("batch", res)
        assertRepsMatchTruth(sc, res)
        // the right-hand set is unaffected: its reps equal the Python oracle's (indices shift)
        val want = Oracle.json(sc, "result.json").jsonObject["reps"]!!.jsonArray.filter { hand(it) == "R" }
        val got = res.summary()["reps"]!!.jsonArray.filter { hand(it) == "R" }
        assertEquals(8, want.size)
        assertEquals(want.size, got.size, "R reps")
        for (k in want.indices) Oracle.assertJsonClose(noIndex(want[k]), noIndex(got[k]), "$sc R rep $k")
    }

    @Test
    fun liveKeepsTheRepsAroundAMidPullGap() {
        val run = scenarioRun(sc)
        val live = liveFor(run)
        assertLiveRepsMatchTruth(sc, feedAll(live, run).events.map { it.second })
        checkAgainstTruth("live finish", live.finish())
    }

    /**
     * `gap_open_end` (a swing's descent, the region open to the end), where the split stretch with
     * the rest before it is the whole run: the anchors all equal Python's, and so do every motion
     * array before the piece after the gap and the reps that end before it.
     */
    @Test
    fun anOpenEndGapChangesOnlyWhatFollowsIt() {
        val oe = "gap_open_end"
        val bell = BellProfile()
        val (calib, imu, _) = calibrateRun(scaleRun(scenarioRun(oe)), bell, CalibrationConfig(), null)
        val m = motionStages(imu, calib, bell, AnalysisConfig())
        val restart = m.stretches.single { it.afterGap }.s0
        val anchors = Oracle.json(oe, "motion/anchors.json").jsonArray.map {
            val a = it.jsonArray
            Triple(a[0].jsonPrimitive.content.toInt(), a[1].jsonPrimitive.content.toInt(), a[2].jsonPrimitive.content)
        }
        assertEquals(anchors, m.anchors.map { Triple(it.i0, it.i1, it.kind.label) }, "$oe anchors")
        val before = { i: Int -> i < restart }
        Oracle.assertMatClose(Oracle.npy(oe, "motion/q.npy"), m.q, "$oe q", quaternion = true, row = before)
        Oracle.assertMatClose(Oracle.npy(oe, "motion/a_com.npy"), m.kin.aCom, "$oe a_com", row = before)
        Oracle.assertMatClose(Oracle.npy(oe, "motion/v.npy"), m.v, "$oe v", row = before)
        Oracle.assertMatClose(Oracle.npy(oe, "motion/pos.npy"), m.pos, "$oe pos", row = before)

        val res = analyseRun(scenarioRun(oe))
        val ended = res.sets.flatMap { it.reps }.count { it.iEnd < restart }
        assertEquals(4, ended)
        val want = Oracle.json(oe, "result.json").jsonObject["reps"]!!.jsonArray
        val got = res.summary()["reps"]!!.jsonArray
        for (k in 0 until ended) Oracle.assertJsonClose(want[k], got[k], "$oe rep $k")
    }

    @Test
    fun aBridgedGapChangesNothing() {
        val m = runChain("gap_bridged")
        assertTrue(detectAnchorsAndForwards(m.imu, m.q, m.kin, m.calib).second.none { it.afterGap }, "gap_bridged: no split")
        Oracle.assertJsonClose(Oracle.json("gap_bridged", "result.json"), analyseRun(scenarioRun("gap_bridged")).summary(), "gap_bridged")
    }
}
