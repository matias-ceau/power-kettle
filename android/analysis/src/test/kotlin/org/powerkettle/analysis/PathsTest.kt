package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * Port of `tests/test_paths.py`. The simulator session is the oracle scenario `paths_heading`
 * (heading 37 deg; `truth/pos.npy`, `truth/forward_w.json`); the rest is hand-built input.
 */
class PathsTest {
    private fun approx(want: Double, got: Double, tol: Double, what: String = "") =
        assertTrue(abs(want - got) <= tol, "$what: want $want, got $got")

    private fun assertVec(want: DoubleArray, got: DoubleArray, tol: Double = 1e-9) {
        assertEquals(want.size, got.size)
        for (i in want.indices) approx(want[i], got[i], tol, "[$i]")
    }

    private fun unit(deg: Double) = doubleArrayOf(cos(Math.toRadians(deg)), sin(Math.toRadians(deg)), 0.0)

    private fun angleDeg(a: DoubleArray, b: DoubleArray): Double {
        val d = (a[0] * b[0] + a[1] * b[1] + a[2] * b[2]) / norm(a) / norm(b)
        return Math.toDegrees(acos(d.coerceIn(-1.0, 1.0)))
    }

    private fun norm(a: DoubleArray) = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2])

    private fun seg(a: Int, b: Int, c: Int, d: Int) = RepSegment(a, b, c, d)

    // ------------------------------------------------------------------ simulated session
    private class Session(val c: Chain, val sets: List<SetResult>, val hints: List<DoubleArray>, val truthPos: Mat)

    private val session by lazy {
        val c = runChain("paths_heading")
        val sets = buildSets(c.anchors, c.imu, c.q, c.calib, c.v, c.pos, c.p)
        val hints = setForwards(c.q, c.calib, c.anchors)
        // truth positions (simulator world) rotated by -heading into the estimate's world
        val fw = Oracle.json("paths_heading", "truth/forward_w.json").jsonArray.map { it.jsonPrimitive.double }
        val heading = atan2(fw[1], fw[0])
        val tp = Quat.rotate(Quat.fromAxisAngle(doubleArrayOf(0.0, 0.0, 1.0), -heading),
            Mat(Oracle.npy("paths_heading", "truth/pos.npy").let { it.doubles.size / 3 }, 3,
                Oracle.npy("paths_heading", "truth/pos.npy").doubles))
        Session(c, sets, hints, tp)
    }

    private fun setForward(s: Session, k: Int): DoubleArray {
        val st = s.sets[k]
        return athleteForward(s.c.v, st.iStart..st.iEnd, s.hints[k])
    }

    private fun repSeg(r: Rep) = RepSegment(r.iLow, r.iTop, r.iTopEnd, r.iEnd)

    private fun col(m: Mat, j: Int) = DoubleArray(m.rows) { m[it, j] }

    private fun truthRel(s: Session, r: Rep): Mat {
        val rel = s.truthPos.slice(r.iLow, r.iEnd + 1)
        for (i in 0 until rel.rows) for (j in 0 until 3) rel[i, j] = rel[i, j] - s.truthPos[r.iLow, j]
        return rel
    }

    @Test
    fun forwardWithin3DegreesOfTruth() {
        val s = session
        assertEquals(2, s.sets.size)
        for (k in 0 until 2) {
            val f = setForward(s, k)
            assertEquals(3, f.size)
            assertEquals(0.0, f[2])
            approx(1.0, norm(f), 1e-12)
            assertTrue(angleDeg(f, doubleArrayOf(1.0, 0.0, 0.0)) < 3.0, "set $k forward ${f.toList()}")
        }
    }

    @Test
    fun snatchPath() {
        val s = session
        val rep = s.sets[0].reps[0]
        assertEquals("snatch", rep.kind)
        val path = repPath(s.c.pos, repSeg(rep), setForward(s, 0), fs = 400.0)
        assertEquals((rep.iLow..rep.iEnd step 8).count(), path.rows)
        assertEquals(3, path.cols)
        assertVec(DoubleArray(3), path.row(0))
        val z = col(path, 2)
        approx(1.6, z.max(), 0.05, "apex")
        val tr = truthRel(s, rep)
        val iApex = z.indices.maxByOrNull { z[it] }!!
        val lockoutX = path[iApex, 0]
        var best = Double.NEGATIVE_INFINITY
        var bestX = 0.0
        for (i in rep.iTop - rep.iLow..rep.iTopEnd - rep.iLow) if (tr[i, 2] > best) { best = tr[i, 2]; bestX = tr[i, 0] }
        assertTrue(abs(lockoutX - bestX) < 0.05)
        approx(0.35, lockoutX, 0.05, "lockout x") // the simulator's constant, +0.35 m from the low
    }

    @Test
    fun swingPath() {
        val s = session
        val rep = s.sets[1].reps[0]
        assertEquals("swing", rep.kind)
        val path = repPath(s.c.pos, repSeg(rep), setForward(s, 1), fs = 400.0)
        val tr = truthRel(s, rep)
        val maxX = col(path, 0).max()
        approx(0.90, maxX, 0.05, "swing reach")
        assertTrue(abs(maxX - col(tr, 0).max()) < 0.05)
        assertTrue(col(path, 1).maxOf { abs(it) } < 0.05) // no lateral drift: swings are sagittal
    }

    // ------------------------------------------------------------------ repPath
    @Test
    fun pathFrameAndDecimation() {
        val n = 400
        val t = DoubleArray(n) { it / 400.0 }
        val pos = Mat(n, 3)
        for (i in 0 until n) { pos[i, 0] = sin(t[i]) + 5.0; pos[i, 1] = 5.0; pos[i, 2] = t[i] + 5.0 } // origin offset is removed
        val fw = doubleArrayOf(0.0, 1.0, 0.0) // athlete forward = world +y, so left = world -x
        val path = repPath(pos, seg(0, 100, 100, 399), fw, fs = 400.0, decimateToHz = 50.0)
        assertEquals(50, path.rows)
        assertVec(DoubleArray(3), path.row(0))
        for (k in 0 until 50) {
            approx(0.0, path[k, 0], 1e-12, "x[$k]") // nothing along world y
            approx(-sin(t[8 * k]), path[k, 1], 1e-12, "y[$k]") // left = z x fw = -x
            approx(t[8 * k], path[k, 2], 1e-12, "z[$k]")
        }
    }

    @Test
    fun pathKeepsNanRows() {
        val pos = Mat(100, 3)
        for (i in 40 until 60) for (j in 0 until 3) pos[i, j] = Double.NaN
        val path = repPath(pos, seg(0, 50, 50, 99), doubleArrayOf(1.0, 0.0, 0.0), fs = 400.0, decimateToHz = 100.0)
        assertEquals(25, path.rows)
        for (k in 10 until 15) for (j in 0 until 3) assertTrue(path[k, j].isNaN())
        for (k in (0 until 10) + (15 until 25)) for (j in 0 until 3) assertTrue(path[k, j].isFinite())
    }

    @Test
    fun pathWithNanOriginIsAllNan() {
        val pos = Mat(50, 3)
        for (j in 0 until 3) pos[0, j] = Double.NaN
        val path = repPath(pos, seg(0, 20, 20, 49), doubleArrayOf(1.0, 0.0, 0.0), fs = 400.0)
        assertTrue(path.data.all { it.isNaN() })
    }

    @Test
    fun forwardWithoutHorizontalHintIsAnError() {
        assertFailsWith<IllegalArgumentException> {
            athleteForward(Mat(10, 3), 0..9, doubleArrayOf(0.0, 0.0, 1.0))
        }
        assertFailsWith<IllegalArgumentException> {
            repPath(Mat(10, 3), seg(0, 5, 5, 9), doubleArrayOf(0.0, 0.0, 1.0), fs = 400.0)
        }
    }

    // ------------------------------------------------------------------ athleteForward
    @Test
    fun forwardSignFollowsHintOffAxis() {
        // The hint is off the true axis, so a hint-only implementation would fail.
        val cases = listOf(30 to 1, -30 to 1, 80 to 1, -80 to 1, 100 to -1, -100 to -1, 170 to -1, -170 to -1)
        for ((offset, sign) in cases) {
            val d = unit(30.0)
            val v = Mat(400, 3)
            for (i in 0 until 400) {
                val s = sin(20.0 * i / 399)
                v[i, 0] = s * d[0]; v[i, 1] = s * d[1]; v[i, 2] = s
            }
            val hint = unit(30.0 + offset)
            val f = athleteForward(v, 0..399, hint)
            assertVec(doubleArrayOf(sign * d[0], sign * d[1], 0.0), f, 1e-6)
            assertTrue(norm(doubleArrayOf(f[0] - hint[0], f[1] - hint[1], 0.0)) > 0.1, "offset $offset echoes the hint")
        }
    }

    @Test
    fun forwardFallbackBoundary49Vs50MovingSamples() {
        val hint = unit(90.0)
        val v = Mat(400, 3)
        for (i in 0 until 49) v[i, 0] = 1.0
        assertVec(hint, athleteForward(v, 0..399, hint), 1e-12) // 49: hint
        v[49, 0] = 1.0
        assertVec(doubleArrayOf(1.0, 0.0, 0.0), athleteForward(v, 0..399, hint), 1e-12) // 50: PCA
    }

    @Test
    fun forwardIgnoresNanRowsWithEnoughValidSamples() {
        val d = unit(-20.0)
        val v = Mat(100, 3)
        for (i in 0 until 100) {
            val s = if (i % 2 == 0) 0.8 else -0.8
            v[i, 0] = s * d[0]; v[i, 1] = s * d[1]
        }
        for (i in 0 until 100 step 5) for (j in 0 until 3) v[i, j] = Double.NaN // 20 NaN rows, 80 valid
        val hint = unit(60.0)
        assertVec(d, athleteForward(v, 0..99, hint), 1e-6)
        for (i in 0 until 100) if (i % 5 != 0) for (j in 0 until 3) v[i, j] = Double.NaN // 20 finite rows left
        assertVec(hint, athleteForward(v, 0..99, hint), 1e-12)
    }

    @Test
    fun forwardFallsBackToHint() {
        val hint = doubleArrayOf(0.0, 1.0, 0.0)
        val v = Mat.nan(400, 3)
        for (i in 0 until 10) v[i, 0] = 1.0 // too few moving samples
        assertVec(hint, athleteForward(v, 0..399, hint), 1e-12)
        assertVec(hint, athleteForward(Mat(400, 3), 0..399, hint), 1e-12)
    }

    @Test
    fun forwardHintIsReducedToItsHorizontalPart() {
        val f = athleteForward(Mat(10, 3), 0..9, doubleArrayOf(3.0, 4.0, 5.0))
        assertVec(doubleArrayOf(0.6, 0.8, 0.0), f, 1e-12)
    }
}
