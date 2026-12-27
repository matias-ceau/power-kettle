package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Port of `tests/test_calibration.py`. The Python tests use the session simulator; here the
 * session is built directly: noise-free gravity along a known tilted `upS` (box normal = sensor
 * z), a constant gyro bias, and a swing of changing acceleration and rotation between two rests.
 */
class CalibrationTest {
    private val bell = BellProfile()
    private val fs = 400.0

    private class Truth(val upS: DoubleArray, val outS: DoubleArray, val gyroBias: DoubleArray, val fs: Double)

    private fun unit(v: DoubleArray): DoubleArray {
        val n = sqrt(v.sumOf { it * it })
        return DoubleArray(v.size) { v[it] / n }
    }

    private val truthUp = unit(doubleArrayOf(0.02, 1.0, 0.05))
    private val truthOut = run {
        val z = doubleArrayOf(0.0, 0.0, 1.0)
        val d = truthUp[2]
        unit(DoubleArray(3) { z[it] - d * truthUp[it] })
    }
    private val truthBias = doubleArrayOf(0.012, -0.02, 0.008)

    /** Segments of `seconds` each: true = rest, false = swing. */
    private fun session(vararg segments: Pair<Boolean, Int>): ImuData {
        val n = segments.sumOf { it.second } * fs.toInt()
        val acc = Mat(n, 3)
        val gyro = Mat(n, 3)
        var i = 0
        for ((rest, seconds) in segments) {
            for (s in 0 until seconds * fs.toInt()) {
                val t = i / fs
                for (j in 0 until 3) {
                    var a = G * truthUp[j]
                    var w = truthBias[j]
                    if (!rest) {
                        a += (3.0 + j) * sin(2 * PI * (1.3 + 0.2 * j) * t)
                        w += (1.5 + j) * sin(2 * PI * (0.9 + 0.3 * j) * t + j)
                    }
                    acc[i, j] = a
                    gyro[i, j] = w
                }
                i++
            }
        }
        return ImuData(DoubleArray(n) { it / fs }, acc, gyro, BooleanArray(n) { true }, BooleanArray(n), fs, 0L)
    }

    private val rsr = arrayOf(true to 3, false to 3, true to 3)

    private fun scaled(imu: ImuData, factor: Double) = ImuData(
        imu.t, Mat(imu.acc.rows, 3, DoubleArray(imu.acc.data.size) { imu.acc.data[it] * factor }),
        imu.gyro, imu.valid, imu.saturated, imu.fs, imu.firstIndex)

    private fun dot(a: DoubleArray, b: DoubleArray) = a.indices.sumOf { a[it] * b[it] }
    private fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
        a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

    private fun assertVec(expected: DoubleArray, actual: DoubleArray, tol: Double, what: String = "") {
        for (j in expected.indices) {
            assertTrue(abs(expected[j] - actual[j]) <= tol, "$what [$j]: expected ${expected[j]}, got ${actual[j]}")
        }
    }

    @Test
    fun stillWindowIsFirstRest() {
        val imu = session(*rsr)
        val win = findStillWindow(imu, CalibrationConfig())
        assertEquals(0, win.first)
        assertTrue((win.last + 1 - win.first) / imu.fs >= 2.0)
        assertTrue(win.last + 1 <= (3.05 * fs).toInt()) // inside the first rest
    }

    @Test
    fun calibrationMatchesTruth() {
        val imu = session(*rsr)
        val cal = calibrate(imu, bell)
        assertTrue(Quat.angleBetween(cal.upS, truthUp) < Math.toRadians(1.0))
        assertTrue(Quat.angleBetween(cal.outS, truthOut) < Math.toRadians(1.0))
        assertVec(truthBias, cal.gyroBias, 0.003, "gyro bias")
        assertEquals(1.0, sqrt(dot(cal.upS, cal.upS)), 1e-9)
        assertEquals(1.0, sqrt(dot(cal.outS, cal.outS)), 1e-9)
        assertTrue(abs(dot(cal.upS, cal.outS)) < 1e-9)
        assertEquals(G, cal.gMeasured, 0.01 * G)
        assertEquals(emptyList(), cal.warnings)
        assertEquals(findStillWindow(imu, CalibrationConfig()), cal.still)
    }

    @Test
    fun leverArmInBellFrame() {
        val cal = calibrate(session(*rsr), bell)
        // bell axes (out, lateral = up x out, up) as columns give R_sb; R_sb^T lever_s = lever_bell
        val lateral = cross(cal.upS, cal.outS)
        val inBell = doubleArrayOf(dot(cal.outS, cal.leverArmS), dot(lateral, cal.leverArmS), dot(cal.upS, cal.leverArmS))
        assertVec(bell.leverArmBellM(), inBell, 1e-9, "lever in bell frame")
    }

