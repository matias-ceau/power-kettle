package org.powerkettle.analysis

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive

/**
 * Port of `tests/test_kinematics.py`. The simulator session ("Rest 3, Snatch 10 R, Rest 5") is the
 * oracle scenario `orientation_session` (a longer variant: rest, snatches, rest, swings, rest),
 * with the simulator's truth (`truth/acc.npy`, `truth/omega_w.npy`, `truth/forward_w.json`).
 */
class KinematicsTest {
    private val FLIP_RATE = 4.0

    private class Session(
        val imu: ImuData, val calib: Calibration, val q: Mat, val bias: Mat, val accTrue: Mat, val omegaTrue: Mat,
    )

    private val session: Session by lazy {
        val name = "orientation_session"
        val rec = toRecording(readRawLog(File(File(Oracle.dir, name), "run.pkraw").readBytes()))
        val imu = scaleRun(rec.runs[0])
        val calib = calibrate(imu, BellProfile())
        val o = estimateOrientation(imu, calib)
        val acc = Oracle.npy(name, "truth/acc.npy")
        val om = Oracle.npy(name, "truth/omega_w.npy")
        val fw = Oracle.json(name, "truth/forward_w.json").jsonArray.map { it.jsonPrimitive.double }
        // truth is in the simulator's world; the estimate's world has forward = +x: rotate about z
        val heading = atan2(fw[1], fw[0])
        val qz = Quat.fromAxisAngle(doubleArrayOf(0.0, 0.0, 1.0), -heading)
        Session(imu, calib, o.q, o.bias, Quat.rotate(qz, Mat(acc.shape[0], 3, acc.doubles)),
            Quat.rotate(qz, Mat(om.shape[0], 3, om.doubles)))
    }

    private fun rowFinite(m: Mat, i: Int) = m[i, 0].isFinite() && m[i, 1].isFinite() && m[i, 2].isFinite()
    private fun dist(a: Mat, b: Mat, i: Int): Double {
        var s = 0.0
        for (j in 0 until 3) s += (a[i, j] - b[i, j]).let { it * it }
        return sqrt(s)
    }

    // ---- savgol_derivative ----
    @Test
    fun savgolDerivativeOfSineInterior() {
        val dt = 0.0025
        val x = Mat(400, 1)
        for (i in 0 until 400) x[i, 0] = sin(2 * PI * i * dt)
        val d = savgolDerivative(x, dt)
        assertEquals(400, d.rows)
        var worst = 0.0
        for (i in 10 until 390) worst = maxOf(worst, abs(d[i, 0] - 2 * PI * cos(2 * PI * i * dt)))
        assertTrue(worst < 1e-3, "worst $worst")
    }

    @Test
    fun savgolDerivativeMulticolumnAndEdgesExactForCubic() {
        val dt = 0.01
        val x = Mat(50, 3)
        for (i in 0 until 50) {
            val t = i * dt
            x[i, 0] = t * t * t; x[i, 1] = 2 * t * t - t; x[i, 2] = 3.0
        }
        val d = savgolDerivative(x, dt)
        assertEquals(50, d.rows); assertEquals(3, d.cols)
        // a cubic is reproduced exactly by an order-3 fit; edges (shrunken window) are exact
        // wherever the shrunken window still supports order 3 (>= 4 points => half-width >= 2)
        for (i in 2 until 48) {
            val t = i * dt
            assertEquals(3 * t * t, d[i, 0], 1e-8)
            assertEquals(4 * t - 1, d[i, 1], 1e-8)
            assertEquals(0.0, d[i, 2], 1e-8)
        }
        assertTrue(d.data.all { it.isFinite() })
    }

    @Test
    fun savgolDerivativeNanPropagatesWithinWindowOnly() {
        val x = Mat(100, 1)
        for (i in 0 until 100) x[i, 0] = i / 99.0
        x[50, 0] = Double.NaN
        val d = savgolDerivative(x, 0.01)
        for (i in 0 until 100) {
            if (i in 45..55) assertTrue(d[i, 0].isNaN(), "row $i") else assertTrue(d[i, 0].isFinite(), "row $i")
        }
    }

    @Test
    fun savgolDerivativeShortInput() {
        val d = savgolDerivative(Mat(3, 3), 0.01)
        assertEquals(3, d.rows); assertEquals(3, d.cols)
        assertEquals(0, savgolDerivative(Mat(0, 3), 0.01).rows)
        // a single row: window of one sample, derivative 0
        assertEquals(0.0, savgolDerivative(Mat(1, 3), 0.01)[0, 1])
    }

    @Test
    fun savgolDerivativeRejectsEvenWindow() {
        kotlin.test.assertFailsWith<IllegalArgumentException> { savgolDerivative(Mat(20, 1), 0.01, window = 10) }
    }

    // ---- comAcceleration on the simulated session ----
    @Test
    fun shapesAndFnorm() {
        val s = session
        val k = comAcceleration(s.imu, s.q, s.calib, s.bias)
        val n = s.imu.t.size
        for (m in listOf(k.aCom, k.omegaW, k.alphaW)) { assertEquals(n, m.rows); assertEquals(3, m.cols) }
        assertEquals(n, k.fNorm.size)
        for (i in 0 until n) {
            val e = sqrt(s.imu.acc[i, 0].let { it * it } + s.imu.acc[i, 1].let { it * it } + s.imu.acc[i, 2].let { it * it })
            if (e.isNaN()) assertTrue(k.fNorm[i].isNaN()) else assertEquals(e, k.fNorm[i], 1e-12)
        }
    }

