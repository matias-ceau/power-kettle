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
        val got = analyseRun(scenarioRun(sc), cfg = PYTHON_CONFIG).summary()["reps"]!!.jsonArray.filter { hand(it) == "R" }
        assertEquals(8, want.size)
        assertEquals(want.size, got.size, "R reps")
        for (k in want.indices) Oracle.assertJsonClose(noIndex(want[k]), noIndex(got[k]), "$sc R rep $k")
    }

    /**
     * The left-hand set's paths on both sides of the gap: each rep in the frame of its own piece
     * (forward excursion within PATH_FORWARD_REL_TOL of the truth's, lateral at most
     * PATH_LATERAL_MAX_M). One frame for the whole set fell between the two headings (105° apart):
     * forward 0.31-0.32 m of the truth's 0.51 m and 0.40-0.44 m lateral before the gap, 0.46-0.48 m
     * and 0.19 m after it.
     */
    @Test
    fun batchPathsOnBothSidesOfTheGapMatchTheTruth() {
        val res = analyseRun(scenarioRun(sc))
        val truth = truthReps(sc)
        val left = res.sets[0].reps
        assertEquals(8, left.size)
        for ((k, r) in left.withIndex()) if (k != gapRep) assertRepPathMatchesTruth("$sc L rep $k path", sc, r, truth[k])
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

        val res = analyseRun(scenarioRun(oe), cfg = PYTHON_CONFIG)
        val ended = res.sets.flatMap { it.reps }.count { it.iEnd < restart }
        assertEquals(4, ended)
        val want = Oracle.json(oe, "result.json").jsonObject["reps"]!!.jsonArray
        val got = res.summary()["reps"]!!.jsonArray
        for (k in 0 until ended) Oracle.assertJsonClose(want[k], got[k], "$oe rep $k")
    }

    /**
     * A gap before the calibration window (integrated backwards) whose region is one non-static row
     * long (static[a - 2] true, static[a - 1] false: gapRegions gives lo == restart == a - 1) is
     * still cut at the gap's first row a, the gap rows [a, b) left out of the next piece.
     */
    @Test
    fun aBackwardRegionOfOneRowIsCutAtTheGap() {
        val n = 1000
        val (a, b) = 300 to 500 // 0.5 s at 400 Hz: not bridged
        val gyro = Mat(n, 3).also { for (i in a until b) for (c in 0 until 3) it[i, c] = Double.NaN }
        val imu = ImuData(DoubleArray(n) { it / 400.0 }, Mat(n, 3), gyro, BooleanArray(n) { it !in a until b },
            BooleanArray(n), 400.0, 0L)
        val calib = Calibration(DoubleArray(3), doubleArrayOf(0.0, 0.0, 1.0), doubleArrayOf(-1.0, 0.0, 0.0), DoubleArray(3),
            doubleArrayOf(1.0, 0.0, 0.0, 0.0), 800 until 900, G)
        val static = BooleanArray(n).also { it[a - 2] = true }
        assertEquals(listOf(Triple(a - 1, a - 1, a)), gapRegions(imu, 800, static))
        val cut = gapCuts(imu, calib, static).single()
        assertEquals(Triple(a, a, b), Triple(cut.at, cut.a, cut.b))
    }

    /** Live: a rep's frame rows are clipped to the piece holding its low (as the batch's set frame per piece). */
    @Test
    fun liveFrameRowsStayInTheLowsPiece() {
        val m = StretchMotion(DoubleArray(4), 0, null)
        val f = doubleArrayOf(1.0, 0.0, 0.0)
        val split = listOf(Stretch(0, 100, f, f, m), Stretch(100, 200, f, f, m, afterGap = true), Stretch(250, 300, f, f, m))
        assertEquals(10..99, frameRows(split, 10, 50, 150))
        assertEquals(100..150, frameRows(split, 10, 120, 150))
        assertEquals(10..90, frameRows(split, 10, 50, 90))
        val whole = listOf(Stretch(0, 200, f, f, m), Stretch(250, 300, f, f, m))
        assertEquals(10..260, frameRows(whole, 10, 50, 260)) // a top in a refined rest: not clipped
    }

    /**
     * A piece after a gap whose sign the motion leaves undecided, or that has too few moving
     * samples, falls back on the hint of the rest before the stretch, read under the heading
     * before the gap: its samples are orientation-suspect and its reps flagged "orientation".
     * `swings` with 0.4 s removed late in the last rep: from row 6134 (the piece holds no
     * qualifying θ maximum) the rep over it is flagged; from row 6094 (the piece still holds the
     * final backswing, the sign is decided) it is not; from row 6474 the piece has no moving sample.
     */
    @Test
    fun aPieceOnTheHintAcrossAGapIsOrientationSuspect() {
        fun at(lo: Int): Triple<Stretch, Motion, SessionResult> {
            val run = withGap(scenarioRun("swings"), lo, 160)
            val bell = BellProfile()
            val (calib, imu, _) = calibrateRun(scaleRun(run), bell, CalibrationConfig(), null)
            val m = motionStages(imu, calib, bell, AnalysisConfig())
            return Triple(m.stretches.single { it.afterGap }, m, analyseRun(run))
        }
        val (decided, md, rd) = at(6094)
        assertTrue(decided.motion.signRef != null && !decided.hintAcrossGap)
        assertTrue((decided.s0 until decided.s1).none { md.suspect[it] })
        assertTrue(rd.sets.flatMap { it.reps }.none { "orientation" in it.flags })

        val (undecided, mu, ru) = at(6134)
        assertTrue(undecided.motion.signRef == null && undecided.motion.moving >= MOTION_MIN_SAMPLES && undecided.hintAcrossGap)
        assertTrue((undecided.s0 until undecided.s1).all { mu.suspect[it] })
        val over = ru.sets.flatMap { it.reps }.filter { it.iEnd > undecided.s0 }
        assertEquals(1, over.size)
        assertTrue("orientation" in over[0].flags && "low_conf" in over[0].flags, "flags ${over[0].flags}")

        val (still, ms, _) = at(6474)
        assertTrue(still.motion.moving < MOTION_MIN_SAMPLES && still.hintAcrossGap)
        assertTrue((still.s0 until still.s1).all { ms.suspect[it] })
    }

    @Test
    fun aBridgedGapChangesNothing() {
        val m = runChain("gap_bridged")
        assertTrue(detectAnchorsAndForwards(m.imu, m.q, m.kin, m.calib).second.none { it.afterGap }, "gap_bridged: no split")
        Oracle.assertJsonClose(Oracle.json("gap_bridged", "result.json"), analyseRun(scenarioRun("gap_bridged"), cfg = PYTHON_CONFIG).summary(), "gap_bridged")
    }
}
