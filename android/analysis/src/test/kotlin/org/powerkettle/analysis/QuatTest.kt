package org.powerkettle.analysis

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QuatTest {
    private fun assertVec(exp: DoubleArray, act: DoubleArray, tol: Double) {
        assertEquals(exp.size, act.size)
        for (i in exp.indices) assertTrue(abs(exp[i] - act[i]) <= tol, "[$i] expected ${exp[i]}, got ${act[i]}")
    }

    private fun randn(rng: Random, r: Int, c: Int) = Mat(r, c, DoubleArray(r * c) { rng.nextGaussian() })

    @Test
    fun quatRotateAndIntegrate() {
        val q = Quat.fromAxisAngle(doubleArrayOf(0.0, 0.0, 1.0), PI / 2)
        assertVec(doubleArrayOf(0.0, 1.0, 0.0), Quat.rotate(q, doubleArrayOf(1.0, 0.0, 0.0)), 1e-12)
        var q2 = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        repeat(400) { q2 = Quat.integrate(q2, doubleArrayOf(0.0, 0.0, PI / 2), 1.0 / 400) }
        assertTrue(Quat.angleBetween(Quat.rotate(q2, doubleArrayOf(1.0, 0.0, 0.0)), doubleArrayOf(0.0, 1.0, 0.0)) < 1e-9)
        val qt = Quat.fromTwoVectors(doubleArrayOf(0.0, 0.0, 1.0), doubleArrayOf(1.0, 0.0, 0.0))
        assertTrue(Quat.angleBetween(Quat.rotate(qt, doubleArrayOf(0.0, 0.0, 1.0)), doubleArrayOf(1.0, 0.0, 0.0)) < 1e-12)
    }

    @Test
    fun quatVectorisedMatrixAndAntiparallel() {
        val rng = Random(0)
        val q = Quat.normalize(randn(rng, 5, 4))
        val v = randn(rng, 5, 3)
        val rv = Quat.rotate(q, v)
        val m = Quat.toMatrix(q) // (5, 9) row-major 3x3
        for (i in 0 until 5) {
            for (r in 0 until 3) {
                var s = 0.0
                for (c in 0 until 3) s += m[i, 3 * r + c] * v[i, c]
                assertEquals(s, rv[i, r], 1e-12)
            }
        }
        val rr = Quat.rotate(Quat.mul(q, Quat.conj(q)), v)
        for (k in v.data.indices) assertEquals(v.data[k], rr.data[k], 1e-12)

        for (a in listOf(doubleArrayOf(0.0, 0.0, 1.0), doubleArrayOf(1.0, 0.0, 0.0))) {
            val na = doubleArrayOf(-a[0], -a[1], -a[2])
            val qa = Quat.fromTwoVectors(a, na)
            assertTrue(Quat.angleBetween(Quat.rotate(qa, a), na) < 1e-12)
        }
        // batched integrate: per-sample rates, scalar dt
        val qi = Mat(3, 4)
        for (i in 0 until 3) qi.setRow(i, doubleArrayOf(1.0, 0.0, 0.0, 0.0))
        val out = Quat.integrate(qi, Mat(3, 3), 0.01)
        for (k in qi.data.indices) assertEquals(qi.data[k], out.data[k], 1e-7)
    }

    @Test
    fun seriesEqualsRowByRow() {
        val rng = Random(3)
        val a = Quat.normalize(randn(rng, 6, 4))
        val b = Quat.normalize(randn(rng, 6, 4))
        val w = randn(rng, 6, 3)
        val v = randn(rng, 6, 3)
        val mul = Quat.mul(a, b)
        val rot = Quat.rotate(a, v)
        val integ = Quat.integrate(a, w, 0.0025)
        val ang = Quat.angleBetween(w, v)
        val dts = DoubleArray(6) { 0.001 * (it + 1) }
        val integDt = Quat.integrate(a, w, dts)
        val ftv = Quat.fromTwoVectors(w, v)
        val fa = Quat.fromAxisAngle(w, DoubleArray(6) { 0.3 * it })
        for (i in 0 until 6) {
            assertVec(Quat.mul(a.row(i), b.row(i)), mul.row(i), 0.0)
            assertVec(Quat.rotate(a.row(i), v.row(i)), rot.row(i), 0.0)
            assertVec(Quat.integrate(a.row(i), w.row(i), 0.0025), integ.row(i), 0.0)
            assertVec(Quat.integrate(a.row(i), w.row(i), dts[i]), integDt.row(i), 0.0)
            assertEquals(Quat.angleBetween(w.row(i), v.row(i)), ang[i])
            assertVec(Quat.fromTwoVectors(w.row(i), v.row(i)), ftv.row(i), 0.0)
            assertVec(Quat.fromAxisAngle(w.row(i), 0.3 * i), fa.row(i), 0.0)
        }
        // broadcasting a single quaternion / vector against a series
        val one = a.row(0)
        val rb = Quat.rotate(one, v)
        val mb = Quat.mul(a, one)
        val mb2 = Quat.mul(one, a)
        for (i in 0 until 6) {
            assertVec(Quat.rotate(one, v.row(i)), rb.row(i), 0.0)
            assertVec(Quat.mul(a.row(i), one), mb.row(i), 0.0)
            assertVec(Quat.mul(one, a.row(i)), mb2.row(i), 0.0)
        }
        val rs = Quat.rotate(a, v.row(0))
        for (i in 0 until 6) assertVec(Quat.rotate(a.row(i), v.row(0)), rs.row(i), 0.0)
    }

    @Test
    fun knownValues() {
        // Hamilton: i * j = k
        assertVec(doubleArrayOf(0.0, 0.0, 0.0, 1.0),
            Quat.mul(doubleArrayOf(0.0, 1.0, 0.0, 0.0), doubleArrayOf(0.0, 0.0, 1.0, 0.0)), 1e-15)
        assertVec(doubleArrayOf(1.0, -2.0, -3.0, -4.0), Quat.conj(doubleArrayOf(1.0, 2.0, 3.0, 4.0)), 0.0)
        assertEquals(PI / 2, Quat.angleBetween(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, 2.0, 0.0)), 1e-15)
        // 90 degrees about z: [[0,-1,0],[1,0,0],[0,0,1]]
        val m = Quat.toMatrix(Quat.fromAxisAngle(doubleArrayOf(0.0, 0.0, 5.0), PI / 2))
        assertVec(doubleArrayOf(0.0, -1.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0), m, 1e-15)
        // zero rotation vector does not divide by zero: k = 0.5
        assertVec(doubleArrayOf(1.0, 0.0, 0.0, 0.0), Quat.integrate(doubleArrayOf(1.0, 0.0, 0.0, 0.0), DoubleArray(3), 0.01), 1e-15)
    }
}