    @Test
    fun initialOrientation() {
        val cal = calibrate(session(*rsr), bell)
        assertEquals(1.0, sqrt(dot(cal.q0, cal.q0)), 1e-9)
        assertVec(doubleArrayOf(0.0, 0.0, 1.0), Quat.rotate(cal.q0, cal.upS), 1e-9, "up")
        assertVec(doubleArrayOf(-1.0, 0.0, 0.0), Quat.rotate(cal.q0, cal.outS), 1e-9, "out")
        // world frame is right-handed: sensor lateral (up x out) maps to world -y
        assertVec(doubleArrayOf(0.0, -1.0, 0.0), Quat.rotate(cal.q0, cross(cal.upS, cal.outS)), 1e-9, "lateral")
    }

    @Test
    fun otherNormalAxisAndSign() {
        val cfg = CalibrationConfig(normalAxis = 0, normalSign = -1)
        val cal = calibrate(session(true to 3), bell, cfg)
        // outward = -x projected off up (up has a small x component)
        val x = doubleArrayOf(-1.0, 0.0, 0.0)
        val d = dot(x, truthUp)
        assertVec(unit(DoubleArray(3) { x[it] - d * truthUp[it] }), cal.outS, 1e-9, "out")
    }

    @Test
    fun midSwingRecordingHasNoStillWindow() {
        val imu = session(false to 3)
        val e = assertFailsWith<CalibrationError> { findStillWindow(imu, CalibrationConfig()) }
        assertContains(e.message!!, "no still window of 2.0 s found")
        assertEquals(
            "no still window of 2.0 s found (gyro steady within 0.05 rad/s and below 0.2 rad/s, acc steady " +
                "within 3 %): start the recording with the bell standing still on the floor", e.message)
        assertFailsWith<CalibrationError> { calibrate(imu, bell) }
    }

    /** [imu] with [offset] (rad/s per axis) added to the gyro. */
    private fun offset(imu: ImuData, offset: DoubleArray) = ImuData(
        imu.t, imu.acc, Mat(imu.gyro.rows, 3, DoubleArray(imu.gyro.data.size) { imu.gyro.data[it] + offset[it % 3] }),
        imu.valid, imu.saturated, imu.fs, imu.firstIndex)

    @Test
    fun gyroOffsetIsCalibratedNotRejected() {
        val imu = session(*rsr)
        for (dps in listOf(3.0, 5.0)) {
            val w = Math.toRadians(dps)
            for (o in listOf(doubleArrayOf(w, 0.0, 0.0), doubleArrayOf(0.0, -w, 0.0), doubleArrayOf(w, w, w))) {
                val cal = calibrate(offset(imu, o), bell)
                assertEquals(findStillWindow(imu), cal.still, "$dps deg/s")
                assertVec(DoubleArray(3) { truthBias[it] + o[it] }, cal.gyroBias, 0.003, "$dps deg/s")
            }
        }
    }

    @Test
    fun steadyRotationIsNotStill() {
        val rest = session(true to 3)
        // faster than any offset (about the vertical, where gravity shows nothing)
        assertFailsWith<CalibrationError> { findStillWindow(offset(rest, DoubleArray(3) { 0.3 * truthUp[it] })) }
        // as slow as an offset, but gravity turns with it: 0.1 rad/s about the horizontal sensor z
        val acc = Mat(rest.acc.rows, 3)
        for (i in 0 until acc.rows) {
            acc[i, 0] = G * sin(0.1 * rest.t[i])
            acc[i, 1] = G * sqrt(1 - sin(0.1 * rest.t[i]) * sin(0.1 * rest.t[i]))
        }
        val turning = ImuData(rest.t, acc, rest.gyro, rest.valid, rest.saturated, rest.fs, 0L)
        assertFailsWith<CalibrationError> { findStillWindow(offset(turning, doubleArrayOf(0.0, 0.0, 0.1))) }
    }

    @Test
    fun gapsBreakStillWindow() {
        val imu = session(*rsr)
        val n = (2.5 * imu.fs).toInt()
        val valid = imu.valid.copyOf()
        valid[n / 2] = false
        val broken = ImuData(imu.t, imu.acc, imu.gyro, valid, imu.saturated, imu.fs, imu.firstIndex)
        assertTrue(findStillWindow(broken, CalibrationConfig()).first > n / 2)
    }

    @Test
    fun wrongScaleWarnsOnce() {
        val imu = session(*rsr)
        val cal = calibrate(scaled(imu, 1.05), bell) // auto-detected window: stillness is scale-free
        assertEquals(1, cal.warnings.size)
        assertTrue(cal.warnings[0].startsWith("accelerometer magnitude off by"))
        assertContains(cal.warnings[0], "5.0 %")
        assertEquals(findStillWindow(imu, CalibrationConfig()), cal.still)
    }

    @Test
    fun grossScaleErrorIsAnError() {
        val e = assertFailsWith<CalibrationError> { calibrate(scaled(session(*rsr), 1.2), bell) }
        assertTrue(Regex("still but .* off g").containsMatchIn(e.message!!), e.message)
    }

