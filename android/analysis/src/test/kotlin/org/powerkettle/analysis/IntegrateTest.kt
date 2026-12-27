package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Port of `tests/test_integrate.py`. The simulator sessions run on oracle scenarios (the fixtures
 * hold the simulator's truth); the rest is hand-built input.
 */
class IntegrateTest {
    private val fs = 100.0
    private fun time(n: Int) = DoubleArray(n) { it / fs }
    private fun anchor(i0: Int, i1: Int, k: AnchorKind) = Anchor(i0, i1, k)
    private fun near(want: Double, got: Double, tol: Double, what: String = "") =
        assertTrue(abs(want - got) <= tol, "$what: want $want, got $got")

    private fun col(m: Mat, j: Int, from: Int = 0, until: Int = m.rows) = DoubleArray(until - from) { m[from + it, j] }

    // ------------------------------------------------------------------ simulator sessions
    private class TruthRep(val iLow: Int, val iTop: Int, val iTopEnd: Int, val iEnd: Int, val powerW: Double,
                           val apexM: Double, val peakVelocity: Double)

    private fun truthReps(sc: String) = Oracle.json(sc, "truth.json").jsonObject["reps"]!!.jsonArray.map {
        val r = it.jsonObject
        TruthRep(r["i_low"]!!.jsonPrimitive.int, r["i_top"]!!.jsonPrimitive.int, r["i_top_end"]!!.jsonPrimitive.int,
            r["i_end"]!!.jsonPrimitive.int, r["power_w"]!!.jsonPrimitive.double, r["apex_m"]!!.jsonPrimitive.double,
            r["peak_velocity"]!!.jsonPrimitive.double)
    }

    /** low -> top -> low runs of consecutive anchors: (low i0, top i0). */
    private fun detectedReps(anchors: List<Anchor>): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>()
        for (k in 0 until anchors.size - 2) {
            val (a, b, c) = Triple(anchors[k], anchors[k + 1], anchors[k + 2])
            if (a.kind == AnchorKind.LOW && (b.kind == AnchorKind.TOP_SWING || b.kind == AnchorKind.TOP_LOCKOUT) &&
                c.kind == AnchorKind.LOW) out.add(a.i0 to b.i0)
        }
        return out
    }

    private class RepErrors(val power: List<Double>, val peakV: List<Double>, val apex: List<Double>)

    private fun repErrors(sc: String, c: Chain): RepErrors {
        val det = detectedReps(c.anchors)
        val reps = truthReps(sc)
        assertEquals(reps.size, det.size, "$sc detected reps")
        val pe = ArrayList<Double>(); val ve = ArrayList<Double>(); val ze = ArrayList<Double>()
        for (r in reps) {
            val hits = det.filter { abs(it.first - r.iLow) <= 12 } // anchor timing tolerance, samples
            assertEquals(1, hits.size, "$sc truth rep at ${r.iLow}: $hits")
            val (lo, top) = hits[0]
            pe.add(concentricPower(c.p, c.imu.t, lo, top) / r.powerW - 1.0)
            var peak = 0.0
            var zMax = Double.NEGATIVE_INFINITY
            for (i in lo..top) {
                peak = max(peak, sqrt(c.v[i, 0] * c.v[i, 0] + c.v[i, 1] * c.v[i, 1] + c.v[i, 2] * c.v[i, 2]))
                zMax = max(zMax, c.pos[i, 2] - c.pos[lo, 2])
            }
            ve.add(peak / r.peakVelocity - 1.0)
            ze.add(zMax - r.apexM)
        }
        return RepErrors(pe, ve, ze)
    }

    private fun maxAbs(x: List<Double>) = x.maxOf { abs(it) }

    @Test
    fun velocityRmsOverReps() {
        val sc = "anchors_main"
        val c = runChain(sc)
        val vt = Oracle.npy(sc, "truth/vel.npy")
        val f = (Oracle.json(sc, "truth/forward_w.json") as kotlinx.serialization.json.JsonArray).map { it.jsonPrimitive.double }
        val heading = atan2(f[1], f[0])
        val ch = cos(heading); val sh = sin(heading) // rotation about z by -heading
        val inside = BooleanArray(c.imu.t.size)
        for (r in truthReps(sc)) for (i in r.iLow..r.iEnd) inside[i] = true
        var sum = 0.0
        var n = 0
        for (i in inside.indices) if (inside[i]) {
            val tx = ch * vt.doubles[3 * i] + sh * vt.doubles[3 * i + 1]
            val ty = -sh * vt.doubles[3 * i] + ch * vt.doubles[3 * i + 1]
            val tz = vt.doubles[3 * i + 2]
            val e2 = (c.v[i, 0] - tx).let { it * it } + (c.v[i, 1] - ty).let { it * it } + (c.v[i, 2] - tz).let { it * it }
            assertTrue(e2.isFinite(), "velocity error at $i")
            sum += e2; n++
        }
        val rms = sqrt(sum / n)
        assertTrue(rms < 0.08, "velocity RMS error $rms m/s")
    }

    @Test
    fun repPowerPeakVelocityAndApex() {
        val e = repErrors("anchors_main", runChain("anchors_main"))
        assertEquals(35, e.power.size)
        assertTrue(maxAbs(e.power) < 0.05, "rep power errors ${e.power}")
        assertTrue(maxAbs(e.peakV) < 0.05, "peak velocity errors ${e.peakV}")
        assertTrue(maxAbs(e.apex) < 0.05, "apex errors (m) ${e.apex}")
    }

    /** Swing tops are not quite zero-velocity: 0.15 m/s left at the float biases rep power
     *  (Python measured max 2.3 %, against 1.3 % without the residual). */
    @Test
    fun floatResidualSpeedCharacterisation() {
        val e = repErrors("float_residual", runChain("float_residual"))
        assertEquals(15, e.power.size)
        assertTrue(maxAbs(e.power) < 0.10, "rep power errors ${e.power}")
    }

    @Test
    fun tableLiftHeight() {
        val c = runChain("table_lift")
        var zMax = Double.NEGATIVE_INFINITY
        for (i in 0 until c.pos.rows) if (!c.pos[i, 2].isNaN()) zMax = max(zMax, c.pos[i, 2])
        near(0.74, zMax, 0.03, "table lift height")
    }

    @Test
    fun tremorFreeHoldRefinedToLockout() {
        val sc = "tremor_free_hold"
        val c = runChain(sc)
        val last = truthReps(sc).last()
        assertTrue((last.iTopEnd - last.iTop) / c.imu.fs > 3.0)
        fun around(l: List<Anchor>) = l.filter { it.i0 <= last.iTop + 20 && it.i1 >= last.iTopEnd - 20 }
        val before = around(c.rawAnchors)
        assertEquals(listOf(AnchorKind.REST), before.map { it.kind }) // detection alone takes the quiet hold as a rest
        val after = around(c.anchors)
        assertEquals(1, after.size)
        assertEquals(AnchorKind.TOP_LOCKOUT, after[0].kind)
        assertEquals(before[0].i0 to before[0].i1, after[0].i0 to after[0].i1)
        assertEquals(2, c.anchors.count { it.kind == AnchorKind.REST }) // the floor rests stay rests
    }

    @Test
    fun lieOnSideStaysRest() {
        val c = runChain("lie_on_side")
        assertEquals(c.rawAnchors, c.anchors)
        assertEquals(3, c.anchors.count { it.kind == AnchorKind.REST })
    }

    // ------------------------------------------------------------------ segmentVelocity
    @Test
    fun velocityDetrendRemovesConstantBias() {
        val n = 201
        val t = time(n)
        val a = Mat(n, 3)
        for (i in 0 until n) { a[i, 0] = PI * cos(PI * t[i]) + 0.5; a[i, 2] = -0.3 }
        val anchors = listOf(anchor(0, 0, AnchorKind.LOW), anchor(100, 100, AnchorKind.TOP_SWING), anchor(200, 200, AnchorKind.LOW))
        val v = segmentVelocity(a, t, anchors)
        assertEquals(n, v.rows); assertEquals(3, v.cols)
        for (i in 0 until n) {
            assertTrue(abs(v[i, 0] - sin(PI * t[i])) < 1e-3)
            assertTrue(abs(v[i, 1]) < 1e-12 && abs(v[i, 2]) < 1e-12)
        }
        for (i in intArrayOf(0, 100, 200)) for (j in 0 until 3) assertEquals(0.0, v[i, j])
    }

    @Test
    fun velocityZeroInWindowsNanOutsideAnchors() {
        val n = 200
        val t = time(n)
        val a = Mat(n, 3, DoubleArray(n * 3) { 1.0 })
        val anchors = listOf(anchor(10, 79, AnchorKind.REST), anchor(100, 100, AnchorKind.LOW),
            anchor(120, 139, AnchorKind.TOP_LOCKOUT), anchor(160, 160, AnchorKind.LOW))
        assertEquals(30 to 59, restCore(anchors[0], fs)) // REST_EDGE_S = 0.2 s at 100 Hz
        assertEquals(120 to 139, restCore(anchors[2], fs)) // a lockout is zero-velocity throughout
        val v = segmentVelocity(a, t, anchors)
        for (j in 0 until 3) {
            for (i in 0 until 10) assertTrue(v[i, j].isNaN())
            for (i in 161 until n) assertTrue(v[i, j].isNaN())
            for (i in 10 until 60) assertEquals(0.0, v[i, j]) // leading rest edge faces no segment
            for (i in 120 until 140) assertEquals(0.0, v[i, j])
            for (i in 10..160) assertTrue(abs(v[i, j]) < 1e-12) // constant a detrends to zero
        }
    }

    @Test
    fun velocityIntegratesThroughRestEdge() {
        val n = 301
        val t = time(n)
        val vTrue = DoubleArray(n) { if (t[it] >= 0.9 && t[it] <= 2.9) sin(PI * (t[it] - 0.9) / 2.0).let { s -> s * s } else 0.0 }
        val a = Mat(n, 3)
        for (i in 0 until n) { // np.gradient: central differences, one-sided at the ends
            val (lo, hi) = max(i - 1, 0) to minOf(i + 1, n - 1)
            a[i, 2] = (vTrue[hi] - vTrue[lo]) / (t[hi] - t[lo])
        }
        val anchors = listOf(anchor(0, 99, AnchorKind.REST), anchor(290, 300, AnchorKind.REST))
        val v = segmentVelocity(a, t, anchors)
        assertTrue(vTrue[99] > 0.019) // forcing 0 there would offset the whole lift by this
        for (i in 0 until n) assertTrue(abs(v[i, 2] - vTrue[i]) < 2e-3, "v[$i]")
        for (i in 0 until 80) for (j in 0 until 3) assertEquals(0.0, v[i, j])
        for (j in 0 until 3) assertEquals(0.0, v[n - 1, j])
    }

    @Test
    fun velocityNanMakesWholeSegmentNan() {
        val n = 201
        val t = time(n)
        val a = Mat(n, 3)
        for (i in 0 until n) a[i, 0] = PI * cos(PI * t[i])
        a[150, 1] = Double.NaN
        val anchors = listOf(anchor(0, 0, AnchorKind.LOW), anchor(100, 100, AnchorKind.TOP_SWING), anchor(200, 200, AnchorKind.LOW))
        val v = segmentVelocity(a, t, anchors)
        for (j in 0 until 3) {
            for (i in 101 until 200) assertTrue(v[i, j].isNaN())
            for (i in 0..100) assertTrue(v[i, j].isFinite())
            assertEquals(0.0, v[200, j])
        }
        for (i in 0..100) assertTrue(abs(v[i, 0] - sin(PI * t[i])) < 1e-3)
    }

    /** A NaN segment is NaN on the rest edges it owns too; the rest core and lockouts stay 0. */
    @Test
    fun velocityNanSegmentCoversItsRestEdges() {
        val n = 301
        val t = time(n)
        val a = Mat(n, 3)
        a[150, 0] = Double.NaN
        val anchors = listOf(anchor(0, 99, AnchorKind.REST), anchor(200, 200, AnchorKind.LOW),
            anchor(220, 239, AnchorKind.TOP_LOCKOUT), anchor(260, 260, AnchorKind.LOW))
        val v = segmentVelocity(a, t, anchors)
        for (j in 0 until 3) {
            for (i in 0 until 80) assertEquals(0.0, v[i, j]) // leading edge (no segment) and core
            for (i in 80 until 200) assertTrue(v[i, j].isNaN()) // trailing rest edge + segment
            assertEquals(0.0, v[200, j])
            for (i in 220 until 240) assertEquals(0.0, v[i, j])
            for (i in 200..260) assertTrue(v[i, j].isFinite())
            for (i in 261 until n) assertTrue(v[i, j].isNaN())
        }
    }

    @Test
    fun velocityWithoutAnchorsIsNan() {
        val v = segmentVelocity(Mat(10, 3), time(10), emptyList())
        assertEquals(10, v.rows); assertEquals(3, v.cols)
        assertTrue(v.data.all { it.isNaN() })
    }

    // ------------------------------------------------------------------ segmentPosition
    @Test
    fun positionRestartsAtLowsAndRestCoreEnd() {
        val n = 260
        val t = time(n)
        val v = Mat(n, 3)
        for (i in 0 until n) v[i, 2] = if (i in 10..69 || i in 150..209) 0.0 else 1.0 // 1 m/s outside the rests
        val anchors = listOf(anchor(10, 69, AnchorKind.REST), anchor(90, 90, AnchorKind.LOW),
            anchor(110, 110, AnchorKind.TOP_SWING), anchor(130, 130, AnchorKind.LOW), anchor(150, 209, AnchorKind.REST))
        val z = col(segmentPosition(v, t, anchors), 2)
        for (i in 0 until 49) assertTrue(z[i].isNaN()) // no origin before the first restart (rest core end, 49)
        for (i in 49 until 70) assertEquals(0.0, z[i])
        near(0.015, z[71], 1e-12)
        near(0.195, z[89], 1e-12)
        assertEquals(0.0, z[90]); near(0.20, z[110], 1e-12) // restart at the low, not the top
        assertEquals(0.0, z[130]); near(0.19, z[149], 1e-12)
        for (i in 150 until 189) near(0.195, z[i], 1e-12) // entering height, up to the restart
        for (i in 189 until 210) assertEquals(0.0, z[i])
        near(0.495, z[259], 1e-12)
    }

    @Test
    fun positionNanVelocityPropagatesUntilNextRestart() {
        val n = 60
        val v = Mat(n, 3)
        for (i in 0 until n) v[i, 0] = 1.0
        for (j in 0 until 3) v[25, j] = Double.NaN
        val anchors = listOf(anchor(10, 10, AnchorKind.LOW), anchor(20, 20, AnchorKind.TOP_SWING), anchor(40, 40, AnchorKind.LOW))
        val pos = segmentPosition(v, time(n), anchors)
        for (j in 0 until 3) {
            for (i in 10 until 25) assertTrue(pos[i, j].isFinite())
            for (i in 25 until 40) assertTrue(pos[i, j].isNaN())
            for (i in 40 until n) assertTrue(pos[i, j].isFinite())
        }
        assertEquals(0.0, pos[40, 0])
    }

    // ------------------------------------------------------------------ anchoredMeanAcceleration
    @Test
    fun anchoredMeanAccelerationIsTheConstantTheDetrendRemoves() {
        val n = 201
        val t = time(n)
        val a = Mat(n, 3)
        for (i in 0 until n) { a[i, 0] = PI * cos(PI * t[i]) + 0.5; a[i, 2] = -0.3 }
        val anchors = listOf(anchor(0, 0, AnchorKind.LOW), anchor(100, 100, AnchorKind.TOP_SWING), anchor(200, 200, AnchorKind.LOW))
        val (mean, dur) = anchoredMeanAcceleration(a, t, anchors, 0, n - 1)
        near(2.0, dur, 1e-12)
        near(0.5, mean[0], 1e-3); near(0.0, mean[1], 1e-12); near(-0.3, mean[2], 1e-12)
        // only the first segment lies inside [0, 100]
        val (m1, d1) = anchoredMeanAcceleration(a, t, anchors, 0, 100)
        near(1.0, d1, 1e-12); near(-0.3, m1[2], 1e-12)
        // a NaN in a segment drops it
        a[150, 1] = Double.NaN
        val (m2, d2) = anchoredMeanAcceleration(a, t, anchors, 0, n - 1)
        near(1.0, d2, 1e-12); near(-0.3, m2[2], 1e-12)
        // no usable segment: (NaN, 0)
        val (m3, d3) = anchoredMeanAcceleration(a, t, anchors, 150, n - 1)
        assertEquals(0.0, d3); assertTrue(m3.all { it.isNaN() })
    }

    // ------------------------------------------------------------------ power
    @Test
    fun powerFormula() {
        val a = Mat(3, 3, doubleArrayOf(0.0, 0.0, 0.0, 1.0, 2.0, -G, Double.NaN, 0.0, 0.0))
        val v = Mat(3, 3, doubleArrayOf(0.0, 0.0, 1.0, 3.0, 1.0, 5.0, 1.0, 0.0, 0.0))
        val p = power(a, v, 32.0)
        near(32.0 * G, p[0], 1e-9) // lifting at 1 m/s against gravity
        near(32.0 * (3.0 + 2.0), p[1], 1e-9)
        assertTrue(p[2].isNaN())
    }

    /** A constant acceleration error changes neither the velocity nor the power between two anchors. */
    @Test
    fun segmentPowerIgnoresAConstantError() {
        val n = 201
        val t = time(n)
        val a = Mat(n, 3)
        for (i in 0 until n) { a[i, 0] = PI * cos(PI * t[i]); a[i, 2] = 2 * PI * cos(PI * t[i]) } // v = 0 at 0, 1 and 2 s
        val off = Mat(n, 3)
        for (i in 0 until n) { off[i, 0] = a[i, 0] + 0.4; off[i, 1] = 0.2; off[i, 2] = a[i, 2] - 0.3 }
        val anchors = listOf(anchor(0, 0, AnchorKind.LOW), anchor(100, 100, AnchorKind.TOP_SWING), anchor(200, 200, AnchorKind.LOW))
        val want = segmentPower(a, segmentVelocity(a, t, anchors), t, anchors, 32.0)
        val got = segmentPower(off, segmentVelocity(off, t, anchors), t, anchors, 32.0)
        for (i in 0 until n) near(want[i], got[i], 1e-9, "row $i")
        // the work is the energy gained: at rest at both ends, m g h (h = 2 * 2 / pi)
        near(32.0 * G * 4 / PI, concentricPower(got, t, 0, 100), 0.1)
    }

    @Test
    fun concentricPowerIsWorkOverDuration() {
        val t = time(101)
        val p = DoubleArray(101) { 100.0 + 50.0 * t[it] } // work over [0.2, 0.6] s = 48 J
        near(48.0 / 0.4, concentricPower(p, t, 20, 60), 1e-9)
    }

    @Test
    fun concentricPowerDegenerateWindowIsNan() {
        val t = time(10)
        assertTrue(concentricPower(DoubleArray(10) { 1.0 }, t, 4, 4).isNaN())
        assertTrue(concentricPower(DoubleArray(10) { 1.0 }, t, 5, 4).isNaN())
    }

    // ------------------------------------------------------------------ refineRests
    @Test
    fun refineRestsSynthetic() {
        val n = 400
        val pos = Mat(n, 3)
        for (i in 100 until 150) pos[i, 2] = 1.5 // high "rest" after a low: a quiet lockout
        for (i in 200 until 250) pos[i, 2] = -0.3 // back on the floor after a low
        for (i in 300 until 350) pos[i, 2] = 2.0 // high, but no low before it in its set
        val anchors = listOf(anchor(0, 49, AnchorKind.REST), anchor(60, 60, AnchorKind.LOW), anchor(100, 149, AnchorKind.REST),
            anchor(170, 170, AnchorKind.LOW), anchor(200, 249, AnchorKind.REST), anchor(300, 349, AnchorKind.REST))
        val out = refineRests(anchors, pos, AnchorConfig())
        assertEquals(listOf(AnchorKind.REST, AnchorKind.LOW, AnchorKind.TOP_LOCKOUT, AnchorKind.LOW, AnchorKind.REST, AnchorKind.REST),
            out.map { it.kind })
        assertEquals(anchors.map { it.i0 to it.i1 }, out.map { it.i0 to it.i1 })
        assertEquals(AnchorKind.REST, anchors[2].kind) // input not modified
        for (i in 100 until 150) pos[i, 2] = Double.NaN // unknown height: not refined
        assertEquals(AnchorKind.REST, refineRests(anchors, pos, AnchorConfig())[2].kind)
    }

    private fun bump(t: DoubleArray, t0: Double, dur: Double, dist: Double) = DoubleArray(t.size) {
        val u = ((t[it] - t0) / dur).coerceIn(0.0, 1.0)
        2.0 * dist / dur * sin(PI * u).let { s -> s * s }
    }

    /** low -> quiet rest 1.5 m up -> +0.1 m -> quiet rest: the second must add the first's height. */
    @Test
    fun refineRestsSecondQuietRestMeasuredFromTheLow() {
        val n = 260
        val t = time(n)
        val b1 = bump(t, 0.10, 0.30, 1.5)
        val b2 = bump(t, 1.20, 0.30, 0.1)
        val v = Mat(n, 3)
        for (i in 0 until n) v[i, 2] = b1[i] + b2[i]
        val anchors = listOf(anchor(10, 10, AnchorKind.LOW), anchor(40, 119, AnchorKind.REST), anchor(150, 229, AnchorKind.REST))
        val pos = segmentPosition(v, t, anchors)
        near(1.5, pos[79, 2], 1e-3)
        near(0.1, pos[189, 2], 1e-3) // relative to the first rest's core end
        assertEquals(listOf(AnchorKind.LOW, AnchorKind.TOP_LOCKOUT, AnchorKind.TOP_LOCKOUT),
            refineRests(anchors, pos, AnchorConfig()).map { it.kind })
        assertEquals(listOf(AnchorKind.LOW, AnchorKind.REST, AnchorKind.REST),
            refineRests(anchors, pos, AnchorConfig(floorMaxHeightM = 1.55)).map { it.kind }) // 1.5 < 1.55, then set ended
    }
}
