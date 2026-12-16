package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Port of `tests/test_reps.py`. The simulator sessions run on oracle scenarios `reps_main` and
 * `empty_set` (the fixtures hold the simulator's truth); the rest is hand-built input.
 */
class RepsTest {
    private val fs = 400.0
    private fun a(i0: Int, i1: Int, k: AnchorKind) = Anchor(i0, i1, k)
    private fun seg(vararg i: Int) = RepSegment(i[0], i[1], i[2], i[3])

    private fun approx(want: Double, got: Double, rel: Double = 1e-6, what: String = "") =
        assertTrue(abs(want - got) <= 1e-9 + rel * abs(want), "$what: want $want, got $got")

    private fun sets(c: Chain, cfg: ClassifierConfig = ClassifierConfig()): List<SetResult> =
        buildSets(c.anchors, c.imu, c.q, c.calib, c.v, c.pos, c.p, cfg)

    // ------------------------------------------------------------------ segmentation
    private val anchors = listOf(
        a(0, 99, AnchorKind.REST), a(120, 120, AnchorKind.LOW), a(200, 239, AnchorKind.TOP_LOCKOUT),
        a(300, 300, AnchorKind.LOW), a(380, 380, AnchorKind.TOP_SWING), a(450, 450, AnchorKind.LOW),
        a(500, 899, AnchorKind.REST), a(950, 950, AnchorKind.LOW), a(1000, 1000, AnchorKind.TOP_SWING),
        a(1050, 1050, AnchorKind.LOW), a(1100, 1499, AnchorKind.REST),
    )

    private fun segs(l: List<RepSegment>) = l.map { listOf(it.iLow, it.iTop, it.iTopEnd, it.iEnd) }

    @Test
    fun segmentRepsCases() {
        val want = listOf(listOf(120, 200, 239, 300), listOf(300, 380, 380, 450), listOf(950, 1000, 1000, 1050))
        assertEquals(want, segs(segmentReps(anchors, 1500)))
        assertEquals(want[0], segs(segmentReps(anchors.reversed(), 1500))[0]) // sorted
        assertEquals(want.take(2), segs(segmentReps(anchors, 1050))) // next low past the end
        assertEquals(emptyList(), segmentReps(emptyList(), 10))
    }

    @Test
    fun finalTopPutDownFromTheTopIsAPutDownRep() {
        val an = listOf(
            a(0, 99, AnchorKind.REST), a(120, 120, AnchorKind.LOW), a(200, 200, AnchorKind.TOP_SWING),
            a(280, 280, AnchorKind.LOW), a(360, 399, AnchorKind.TOP_LOCKOUT), a(500, 899, AnchorKind.REST),
        )
        // low -> top -> floor rest: the rep ends at the rest's first sample, flagged as put down
        val got = segmentReps(an, 1000)
        assertEquals(listOf(listOf(120, 200, 200, 280), listOf(280, 360, 399, 500)), segs(got))
        assertEquals(listOf(false, true), got.map { it.putDown })
        assertEquals(listOf(listOf(120, 200, 200, 280)), segs(segmentReps(an, 500))) // the rest lies past the end
        assertEquals(listOf(100 to 499), segmentSets(an))
    }

    @Test
    fun segmentSetsCases() {
        assertEquals(listOf(100 to 499, 900 to 1099), segmentSets(anchors))
        // no rest before / after: the first / last anchor of the run bounds the set
        assertEquals(listOf(120 to 450), segmentSets(anchors.subList(1, 6)))
        assertEquals(emptyList(), segmentSets(listOf(a(0, 99, AnchorKind.REST), a(150, 299, AnchorKind.REST))))
        assertEquals(emptyList(), segmentSets(emptyList()))
    }

    // ------------------------------------------------------------------ moving average
    private fun assertAvg(want: DoubleArray, got: DoubleArray) {
        assertEquals(want.size, got.size)
        for (i in want.indices) {
            if (want[i].isNaN()) assertTrue(got[i].isNaN(), "[$i] want NaN, got ${got[i]}") else approx(want[i], got[i], what = "[$i]")
        }
    }

    @Test
    fun movingAverageCentredTruncatedAndNanLocal() {
        val x = DoubleArray(8) { it.toDouble() }
        assertAvg(x, movingAverage(x, 1))
        // k = 4: window [i - 2, i + 2), truncated at the ends
        assertAvg(doubleArrayOf(0.5, 1.0, 1.5, 2.5, 3.5, 4.5, 5.5, 6.0), movingAverage(x, 4))
        x[2] = Double.NaN // averages of the finite samples only
        assertAvg(doubleArrayOf(0.5, 0.5, 4.0 / 3, 8.0 / 3, 4.0, 4.5, 5.5, 6.0), movingAverage(x, 4))
        // k = 2: window [i - 1, i + 1); windows 2 and 3 hold no finite sample
        val nan = Double.NaN
        assertAvg(doubleArrayOf(1.0, 1.0, nan, nan, 2.0), movingAverage(doubleArrayOf(1.0, nan, nan, nan, 2.0), 2))
        assertEquals(0, movingAverage(DoubleArray(0), 3).size)
    }

    // ------------------------------------------------------------------ rep_metrics
    private class MIn(
        val seg: RepSegment, val t: DoubleArray, val v: Mat, val pos: Mat, val p: DoubleArray,
        val valid: BooleanArray, val saturated: BooleanArray,
    ) {
        fun metrics(suspect: BooleanArray? = null) = repMetrics(seg, t, v, pos, p, valid, saturated, suspect)
    }

    private fun syntheticMetricsInput(): MIn {
        val n = 1000
        val t = DoubleArray(n) { it / fs }
        val v = Mat(n, 3)
        for (k in 100..300) {
            val s = sin(PI * (k - 100) / 200)
            v[k, 2] = 3.0 * s // peak 3 m/s at sample 200
            v[k, 0] = 4.0 * s // |v| peak 5 m/s
        }
        val pos = Mat(n, 3)
        for (k in 100..600) {
            pos[k, 2] = when {
                k <= 300 -> 1.5 * (k - 100) / 200.0
                k <= 340 -> 1.5
                else -> 1.5 * (1.0 - (k - 341) / 259.0)
            }
        }
        val p = DoubleArray(n)
        for (k in 100..300) p[k] = 1000.0
        p[200] = 6000.0 // one-sample spike: 25 ms (10 samples) average -> +500 W
        for (k in 341..599) p[k] = -500.0
        return MIn(seg(100, 300, 340, 600), t, v, pos, p, BooleanArray(n) { true }, BooleanArray(n))
    }

    @Test
    fun repMetricsValues() {
        val m = syntheticMetricsInput().metrics()
        val work = 1000.0 * 0.5 + 5000.0 / fs // trapezoid: the spike adds 5000 W over one sample step
        approx(work, m.workConJ)
        approx(0.5, m.conDurationS)
        approx(work / 0.5, m.powerW)
        approx(1500.0, m.peakPowerW)
        approx(5.0, m.peakVelocityMs)
        approx(-500.0 * 259 / fs, m.workEccJ) // P = -500 W over 341..599; half steps at both ends
        approx(1.5, m.apexM)
        approx(1.25, m.cycleS)
        assertEquals(emptySet(), m.flags)
    }

    @Test
    fun repMetricsPutDownHasNoEccentricWorkOrCycleTime() {
        val m = syntheticMetricsInput()
        val put = repMetrics(RepSegment(100, 300, 340, 600, putDown = true), m.t, m.v, m.pos, m.p, m.valid, m.saturated)
        val plain = m.metrics()
        assertTrue(put.workEccJ.isNaN() && put.cycleS.isNaN())
        assertEquals(setOf("put_down"), put.flags)
        approx(plain.workConJ, put.workConJ)
        approx(plain.powerW, put.powerW)
        approx(plain.peakPowerW, put.peakPowerW)
        approx(plain.apexM, put.apexM)
        approx(plain.conDurationS, put.conDurationS)
    }

    @Test
    fun repMetricsFlagsOnlyInsideTheRep() {
        val s = syntheticMetricsInput()
        s.valid[50] = false
        s.saturated[700] = true
        s.v[650, 0] = Double.NaN
        assertEquals(emptySet(), s.metrics().flags)
        s.valid[450] = false
        s.saturated[150] = true
        assertEquals(setOf("gap", "saturated"), s.metrics().flags)
        s.valid[450] = true
        s.v[320, 1] = Double.NaN
        assertEquals(setOf("gap", "saturated"), s.metrics().flags)
    }

    @Test
    fun repMetricsOrientationAndImplausibleFlags() {
        val s = syntheticMetricsInput()
        val suspect = BooleanArray(s.t.size)
        suspect[700] = true
        assertEquals(emptySet(), s.metrics(suspect).flags) // outside the rep
        suspect[400] = true
        assertEquals(setOf("orientation"), s.metrics(suspect).flags)
        s.pos[320, 2] = 2.5 // apex above PLAUSIBLE_APEX_M
        assertEquals(setOf("implausible"), s.metrics().flags)
        s.pos[320, 2] = 1.5
        s.v[150, 0] = 7.0 // peak speed above PLAUSIBLE_SPEED_MS
        assertEquals(setOf("implausible"), s.metrics().flags)
    }

    @Test
    fun gapJustBeforeTheLowDoesNotTouchTheRep() {
        // A gap within the 25 ms smoothing reach before i_low (outside the rep): finite peak power,
        // unchanged metrics, no "gap" flag.
        for (before in listOf(1, 3, 5)) {
            val s = syntheticMetricsInput()
            val clean = s.metrics()
            val i = s.seg.iLow - before
            s.p[i] = Double.NaN
            for (j in 0 until 3) s.v[i, j] = Double.NaN
            s.valid[i] = false
            val m = s.metrics()
            assertEquals(emptySet(), m.flags)
            assertTrue(m.peakPowerW.isFinite())
            approx(clean.powerW, m.powerW); approx(clean.peakPowerW, m.peakPowerW)
            approx(clean.peakVelocityMs, m.peakVelocityMs); approx(clean.workConJ, m.workConJ)
            approx(clean.workEccJ, m.workEccJ); approx(clean.apexM, m.apexM)
            approx(clean.conDurationS, m.conDurationS); approx(clean.cycleS, m.cycleS)
        }
    }

    @Test
    fun repMetricsNanVelocityGivesNanPower() {
        val s = syntheticMetricsInput()
        for (k in 150..300) {
            for (j in 0 until 3) s.v[k, j] = Double.NaN
            s.p[k] = Double.NaN
        }
        val m = s.metrics()
        assertTrue(m.powerW.isNaN() && m.peakVelocityMs.isNaN())
        assertTrue("gap" in m.flags)
        assertTrue("implausible" !in m.flags) // NaN is not implausible
    }

    // ------------------------------------------------------------------ simulated session
    private val session by lazy { runChain("reps_main") }
    private val built by lazy { sets(session) }

    @Test
    fun sessionKindsHandsAndSets() {
        val reps = built.flatMap { it.reps }
        assertEquals(List(8) { "snatch" } + List(12) { "swing" } + List(8) { "snatch" } + "other", reps.map { it.kind })
        assertEquals(List(8) { "L" } + List(12) { "-" } + List(8) { "R" } + "-", reps.map { it.hand })
        assertEquals(4, built.size)
        assertEquals(listOf(8, 12, 8, 1), built.map { it.reps.size })
        assertTrue(reps.all { it.path == null })
    }

    @Test
    fun sessionRepsMatchTruth() {
        val reps = built.flatMap { it.reps }
        val truth = truthReps("reps_main")
        assertEquals(truth.size, reps.size)
        for ((r, tr) in reps.zip(truth)) {
            assertTrue(abs(r.iLow - tr.iLow) <= 12 && abs(r.iEnd - tr.iEnd) <= 12)
            // the partial rep (other) measures about +11 % power / +4 % peak velocity (upstream
            // anchor / velocity accuracy on a short low-energy rep)
            val rel = if (tr.kind != "other") 0.05 else 0.15
            approx(tr.powerW, r.powerW, rel, "power")
            approx(tr.peakVelocity, r.peakVelocityMs, rel, "peak velocity")
            approx(r.features["apex_m"]!!, r.apexM)
            approx(r.powerW * r.conDurationS, r.workConJ)
            assertTrue(r.peakPowerW > r.powerW && r.powerW > 0.0 && 0.0 > r.workEccJ)
            assertTrue(r.cycleS > r.conDurationS && r.conDurationS > 0.0)
            assertEquals(emptySet(), r.flags, "${r.kind} ${r.confidence} ${r.features}")
        }
        assertTrue(reps.filter { it.kind == "snatch" }.all { it.iTopEnd > it.iTop })
        assertTrue(reps.filter { it.kind != "snatch" }.all { it.iTopEnd == it.iTop })
    }

    @Test
    fun sessionSetBoundsAndRests() {
        val fsImu = session.imu.fs
        val t = session.imu.t
        for ((st, tr) in built.zip(truthSets("reps_main"))) {
            assertTrue(abs(st.iStart - tr.first) / fsImu < 0.3 && abs(st.iEnd - tr.second) / fsImu < 0.3)
            assertEquals(t[st.iStart], st.tStart)
            assertEquals(t[st.iEnd], st.tEnd)
            assertTrue(st.reps.all { st.iStart <= it.iLow && it.iEnd <= st.iEnd })
        }
        val want = listOf(3.0, 6.0, 6.0, 6.0)
        for ((st, w) in built.zip(want)) assertTrue(abs(st.restBeforeS - w) <= 0.3, "rest ${st.restBeforeS} vs $w")
    }

    @Test
    fun lowConfFlagFromConfig() {
        val reps = sets(session, ClassifierConfig(lowConf = 0.9)).flatMap { it.reps }
        assertTrue(reps.all { ("low_conf" in it.flags) == (it.confidence < 0.9) })
        assertTrue(reps.any { "low_conf" in it.flags })
    }

    @Test
    fun suspectSamplesFlagOrientationAndLowConf() {
        val c = session
        val first = built[0].reps[0]
        val suspect = BooleanArray(c.imu.t.size)
        suspect[(first.iLow + first.iEnd) / 2] = true
        val reps = buildSets(c.anchors, c.imu, c.q, c.calib, c.v, c.pos, c.p, suspect = suspect).flatMap { it.reps }
        assertEquals(setOf("orientation", "low_conf"), reps[0].flags)
        assertTrue(reps.drop(1).none { "orientation" in it.flags })
    }

    @Test
    fun setWithoutRepsIsDroppedAndCountedAsRest() {
        // Picked up to the backswing and put down (one low, no rep): no set; its time and the rests
        // around it make up the next set's rest_before_s (3 + 1.8 + 4 s).
        val c = runChain("empty_set")
        val runs = segmentSets(c.anchors)
        assertEquals(2, runs.size) // the aborted stretch is a run of its own
        val st = sets(c)
        assertEquals(1, st.size)
        assertEquals(List(3) { "snatch" }, st[0].reps.map { it.kind })
        assertTrue(abs(st[0].restBeforeS - 8.8) <= 0.1, "rest ${st[0].restBeforeS}")
        assertEquals(runs[1].first, st[0].iStart)
    }
}