    @Test
    fun windowWithSteadyButChangingMagnitudeIsNotStill() {
        val imu = session(*rsr)
        val acc = imu.acc.copy()
        val half = acc.rows / 2
        for (i in 0 until half) {
            val f = 1.0 + 0.2 * i / (half - 1) // ramps 20 %
            for (j in 0 until 3) acc[i, j] = acc[i, j] * f
        }
        val ramped = ImuData(imu.t, acc, imu.gyro, imu.valid, imu.saturated, imu.fs, imu.firstIndex)
        assertTrue(findStillWindow(ramped, CalibrationConfig()).first > 0)
    }

    @Test
    fun explicitWindowIsUsed() {
        val cal = calibrate(session(*rsr), bell, window = 100 until 600)
        assertEquals(100 until 600, cal.still)
    }

    @Test
    fun explicitWindowWithoutValidSamplesIsAnError() {
        val imu = session(*rsr)
        val valid = BooleanArray(imu.valid.size)
        val none = ImuData(imu.t, imu.acc, imu.gyro, valid, imu.saturated, imu.fs, imu.firstIndex)
        val e = assertFailsWith<CalibrationError> { calibrate(none, bell, window = 0 until 100) }
        assertEquals("calibration window holds no valid samples", e.message)
    }

    @Test
    fun uprightnessIsChecked() {
        // gravity along the box normal (sensor z): outward axis undefined
        val n = 1000
        val acc = Mat(n, 3).also { for (i in 0 until n) it[i, 2] = G }
        val imu = ImuData(DoubleArray(n) { it / fs }, acc, Mat(n, 3), BooleanArray(n) { true }, BooleanArray(n), fs, 0L)
        val e = assertFailsWith<CalibrationError> { calibrate(imu, bell) }
        assertContains(e.message!!, "parallel to gravity")
    }

    @Test
    fun tinyRunsThrowCalibrationError() {
        val full = session(true to 1)
        for (n in intArrayOf(0, 1, 10)) {
            val imu = ImuData(full.t.copyOf(n), full.acc.slice(0, n), full.gyro.slice(0, n),
                full.valid.copyOf(n), full.saturated.copyOf(n), full.fs, 0L)
            assertFailsWith<CalibrationError>("$n samples") { findStillWindow(imu) }
            assertFailsWith<CalibrationError>("$n samples") { calibrate(imu, bell) }
        }
        // an empty run as scaleRun gives it
        val empty = ImuData(DoubleArray(0), Mat(0, 3), Mat(0, 3), BooleanArray(0), BooleanArray(0), fs, 0L)
        assertFailsWith<CalibrationError> { calibrate(empty, bell) }
    }

    @Test
    fun correctAccScaleScalesAccOnly() {
        val imu = scaled(session(true to 3), 1.05)
        val cal = calibrate(imu, bell)
        val fixed = correctAccScale(imu, cal)
        val f = doubleArrayOf(fixed.acc[0, 0], fixed.acc[0, 1], fixed.acc[0, 2])
        assertEquals(G, sqrt(dot(f, f)), 1e-9)
        assertEquals(1.05 * G * truthUp[0], imu.acc[0, 0], 1e-12) // input untouched
        assertContentEquals(imu.gyro.data, fixed.gyro.data)
    }

    @Test
    fun withMountingTakesPriorMountingAndRebuildsQ0() {
        val prior = calibrate(session(*rsr), bell)
        val tilted = session(true to 3)
        val own = calibrate(tilted, bell)
        val mixed = withMounting(own, CalibrationOverride.withOut(prior, doubleArrayOf(1.0, 0.0, 0.0)))
        assertContentEquals(doubleArrayOf(1.0, 0.0, 0.0), mixed.outS)
        assertContentEquals(prior.upS, mixed.upS)
        assertContentEquals(prior.leverArmS, mixed.leverArmS)
        assertContentEquals(own.gyroBias, mixed.gyroBias)
        assertEquals(own.still, mixed.still)
        assertVec(doubleArrayOf(0.0, 0.0, 1.0), Quat.rotate(mixed.q0, own.upS), 1e-9, "up via q0")
    }

    @Test
    fun seededFromPriorLevelsOnFirstStaticRun() {
        val imu = session(*rsr)
        val prior = calibrate(imu, bell)
        val static = BooleanArray(imu.t.size) { it in 50 until 1000 }
        val seeded = seededFromPrior(imu, prior, static)
        assertEquals(50..50, seeded.still)
        assertEquals(emptyList(), seeded.warnings)
        assertVec(doubleArrayOf(0.0, 0.0, 1.0), Quat.rotate(seeded.q0, prior.upS), 1e-9, "up via q0")
        val none = seededFromPrior(imu, prior, BooleanArray(imu.t.size))
        assertEquals(0..0, none.still)
        assertContentEquals(prior.q0, none.q0)
    }
}

private object CalibrationOverride {
    fun withOut(c: Calibration, out: DoubleArray) = c.copy(outS = out)
}