    @Test
    fun comAccelerationMatchesTruth() {
        val s = session
        val k = comAcceleration(s.imu, s.q, s.calib, s.bias)
        var ok = 0; var sum = 0.0
        for (i in 0 until s.imu.t.size) {
            if (!s.imu.valid[i] || !rowFinite(k.aCom, i)) continue
            val e = dist(k.aCom, s.accTrue, i)
            ok++; sum += e * e
        }
        assertTrue(ok.toDouble() / s.imu.t.size > 0.99)
        val rms = sqrt(sum / ok)
        assertTrue(rms < 0.3, "a_com RMS error $rms m/s^2")
    }

    @Test
    fun leverArmCorrectionMattersDuringFlips() {
        val s = session
        val full = comAcceleration(s.imu, s.q, s.calib, s.bias)
        val zero = comAcceleration(s.imu, s.q, s.calib.copy(leverArmS = DoubleArray(3)), s.bias)
        var n = 0; var sf = 0.0; var sz = 0.0
        for (i in 0 until s.imu.t.size) {
            val w = sqrt(s.omegaTrue[i, 0] * s.omegaTrue[i, 0] + s.omegaTrue[i, 1] * s.omegaTrue[i, 1] +
                s.omegaTrue[i, 2] * s.omegaTrue[i, 2])
            if (w <= FLIP_RATE || !s.imu.valid[i] || !rowFinite(zero.aCom, i)) continue
            n++
            sf += dist(full.aCom, s.accTrue, i).let { it * it }
            sz += dist(zero.aCom, s.accTrue, i).let { it * it }
        }
        assertTrue(n > 20, "flip samples $n")
        val eFull = sqrt(sf / n); val eZero = sqrt(sz / n)
        assertTrue(eZero > 2.0, "zero-lever error during flips $eZero m/s^2")
        assertTrue(eFull < eZero / 3, "full $eFull zero $eZero")
    }

    @Test
    fun restGivesZeroAcceleration() {
        val s = session
        val k = comAcceleration(s.imu, s.q, s.calib, s.bias)
        var worst = 0.0
        for (i in (0.5 * s.imu.fs).toInt() until (2.5 * s.imu.fs).toInt()) {
            for (j in 0 until 3) worst = maxOf(worst, abs(k.aCom[i, j]))
        }
        assertTrue(worst < 0.3, "worst $worst")
    }

    @Test
    fun defaultBiasIsCalibrationBias() {
        val s = session
        val n = s.imu.t.size
        val tiled = Mat(n, 3)
        for (i in 0 until n) tiled.setRow(i, s.calib.gyroBias)
        val a = comAcceleration(s.imu, s.q, s.calib)
        val b = comAcceleration(s.imu, s.q, s.calib, tiled)
        for (i in a.aCom.data.indices) {
            val x = a.aCom.data[i]; val y = b.aCom.data[i]
            assertTrue(x == y || (x.isNaN() && y.isNaN()) || abs(x - y) < 1e-9, "index $i: $x vs $y")
        }
    }

    // ---- hand-built ----
    @Test
    fun invalidSamplesGiveNanNotInventedValues() {
        val n = 200; val fs = 400.0
        val acc = Mat(n, 3); val gyro = Mat(n, 3)
        for (i in 0 until n) acc.setRow(i, doubleArrayOf(0.0, 0.0, G))
        val valid = BooleanArray(n) { true }
        valid[100] = false
        for (j in 0 until 3) { acc[120, j] = Double.NaN; gyro[140, j] = Double.NaN }
        val imu = ImuData(DoubleArray(n) { it / fs }, acc, gyro, valid, BooleanArray(n), fs, 0L)
        val calib = Calibration(DoubleArray(3), doubleArrayOf(0.0, 0.0, 1.0), doubleArrayOf(1.0, 0.0, 0.0),
            doubleArrayOf(0.0, 0.1, 0.0), doubleArrayOf(1.0, 0.0, 0.0, 0.0), 0..9, G)
        val q = Mat(n, 4)
        for (i in 0 until n) q.setRow(i, doubleArrayOf(1.0, 0.0, 0.0, 0.0))
        val k = comAcceleration(imu, q, calib, Mat(n, 3))
        for (i in intArrayOf(100, 120, 140)) for (j in 0 until 3) assertTrue(k.aCom[i, j].isNaN(), "row $i")
        for (i in 0 until 90) for (j in 0 until 3) assertEquals(0.0, k.aCom[i, j], 1e-9)
        for (i in 150 until n) assertTrue(rowFinite(k.aCom, i), "row $i")
        for (i in 0 until 90) assertTrue(rowFinite(k.aCom, i), "row $i")
    }

    @Test
    fun rejectsWrongQuaternionShape() {
        val s = session
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            comAcceleration(s.imu, Mat(3, 4), s.calib)
        }
    }
}
