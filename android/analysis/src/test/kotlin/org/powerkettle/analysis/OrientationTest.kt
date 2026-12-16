package org.powerkettle.analysis

import java.io.File
import java.util.Random
import kotlin.math.abs
import kotlin.math.atan2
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
 * Port of `tests/test_orientation.py`. The tests that used the simulator read its sessions from
 * oracle scenarios (`orientation_session`, `gap_swing`, `start_moving`) with the simulator's
 * orientation truth in `truth/`; the others build their `ImuData` by hand (the random noise of
 * `slow_rotation` comes from `java.util.Random`, not numpy's generator).
 */
class OrientationTest {
    private val Z = doubleArrayOf(0.0, 0.0, 1.0)
    private val IDENTITY = doubleArrayOf(1.0, 0.0, 0.0, 0.0)

    // ---- fixtures ----
    private class Session(
        val imu: ImuData, val calib: Calibration, val qTrue: Mat, val omegaW: Mat,
        val gyroBiasS: DoubleArray, val truthReps: List<IntArray>,
    )

    private fun session(name: String): Session {
        val rec = toRecording(readRawLog(File(File(Oracle.dir, name), "run.pkraw").readBytes()))
        val imu = scaleRun(rec.runs[0])
        val q = Oracle.npy(name, "truth/quat_ws.npy")
        val w = Oracle.npy(name, "truth/omega_w.npy")
        val bias = Oracle.json(name, "truth/gyro_bias_s.json").jsonArray.map { it.jsonPrimitive.double }
        val reps = Oracle.json(name, "truth.json").jsonObject["reps"]!!.jsonArray.map {
            val o = it.jsonObject
            intArrayOf(o["i_low"]!!.jsonPrimitive.int, o["i_top"]!!.jsonPrimitive.int)
        }
        return Session(imu, calibrate(imu, BellProfile()), Mat(q.shape[0], 4, q.doubles),
            Mat(w.shape[0], 3, w.doubles), bias.toDoubleArray(), reps)
    }

    private fun synthetic(
        n: Int, fs: Double = 400.0, acc: DoubleArray = doubleArrayOf(0.0, 0.0, G),
        gyro: DoubleArray = DoubleArray(3),
    ): ImuData {
        val a = Mat(n, 3); val g = Mat(n, 3)
        for (i in 0 until n) { a.setRow(i, acc); g.setRow(i, gyro) }
        return ImuData(DoubleArray(n) { it / fs }, a, g, BooleanArray(n) { true }, BooleanArray(n), fs, 0L)
    }

    private fun withGyro(imu: ImuData, gyro: Mat) =
        ImuData(imu.t, imu.acc, gyro, imu.valid, imu.saturated, imu.fs, imu.firstIndex)

    private fun typesCal(bias: DoubleArray, q0: DoubleArray) = Calibration(
        gyroBias = bias.copyOf(), upS = Z.copyOf(), outS = doubleArrayOf(1.0, 0.0, 0.0),
        leverArmS = DoubleArray(3), q0 = q0.copyOf(), still = 0 until 800, gMeasured = G)

    private fun tiltErrors(q: Mat, qTrue: Mat): DoubleArray =
        Quat.angleBetween(Quat.rotate(Quat.conj(q), Z), Quat.rotate(Quat.conj(qTrue), Z))

    private fun tiltErrors(q: Mat, qTrue: DoubleArray): DoubleArray =
        Quat.angleBetween(Quat.rotate(Quat.conj(q), Z), Quat.rotate(Quat.conj(qTrue), Z))

    private fun degrees(x: DoubleArray) = DoubleArray(x.size) { Math.toDegrees(x[it]) }

    private fun assertRowsNear(q: Mat, from: Int, until: Int, ref: DoubleArray, tol: Double, what: String) {
        for (i in from until until) for (j in 0 until q.cols) {
            assertTrue(abs(q[i, j] - ref[j]) <= tol, "$what: row $i col $j: ${q[i, j]} vs ${ref[j]}")
        }
    }

    private fun assertMatNear(a: Mat, b: Mat, tol: Double, what: String) {
        assertEquals(a.rows, b.rows); assertEquals(a.cols, b.cols)
        for (i in a.data.indices) assertTrue(abs(a.data[i] - b.data[i]) <= tol, "$what: element $i: ${a.data[i]} vs ${b.data[i]}")
    }

    private fun assertRowNear(expected: DoubleArray, actual: DoubleArray, tol: Double, what: String) {
        for (j in expected.indices) assertTrue(abs(expected[j] - actual[j]) <= tol, "$what[$j]: ${actual[j]} vs ${expected[j]}")
    }

    // ---- tilt error and working bias on the simulated session ----
    @Test
    fun tiltErrorUnder2Degrees() {
        val s = session("orientation_session")
        val q = estimateOrientation(s.imu, s.calib).q
        assertEquals(s.imu.t.size, q.rows)
        assertEquals(s.imu.t.size, s.qTrue.rows)
        val err = degrees(tiltErrors(q, s.qTrue))
        assertTrue(err.max() < 2.0, "max tilt error ${err.max()} deg")
    }

    @Test
    fun tiltErrorWithGyroBiasError() {
        val s = session("orientation_session")
        val bad = s.calib.copy(gyroBias = DoubleArray(3) { s.calib.gyroBias[it] + 0.005 })
        val err = degrees(tiltErrors(estimateOrientation(s.imu, bad).q, s.qTrue))
        assertTrue(err.max() < 3.0, "max tilt error ${err.max()} deg")
    }

    @Test
    fun biasReestimatedAfterLongRest() {
        val s = session("orientation_session")
        val bad = s.calib.copy(gyroBias = DoubleArray(3) { s.calib.gyroBias[it] + 0.005 })
        val r = estimateOrientation(s.imu, bad)
        assertEquals(s.imu.t.size, r.bias.rows)
        assertEquals(3, r.bias.cols)
        val fs = s.imu.fs
        // the first still window already re-estimates; after the Rest(10) it is within 0.002 of truth
        // (Rest(10) ends ~24.3 s; the swing set starts ~34.3 s)
        assertRowNear(s.gyroBiasS, r.bias.row((36 * fs).toInt()), 0.002, "bias after the rest")
        assertRowNear(s.gyroBiasS, r.bias.row(r.bias.rows - 1), 0.002, "bias at the end")
        // no long static window -> the calibration bias is kept
        val r2 = estimateOrientation(s.imu, bad, biasUpdateMinS = 1e6)
        for (i in 0 until r2.bias.rows) assertRowNear(bad.gyroBias, r2.bias.row(i), 1e-8, "kept bias $i")
        assertMatNear(r2.q, estimateOrientation(s.imu, bad, biasUpdateMinS = 1e6).q, 0.0, "q")
    }

    @Test
    fun midsessionBiasChangeIsAbsorbed() {
        val s = session("orientation_session")
        val start = (3.0 * s.imu.fs).toInt() // the snatch set starts
        val gyro = s.imu.gyro.copy()
        for (i in start until gyro.rows) for (j in 0 until 3) gyro[i, j] += 0.005
        val r = estimateOrientation(withGyro(s.imu, gyro), s.calib)
        val err = degrees(tiltErrors(r.q, s.qTrue))
        assertTrue(err.max() < 3.0, "max tilt error ${err.max()} deg")
        val newTrue = DoubleArray(3) { s.gyroBiasS[it] + 0.005 }
        assertRowNear(newTrue, r.bias.row((36 * s.imu.fs).toInt()), 0.002, "bias after Rest(10)")
        assertRowNear(s.gyroBiasS, r.bias.row(1), 0.002, "bias at the start")
    }

    @Test
    fun slowRotationWindowNotAbsorbedAsBias() {
        val fs = 400.0
        val rate = 0.1
        val rng = Random(3)
        val trueBias = doubleArrayOf(0.01, -0.02, 0.015)
        val counts = intArrayOf((3 * fs).toInt(), (2 * fs).toInt(), (5 * fs).toInt())
        val rates = doubleArrayOf(0.0, rate, 0.0)
        val accZ = doubleArrayOf(G, G, 2 * G) // last set: not static
        val n = counts.sum()
        val imu = synthetic(n)
        var i = 0
        for (k in counts.indices) repeat(counts[k]) {
            imu.acc[i, 2] = accZ[k]
            imu.gyro[i, 2] = rates[k]
            i++
        }
        for (r in 0 until n) for (j in 0 until 3) imu.gyro[r, j] += trueBias[j] + 0.005 * rng.nextGaussian()
        val cal = typesCal(trueBias, IDENTITY)
        val res = estimateOrientation(imu, cal)
        assertRowNear(trueBias, res.bias.row(n - 1), 0.002, "final bias")
        // total rotation about z is the true 0.1 rad/s x 2 s, not inflated by an absorbed bias
        val yaw = 2.0 * atan2(res.q[n - 1, 3], res.q[n - 1, 0])
        assertTrue(abs(yaw - rate * 2.0) < Math.toRadians(1.0), "yaw $yaw")
        // control: the std/jump checks are what protect it
        val loose = estimateOrientation(imu, cal, biasMaxStd = 1.0, biasMaxJump = 1.0)
        assertTrue(abs(loose.bias[n - 1, 2] - trueBias[2]) > 0.03)
    }

    @Test
    fun biasUpdateIgnoresInvalidSamples() {
        val n = 1600
        val imu = synthetic(n, gyro = doubleArrayOf(0.02, 0.0, 0.0))
        for (i in 100 until 200) { for (j in 0 until 3) imu.gyro[i, j] = Double.NaN; imu.valid[i] = false }
        // splits the run: [0,100) too short, [200,1600) is 3.5 s; non-finite gyro also ends a static run
        for (i in 1400 until 1420) for (j in 0 until 3) imu.gyro[i, j] = Double.NaN
        val res = estimateOrientation(imu, typesCal(DoubleArray(3), IDENTITY))
        assertRowNear(doubleArrayOf(0.02, 0.0, 0.0), res.bias.row(300), 1e-8, "bias[300]")
        assertRowNear(DoubleArray(3), res.bias.row(0), 1e-8, "bias[0]") // window before the gap lasts < 1 s
        assertTrue(res.q.data.all { it.isFinite() })
    }

    // ---- static mask ----
    @Test
    fun staticMaskRestVsMotion() {
        val s = session("orientation_session")
        val m = staticMask(s.imu)
        assertEquals(s.imu.t.size, m.size)
        val fs = s.imu.fs
        val n = m.size
        assertTrue((((0.5 * fs).toInt()) until (2.9 * fs).toInt()).all { m[it] }) // first rest
        assertTrue((n - (2.5 * fs).toInt() until n - (0.2 * fs).toInt()).all { m[it] }) // last rest
        // a sample flagged static is never one with large true angular rate
        var worst = 0.0
        for (i in 0 until n) if (m[i]) {
            val w = sqrt(s.omegaW[i, 0] * s.omegaW[i, 0] + s.omegaW[i, 1] * s.omegaW[i, 1] + s.omegaW[i, 2] * s.omegaW[i, 2])
            if (w > worst) worst = w
        }
        assertTrue(worst < 0.4, "worst true rate among static samples $worst")
    }

    @Test
    fun staticMaskNeedsHoldTime() {
        val imu = synthetic(400)
        for (i in 100 until 120) imu.acc.setRow(i, doubleArrayOf(0.0, 0.0, 2 * G)) // 50 ms excursion splits the run
        for (i in 300 until 340) imu.acc.setRow(i, doubleArrayOf(0.0, 0.0, 2 * G))
        var m = staticMask(imu)
        assertTrue((100 until 120).none { m[it] } && (300 until 340).none { m[it] })
        assertTrue((0 until 100).all { m[it] } && (120 until 300).all { m[it] } && (340 until 400).all { m[it] })
        // a short static island between motion is rejected (< 0.1 s = 40 samples)
        for (i in 0 until 400) imu.acc.setRow(i, doubleArrayOf(0.0, 0.0, 2 * G))
        for (i in 200 until 230) imu.acc.setRow(i, doubleArrayOf(0.0, 0.0, G))
        for (i in 300 until 350) imu.acc.setRow(i, doubleArrayOf(0.0, 0.0, G))
        m = staticMask(imu)
        assertTrue((200 until 230).none { m[it] })
        assertTrue((300 until 350).all { m[it] })
    }

    @Test
    fun staticMaskExcludesInvalidAndNan() {
        val imu = synthetic(400)
        for (i in 150 until 200) imu.valid[i] = false
        for (j in 0 until 3) { imu.gyro[300, j] = Double.NaN; imu.acc[300, j] = Double.NaN }
        val m = staticMask(imu)
        assertTrue((150 until 200).none { m[it] } && !m[300])
    }

    // ---- gravity correction ----
    @Test
    fun gravityCorrectionLevelsTiltWithoutInjectingYaw() {
        val n = 2000
        val tilt = Math.toRadians(10.0)
        // sensor tilted: world z in sensor frame is (sin t, 0, cos t); truth orientation qTrue
        val qTrue = Quat.fromAxisAngle(doubleArrayOf(0.0, 1.0, 0.0), -tilt)
        val f = Quat.rotate(Quat.conj(qTrue), Z).map { it * G }.toDoubleArray()
        val imu = synthetic(n, acc = f)
        val cal = typesCal(DoubleArray(3), Quat.fromAxisAngle(Z, 0.7)) // level but heading 0.7
        val q = estimateOrientation(imu, cal).q
        val err = tiltErrors(q, qTrue)
        assertEquals(10.0, Math.toDegrees(err[0]), 0.01)
        assertTrue(Math.toDegrees(err[n - 1]) < 0.1) // converged in 5 s at 2 rad/s gain
        // world-frame correction rotation q_end (x) conj(q_start) is about a horizontal axis
        val d = Quat.mul(q.row(n - 1), Quat.conj(q.row(0)))
        assertTrue(abs(d[3]) < 1e-9)
        // and it is monotone towards the measurement
        for (i in 1 until n) assertTrue(err[i] - err[i - 1] < 1e-9, "not monotone at $i")
    }

    @Test
    fun gravityCorrectionOnlyWhereStatic() {
        val n = 1600
        val tilt = Math.toRadians(10.0)
        val qTrue = Quat.fromAxisAngle(doubleArrayOf(0.0, 1.0, 0.0), -tilt)
        val f = Quat.rotate(Quat.conj(qTrue), Z).map { it * G }.toDoubleArray()
        val imu = synthetic(n, acc = f)
        for (i in 400 until 800) for (j in 0 until 3) imu.acc[i, j] *= 2.0 // accelerating: not static
        val q = estimateOrientation(imu, typesCal(DoubleArray(3), Quat.fromAxisAngle(Z, 0.0))).q
        assertRowNear(q.row(400), q.row(799), 1e-12, "no gyro, no correction")
        val err = tiltErrors(q, qTrue)
        assertTrue(err[1199] < err[799])
    }

    // ---- gaps, integration ----
    @Test
    fun invalidSamplesHoldOrientation() {
        val n = 1000
        val imu = synthetic(n, gyro = doubleArrayOf(0.0, 0.0, 1.0), acc = doubleArrayOf(0.0, 0.0, 3 * G)) // rotating, never static
        for (i in 300 until 400) imu.valid[i] = false
        for (j in 0 until 3) imu.gyro[350, j] = Double.NaN
        val q = estimateOrientation(imu, typesCal(DoubleArray(3), IDENTITY)).q
        assertTrue(q.data.all { it.isFinite() })
        assertRowsNear(q, 299, 400, q.row(299), 1e-8, "held")
        assertRowNear(q.row(399), q.row(400), 1e-8, "the step out of the gap touches an invalid sample")
        assertTrue((0 until 4).any { abs(q[401, it] - q[400, it]) > 1e-8 })
    }

    @Test
    fun integrationExactAndBiasRemoved() {
        val n = 4001
        val imu = synthetic(n, gyro = doubleArrayOf(0.3, -0.2, 0.9), acc = doubleArrayOf(0.0, 0.0, 3 * G))
        val bias = doubleArrayOf(0.01, 0.02, -0.03)
        for (i in 0 until n) for (j in 0 until 3) imu.gyro[i, j] += bias[j]
        val q = estimateOrientation(imu, typesCal(bias, IDENTITY)).q
        val w = doubleArrayOf(0.3, -0.2, 0.9)
        val tEnd = (n - 1) / imu.fs
        val expect = Quat.fromAxisAngle(w, sqrt(w.sumOf { it * it }) * tEnd)
        val x = doubleArrayOf(1.0, 0.0, 0.0)
        assertTrue(Quat.angleBetween(Quat.rotate(q.row(n - 1), x), Quat.rotate(expect, x)) < 1e-9)
        for (i in 0 until n) assertEquals(1.0, sqrt((0 until 4).sumOf { q[i, it] * q[i, it] }), 1e-8)
    }

    @Test
    fun midpointRuleOnChangingRate() {
        val n = 801
        val imu = synthetic(n, acc = doubleArrayOf(0.0, 0.0, 3 * G))
        for (i in 0 until n) imu.gyro[i, 0] = 4.0 * i / (n - 1) // linear ramp: trapezoid is exact
        val q = estimateOrientation(imu, typesCal(DoubleArray(3), IDENTITY)).q
        val total = 0.5 * 4.0 * (n - 1) / imu.fs
        val y = doubleArrayOf(0.0, 1.0, 0.0)
        assertTrue(Quat.angleBetween(Quat.rotate(q.row(n - 1), y),
            Quat.rotate(Quat.fromAxisAngle(doubleArrayOf(1.0, 0.0, 0.0), total), y)) < 1e-9)
    }

    @Test
    fun longSessionRuntime() {
        val n = 240_000 // a ten-minute session
        val rng = Random(1)
        val imu = synthetic(n)
        for (i in 0 until n) for (j in 0 until 3) imu.gyro[i, j] = rng.nextGaussian() * 0.05
        for (i in 0 until n step 2000) for (j in 0 until 3) imu.gyro[i, j] += 5.0
        for (i in 100_000 until 140_000) for (j in 0 until 3) imu.acc[i, j] *= 2.0 // long non-static stretch
        val cal = typesCal(DoubleArray(3), IDENTITY)
        val t0 = System.nanoTime()
        val q = estimateOrientation(imu, cal).q
        assertTrue((System.nanoTime() - t0) / 1e9 < 10.0)
        assertTrue(q.data.all { it.isFinite() })
    }

    @Test
    fun shortGapMidSwingBridged() {
        // A 40-sample BLE gap in mid-swing: the gyro is interpolated across it for integration, so
        // the tilt after the gap stays < 2 deg from truth (holding the rotation instead leaves a
        // large error until the next rest). The gap samples stay invalid.
        val s = session("gap_swing")
        val tr = s.truthReps[2]
        val i0 = (tr[0] + tr[1]) / 2
        assertTrue((i0 until i0 + 40).none { s.imu.valid[it] })
        val n = s.imu.t.size
        assertEquals(n, s.qTrue.rows)
        val after = s.qTrue.slice(i0 + 42, n)
        val err = degrees(tiltErrors(estimateOrientation(s.imu, s.calib).q.slice(i0 + 42, n), after))
        assertTrue(err.max() < 2.0, "max tilt error after the gap ${err.max()} deg")
        val held = estimateOrientation(s.imu, s.calib, gapInterpMaxS = 0.0).q.slice(i0 + 42, n)
        assertTrue(degrees(tiltErrors(held, after)).max() > 10.0)
    }

    private fun gapBridgeCase(nBad: Int, bridged: Boolean) {
        // Bridged when the valid samples either side lie <= 0.25 s apart ((nBad + 1) / fs); a rate
        // ramp is reproduced exactly across a bridged gap. A longer gap holds the orientation.
        val n = 1000
        val imu = synthetic(n, acc = doubleArrayOf(0.0, 0.0, 3 * G)) // never static
        for (i in 0 until n) imu.gyro[i, 2] = 4.0 * i / (n - 1)
        val ref = estimateOrientation(imu, typesCal(DoubleArray(3), IDENTITY)).q
        for (i in 300 until 300 + nBad) { imu.valid[i] = false; for (j in 0 until 3) imu.gyro[i, j] = Double.NaN }
        val q = estimateOrientation(imu, typesCal(DoubleArray(3), IDENTITY)).q
        assertTrue((300 until 300 + nBad).none { imu.valid[it] }) // the input is not modified
        if (bridged) assertMatNear(q, ref, 1e-9, "bridged ramp") else assertRowsNear(q, 299, 300 + nBad, q.row(299), 1e-8, "held")
    }

    @Test fun gapOf99SamplesIsBridged() = gapBridgeCase(99, true)

    @Test fun gapOf100SamplesIsNot() = gapBridgeCase(100, false)

    @Test
    fun samplesBeforeCalibrationIntegratedBackwards() {
        // The recording starts moving: the first still window follows a swing set. The samples
        // before it are integrated backwards from it (gyro, and the static correction where
        // static), so their tilt is right too.
        val s = session("start_moving")
        val s0 = s.calib.still.first
        assertTrue(s0 > 3 * s.imu.fs)
        val q = estimateOrientation(s.imu, s.calib).q
        val err = degrees(tiltErrors(q, s.qTrue))
        assertTrue(err.take(s0).max() < 2.0, "max tilt error before calibration ${err.take(s0).max()} deg")
        assertTrue(err.max() < 2.0)
    }

    @Test
    fun backwardIntegrationExact() {
        // Constant rate, calibration window at the end: the start is q0 rotated back exactly.
        val n = 2001
        val w = doubleArrayOf(0.3, -0.2, 0.9)
        val imu = synthetic(n, gyro = w, acc = doubleArrayOf(0.0, 0.0, 3 * G)) // never static
        val cal = typesCal(DoubleArray(3), IDENTITY).copy(still = (n - 1)..(n - 1))
        val q = estimateOrientation(imu, cal).q
        val expect = Quat.conj(Quat.fromAxisAngle(w, sqrt(w.sumOf { it * it }) * (n - 1) / imu.fs))
        val x = doubleArrayOf(1.0, 0.0, 0.0)
        assertTrue(Quat.angleBetween(Quat.rotate(q.row(0), x), Quat.rotate(expect, x)) < 1e-9)
        assertRowNear(IDENTITY, q.row(n - 1), 1e-8, "q at the window")
    }

    // ---- additions: the helpers and edge cases the Python tests reach only indirectly ----
    @Test
    fun runsOfAMask() {
        val (a, b) = runs(booleanArrayOf(true, true, false, false, true, false, true))
        assertEquals(listOf(0, 4, 6), a.toList())
        assertEquals(listOf(2, 5, 7), b.toList())
        val (c, d) = runs(BooleanArray(0))
        assertEquals(0, c.size + d.size)
        val (e, f) = runs(booleanArrayOf(false, false))
        assertEquals(0, e.size + f.size)
    }

    @Test
    fun oneSampleRunGivesQ0AndTheCalibrationBias() {
        val bias = doubleArrayOf(0.01, 0.02, 0.03)
        val r = estimateOrientation(synthetic(1), typesCal(bias, doubleArrayOf(2.0, 0.0, 0.0, 0.0)).copy(still = 0..0))
        assertRowNear(IDENTITY, r.q.row(0), 1e-15, "q0")
        assertRowNear(bias, r.bias.row(0), 0.0, "bias")
        assertEquals(0, estimateOrientation(synthetic(0), typesCal(bias, IDENTITY)).q.rows)
    }

    // Reference values from the Python `gap_regions` / `estimate_orientation(resets=...)` on this input.
    private fun gapInput(): Pair<ImuData, Calibration> {
        val imu = synthetic(1000, gyro = doubleArrayOf(0.1, -0.05, 0.08))
        for (i in 0 until 1000) imu.acc.setRow(i, doubleArrayOf(0.02 * G, 0.05 * G, G))
        for (i in 250 until 350) imu.acc.setRow(i, doubleArrayOf(0.0, 0.0, 3 * G))
        for (i in 550 until 620) imu.acc.setRow(i, doubleArrayOf(0.0, 0.0, 3 * G))
        for (i in 100 until 200) imu.valid[i] = false // 100 samples: not bridged
        for (i in 400 until 460) imu.valid[i] = false // 60 samples: bridged
        for (i in 700 until 800) imu.valid[i] = false
        return imu to typesCal(DoubleArray(3), IDENTITY).copy(still = 500 until 540)
    }

    @Test
    fun gapRegionsMatchPython() {
        val (imu, _) = gapInput()
        val st = staticMask(imu)
        assertEquals(listOf(Triple(99, 100, 100), Triple(800, 800, 800)), gapRegions(imu, 500, st))
        assertEquals(listOf(Triple(200, 200, 200), Triple(800, 800, 800)), gapRegions(imu, 0, st))
        assertEquals(listOf(Triple(99, 100, 100), Triple(699, 700, 700)), gapRegions(imu, 1000, st))
        assertEquals(emptyList(), gapRegions(imu, 500, st, 0.5))
    }

    @Test
    fun resetsReplaceTheIntegratedOrientation() {
        val (imu, cal) = gapInput()
        val resets = mapOf(
            450 to doubleArrayOf(0.5, 0.5, 0.5, 0.5), 650 to doubleArrayOf(0.0, 0.0, 0.0, 2.0),
            50 to doubleArrayOf(1.0, 1.0, 0.0, 0.0))
        val q = estimateOrientation(imu, cal, resets = resets).q
        val expected = mapOf(
            0 to doubleArrayOf(0.8188820577990144, 0.573955566811221, 0.0026413316519828755, 0.00045399159274265357),
            49 to doubleArrayOf(0.7098772406020527, 0.7043254211339433, 6.068240959735582e-05, 2.7154266696837836e-05),
            50 to doubleArrayOf(0.7071067811865475, 0.7071067811865475, 0.0, 0.0),
            51 to doubleArrayOf(0.6678159548627998, 0.23941093238017208, 0.2608926441301841, 0.6547054941928506),
            150 to doubleArrayOf(0.6377764010194416, 0.3034449396383125, 0.32712575148491635, 0.6278146013163586),
            399 to doubleArrayOf(0.5059590952916655, 0.4908043141797783, 0.4989821349079395, 0.5041164033404106),
            450 to doubleArrayOf(0.5, 0.5, 0.5, 0.5),
            451 to doubleArrayOf(0.999986887311514, -0.0011049219132868396, 0.0010111864273846531, -0.004897127178675291),
            499 to doubleArrayOf(0.9999999949253267, 4.994016737492161e-07, 1.2223313543625897e-05, -9.999844135009476e-05),
            500 to doubleArrayOf(1.0, 0.0, 0.0, 0.0),
            650 to doubleArrayOf(0.0, 0.0, 0.0, 1.0),
            651 to doubleArrayOf(-9.999843389166187e-05, 0.00011212681283301517, 0.0002492593469637132, 0.9999999576488338),
            700 to doubleArrayOf(-0.00489616710957572, 0.004881465282039266, 0.010857210536190504, 0.9999171564803297),
            999 to doubleArrayOf(-0.024712685404279372, 0.015783959400068732, 0.03556273131705269, 0.9989371561549992),
        )
        for ((i, e) in expected) for (j in 0 until 4) Oracle.assertClose(e[j], q[i, j], "q[$i][$j]")
        val plain = estimateOrientation(imu, cal).q
        assertRowNear(doubleArrayOf(0.999153666709388, -0.008509532137692852, 0.005922163209453378, -0.039805353244296994), plain.row(0), 1e-9, "plain q[0]")
        assertRowNear(doubleArrayOf(0.9981332039547547, 0.04258511026131851, -0.01861687708784946, 0.03962357170351526), plain.row(999), 1e-9, "plain q[999]")
    }
}
