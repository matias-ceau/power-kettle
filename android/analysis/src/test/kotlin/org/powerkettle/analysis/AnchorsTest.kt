package org.powerkettle.analysis

import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Timeout

/**
 * Port of `tests/test_anchors.py`. The simulator sessions come from oracle scenarios
 * (`anchors_main` = the Python `MAIN`, `hold_after_snatch`, `lie_on_side`, `tremor_free_hold`,
 * `parked_yaw`, `tremor_mount_*`; `swings` for the backswing-apex gap tests and
 * `hold_after_snatch` for the hand-held lockout test, whose Python sessions differ only in the
 * number of reps / the hold length) with the simulator's anchors in `truth/anchor_windows.json`
 * and θ in `truth/theta.npy`; each runs the Kotlin chain (calibrate, orientation, kinematics,
 * anchors) as the Python `pipeline` helper does. The other tests build their inputs by hand.
 */
class AnchorsTest {
    private class TruthRep(val iLow: Int, val iTop: Int, val iTopEnd: Int, val iEnd: Int, val kind: String)

    /** (i0, i1 inclusive, kind) of a truth anchor. */
    private data class Win(val i0: Int, val i1: Int, val kind: String)

    private class Session(
        val imu: ImuData, val calib: Calibration, val q: Mat, val kin: Kinematics, val anchors: List<Anchor>,
        val windows: List<Win>, val reps: List<TruthRep>,
    )

    companion object {
        const val POINT_TOL = 12 // samples
        const val WINDOW_IOU = 0.8
        private val cache = HashMap<String, Session>()

        private fun loadImu(name: String): ImuData =
            scaleRun(toRecording(readRawLog(File(File(Oracle.dir, name), "run.pkraw").readBytes())).runs[0])

        private fun chain(imu: ImuData): Triple<Calibration, Mat, Kinematics> {
            val calib = calibrate(imu, BellProfile())
            val o = estimateOrientation(imu, calib)
            return Triple(calib, o.q, comAcceleration(imu, o.q, calib, o.bias))
        }

        private fun windowsOf(name: String) = Oracle.json(name, "truth/anchor_windows.json").jsonArray.map {
            val w = it.jsonArray
            Win(w[0].jsonPrimitive.int, w[1].jsonPrimitive.int, w[2].jsonPrimitive.content)
        }

        private fun repsOf(name: String) = Oracle.json(name, "truth.json").jsonObject["reps"]!!.jsonArray.map {
            val o = it.jsonObject
            TruthRep(o["i_low"]!!.jsonPrimitive.int, o["i_top"]!!.jsonPrimitive.int,
                o["i_top_end"]!!.jsonPrimitive.int, o["i_end"]!!.jsonPrimitive.int, o["kind"]!!.jsonPrimitive.content)
        }

        /** The Python `pipeline(moves)` on scenario [name] (cached: the sessions are not modified). */
        private fun session(name: String): Session = cache.getOrPut(name) {
            val imu = loadImu(name)
            val (calib, q, kin) = chain(imu)
            Session(imu, calib, q, kin, detectAnchors(imu, q, kin, calib), windowsOf(name), repsOf(name))
        }

        private fun iou(a0: Int, a1: Int, b0: Int, b1: Int): Double {
            val inter = minOf(a1, b1) - maxOf(a0, b0) + 1
            return maxOf(inter, 0).toDouble() / (maxOf(a1, b1) - minOf(a0, b0) + 1)
        }

        private fun matches(w: Win, det: Anchor): Boolean {
            if (w.kind != det.kind.label) return false
            if (w.kind == "rest" || w.kind == "top_lockout") return iou(w.i0, w.i1, det.i0, det.i1) >= WINDOW_IOU
            return abs(det.i0 - w.i0) <= POINT_TOL && det.i0 == det.i1
        }

        /** Every truth anchor matched by exactly one detection and every detection by one truth. */
        private fun assertOneToOne(truth: List<Win>, anchors: List<Anchor>) {
            val unmatchedTruth = truth.filter { w -> anchors.count { matches(w, it) } != 1 }
            val unmatchedDet = anchors.filter { a -> truth.count { matches(it, a) } != 1 }
            assertTrue(unmatchedTruth.isEmpty(), "truth anchors not matched once: ${unmatchedTruth.take(5)}")
            assertTrue(unmatchedDet.isEmpty(), "detections not matched once: ${unmatchedDet.take(5)}")
            assertEquals(truth.size, anchors.size)
        }

        private fun lowsOf(reps: List<TruthRep>) = (reps.map { it.iLow } + reps.map { it.iEnd }).toSortedSet().toList()

        private fun deg(rad: Double) = Math.toDegrees(rad)

        private fun norm(v: DoubleArray) = sqrt(v.sumOf { it * it })
    }

    // ------------------------------------------------------------------- main session
    @Test
    fun allTruthAnchorsMatchedOneToOne() {
        val s = session("anchors_main")
        assertEquals(s.anchors.sortedWith(compareBy({ it.i0 }, { it.i1 })), s.anchors)
        val kinds = s.anchors.map { it.kind }
        assertEquals(2 * 11 + 16, kinds.count { it == AnchorKind.LOW }) // n + 1 lows per set
        assertEquals(20, kinds.count { it == AnchorKind.TOP_LOCKOUT })
        assertEquals(15, kinds.count { it == AnchorKind.TOP_SWING })
        assertEquals(4, kinds.count { it == AnchorKind.REST })
        assertOneToOne(s.windows, s.anchors)
    }

    @Test
    fun pointAnchorTiming() {
        val s = session("anchors_main")
        for (kind in listOf(AnchorKind.LOW, AnchorKind.TOP_SWING)) {
            val t = s.windows.filter { it.kind == kind.label }.map { it.i0 }
            val d = s.anchors.filter { it.kind == kind }.map { it.i0 }
            assertEquals(t.size, d.size)
            assertTrue(t.indices.all { abs(d[it] - t[it]) <= POINT_TOL }, "$kind timing: $t vs $d")
        }
    }

    @Test
    fun setBoundariesInAnchorTerms() {
        val a = session("anchors_main").anchors
        for (k in 0 until a.size - 1) {
            val prev = a[k].kind
            val next = a[k + 1].kind
            if (prev == AnchorKind.REST) assertTrue(next == AnchorKind.LOW || next == AnchorKind.REST)
            if (next == AnchorKind.REST) assertTrue(prev == AnchorKind.LOW || prev == AnchorKind.REST)
            if (prev == AnchorKind.TOP_SWING || prev == AnchorKind.TOP_LOCKOUT) assertEquals(AnchorKind.LOW, next)
            assertTrue(!(prev == AnchorKind.LOW && next == AnchorKind.LOW),
                "two lows with no top between them at ${a[k].i0}, ${a[k + 1].i0}")
        }
    }

    @Test
    fun snatchMidPullMinimumNeverAnAnchor() {
        val s = session("anchors_main")
        val theta = Oracle.npy("anchors_main", "truth/theta.npy").doubles
        val snatches = s.reps.filter { it.kind == "snatch" }
        assertEquals(20, snatches.size)
        for (r in snatches) {
            for ((a, b) in listOf(r.iLow to r.iTop, r.iTopEnd to r.iEnd)) { // pull and drop
                var iMin = a
                for (i in a..b) if (theta[i] < theta[iMin]) iMin = i
                assertTrue(deg(theta[iMin]) < -25) // it is the mid-pull θ minimum
                val near = s.anchors.filter { it.i0 - 20 <= iMin && iMin <= it.i1 + 20 }
                assertTrue(near.isEmpty(), "anchor at the mid-pull minimum $iMin: $near")
            }
        }
    }

    @Test
    fun sagittalTiltMatchesSimulatorTheta() {
        val s = session("anchors_main")
        val truth = Oracle.npy("anchors_main", "truth/theta.npy").doubles
        val fwd = restForward(s.q, s.calib, Anchor(s.calib.still.first, s.calib.still.last, AnchorKind.REST))
        val theta = sagittalTilt(s.q, s.calib, fwd)
        assertEquals(truth.size, theta.size)
        val err = theta.indices.maxOf { deg(abs(theta[it] - truth[it])) }
        assertTrue(err < 2.0, "max θ error $err°")
    }

    @Test
    fun setForwardsPointForward() {
        val s = session("anchors_main")
        val fwds = setForwards(s.q, s.calib, s.anchors)
        assertEquals(3, fwds.size)
        for (f in fwds) {
            assertEquals(0.0, f[2])
            assertEquals(1.0, norm(f), 1e-12)
            assertTrue(deg(acos(f[0].coerceIn(-1.0, 1.0))) < 3.0)
        }
    }

    // ------------------------------------------------------------------- other sessions
    @Test
    fun holdAfterSnatchIsLockoutNotRest() {
        val s = session("hold_after_snatch")
        val last = s.reps.last()
        assertTrue((last.iTopEnd - last.iTop) / s.imu.fs > 5.0)
        val hold = s.anchors.filter { it.i0 <= last.iTop + 20 && it.i1 >= last.iTopEnd - 20 }
        assertEquals(1, hold.size)
        assertEquals(AnchorKind.TOP_LOCKOUT, hold[0].kind)
        assertOneToOne(s.windows, s.anchors)
    }

    @Test
    fun lieOnSideBetweenSetsIsRest() {
        val s = session("lie_on_side")
        val rests = s.windows.filter { it.kind == "rest" }
        assertEquals(3, rests.size)
        val lie = rests[1]
        assertTrue((lie.i1 - lie.i0) / s.imu.fs > 9.0)
        assertTrue(s.anchors.any { it.kind == AnchorKind.REST && iou(lie.i0, lie.i1, it.i0, it.i1) >= WINDOW_IOU })
        assertOneToOne(s.windows, s.anchors)
    }

    /**
     * A hold without tremor is static and quiet, so it is taken as a rest here (refineRests turns
     * it into a lockout). The bell is twisted 180° at lockout, so the forward read from that
     * "rest" points backwards; the lows on both sides must still be found.
     */
    @Test
    fun tremorFreeHoldIsRestAndLowsSurvive() {
        val s = session("tremor_free_hold")
        val last = s.reps.last()
        assertEquals(listOf("rest", "low", "top_lockout", "low", "top_lockout", "low", "rest", "low", "rest"),
            s.anchors.map { it.kind.label })
        val hold = s.anchors[6]
        assertTrue(iou(last.iTop, last.iTopEnd, hold.i0, hold.i1) >= WINDOW_IOU)
        val got = s.anchors.filter { it.kind == AnchorKind.LOW }
        val want = lowsOf(s.reps)
        assertEquals(want.size, got.size)
        for (k in got.indices) assertTrue(abs(got[k].i0 - want[k]) <= POINT_TOL)
    }

    /**
     * The tremor measure must not depend on how the box is mounted (at -30° the simulated tremor
     * is almost perpendicular to gravity, invisible in |f|).
     */
    @Test
    fun tremorRmsFloorRestVsHold() {
        for (name in listOf("tremor_mount_m30", "tremor_mount_0", "tremor_mount_30", "tremor_mount_90")) {
            val imu = loadImu(name)
            val rests = windowsOf(name).filter { it.kind == "rest" }
            assertEquals(2, rests.size, name)
            for (r in rests) {
                val rms = tremorRms(imu.acc.slice(r.i0, r.i1 + 1), imu.fs, 4.0 to 12.0)
                assertTrue(rms < 0.01, "$name rest $r: $rms") // half the threshold
            }
            val last = repsOf(name).last()
            val hold = tremorRms(imu.acc.slice(last.iTop, last.iTopEnd + 1), imu.fs, 4.0 to 12.0)
            assertTrue(hold > 0.05, "$name hold: $hold")
        }
    }

    @Test
    fun tremorRmsOfPureToneAnyDirection() {
        val fs = 400.0
        val n = 800
        for (axis in 0 until 3) { // gravity on z; a tone across gravity counts as much as along it
            val acc = Mat(n, 3)
            for (i in 0 until n) {
                val t = i / fs
                acc[i, 2] = G + 0.3 * t // slow trend, removed by the detrend
                acc[i, axis] += 0.1 * sin(2 * PI * 8.0 * t)
            }
            assertEquals(0.1 / sqrt(2.0), tremorRms(acc, fs, 4.0 to 12.0), 0.05 * 0.1 / sqrt(2.0))
            assertTrue(tremorRms(acc, fs, 20.0 to 40.0) < 0.005)
        }
    }

    /** A static window as long as a whole 30-minute session: the band power must not be quadratic in its length. */
    @Test
    @Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
    fun tremorRmsOfThirtyMinuteWindow() {
        val fs = 400.0
        val n = (30 * 60 * fs).toInt()
        val acc = Mat(n, 3)
        for (i in 0 until n) {
            acc[i, 2] = G
            acc[i, 0] = 0.1 * sin(2 * PI * 8.0 * i / fs)
        }
        assertEquals(0.1 / sqrt(2.0), tremorRms(acc, fs, 4.0 to 12.0), 0.01 * 0.1 / sqrt(2.0))
    }

    // ------------------------------------------------------------------- set forwards, by hand
    private fun syntheticCalib() = Calibration(DoubleArray(3), doubleArrayOf(0.0, 0.0, 1.0),
        doubleArrayOf(-1.0, 0.0, 0.0), DoubleArray(3), doubleArrayOf(1.0, 0.0, 0.0, 0.0), 0 until 10, G)

    private fun yaw(deg: Double): DoubleArray {
        val a = Math.toRadians(deg) / 2
        return doubleArrayOf(cos(a), 0.0, 0.0, sin(a))
    }

    private fun identityQuats(n: Int) = Mat(n, 4).also { for (i in 0 until n) it[i, 0] = 1.0 }

    private fun setRows(q: Mat, from: Int, until: Int, v: DoubleArray) { for (i in from until until) q.setRow(i, v) }

    private fun assertVec(expected: DoubleArray, actual: DoubleArray, tol: Double = 1e-8) {
        for (j in expected.indices) assertEquals(expected[j], actual[j], tol, "component $j of ${actual.toList()}")
    }

    private fun a(i0: Int, i1: Int, kind: AnchorKind) = Anchor(i0, i1, kind)

    /**
     * Sensor frame = world at calibration with outward = -x, so forward = +x. A later rest whose
     * outward axis is flipped (bell parked turned round, or a quiet lockout) keeps the previous
     * sign; one whose outward axis is vertical falls back to the previous forward.
     */
    @Test
    fun setForwardsSignContinuityAndDegenerateRest() {
        val calib = syntheticCalib()
        val q = identityQuats(100)
        setRows(q, 30, 40, yaw(170.0)) // rest 2: outward turned round
        setRows(q, 60, 70, doubleArrayOf(cos(PI / 4), 0.0, sin(PI / 4), 0.0)) // rest 3: 90° about y, outward vertical
        val anchors = listOf(a(0, 9, AnchorKind.REST), a(15, 15, AnchorKind.LOW), a(20, 20, AnchorKind.TOP_SWING),
            a(25, 25, AnchorKind.LOW), a(30, 39, AnchorKind.REST), a(45, 45, AnchorKind.LOW),
            a(60, 69, AnchorKind.REST), a(75, 75, AnchorKind.LOW))
        val (f1, f2, f3) = setForwards(q, calib, anchors)
        assertVec(doubleArrayOf(1.0, 0.0, 0.0), f1)
        assertEquals(10.0, deg(acos(f2[0])), 1e-6) // axis kept, sign fixed
        assertVec(f2, f3)
        val raw = restForward(q, calib, a(30, 39, AnchorKind.REST)) // the raw rest reading is the flipped one
        assertVec(doubleArrayOf(-f2[0], -f2[1]), raw.copyOf(2))
        assertFailsWith<IllegalArgumentException> { restForward(q, calib, a(60, 69, AnchorKind.REST)) }
    }

    @Test
    fun setForwardsWithoutLeadingRestUsesCalibrationWindow() {
        val fwds = setForwards(identityQuats(50), syntheticCalib(),
            listOf(a(20, 20, AnchorKind.LOW), a(25, 25, AnchorKind.TOP_SWING), a(30, 30, AnchorKind.LOW)))
        assertEquals(1, fwds.size)
        assertVec(doubleArrayOf(1.0, 0.0, 0.0), fwds[0])
    }

    /**
     * A bell lying on its side, rolled 90° about a horizontal axis 45° off forward, still has a
     * horizontal outward component (0.71): it must not re-define forward (that would turn the θ
     * plane by 45°); the previous forward is kept.
     */
    @Test
    fun restLyingOnSideKeepsPreviousForward() {
        val calib = syntheticCalib()
        val q = identityQuats(60)
        val s = sin(PI / 4)
        setRows(q, 30, 40, doubleArrayOf(cos(PI / 4), s * cos(PI / 4), s * sin(PI / 4), 0.0)) // 90° about the axis
        val rolled = a(30, 39, AnchorKind.REST)
        assertFailsWith<IllegalArgumentException> { restForward(q, calib, rolled) }
        val anchors = listOf(a(0, 9, AnchorKind.REST), a(15, 15, AnchorKind.LOW), a(20, 20, AnchorKind.TOP_SWING),
            a(25, 25, AnchorKind.LOW), rolled, a(45, 45, AnchorKind.LOW), a(50, 50, AnchorKind.TOP_SWING),
            a(55, 55, AnchorKind.LOW))
        val (f1, f2) = setForwards(q, calib, anchors)
        assertVec(doubleArrayOf(1.0, 0.0, 0.0), f1)
        assertVec(f1, f2)
    }

    @Test
    fun staticSignalHasNoLows() {
        val n = 2000
        val fs = 400.0
        val acc = Mat(n, 3).also { for (i in 0 until n) it[i, 1] = G }
        val imu = ImuData(DoubleArray(n) { it / fs }, acc, Mat(n, 3), BooleanArray(n) { true }, BooleanArray(n), fs, 0L)
        val (calib, q, kin) = chain(imu)
        val anchors = detectAnchors(imu, q, kin, calib, AnchorConfig())
        assertEquals(listOf(Anchor(0, n - 1, AnchorKind.REST)), anchors)
    }

    // ------------------------------------------------------------------- gaps and the |f| gate
    /** Three invalid samples (missing data) centred on a backswing apex: the low survives. */
    @Test
    fun gapAtBackswingApexKeepsTheLow() {
        val imu = loadImu("swings")
        val lows = lowsOf(repsOf("swings"))
        val k = lows[3]
        for (i in k - 1..k + 1) {
            imu.valid[i] = false
            for (c in 0 until 3) { imu.acc[i, c] = Double.NaN; imu.gyro[i, c] = Double.NaN }
        }
        val (calib, q, kin) = chain(imu)
        val got = detectAnchors(imu, q, kin, calib).filter { it.kind == AnchorKind.LOW }.map { it.i0 }
        assertEquals(lows.size, got.size)
        assertTrue(got.indices.all { abs(got[it] - lows[it]) <= POINT_TOL }, "$got vs $lows")
    }

    /**
     * Gap-guard samples (data present but untrusted) exactly at the θ peak: the |f| gate looks at
     * the valid samples within ±25 ms instead of the peak sample alone.
     */
    @Test
    fun invalidGuardSamplesAtThetaPeakKeepTheLow() {
        val imu = loadImu("swings")
        val (calib, q, kin) = chain(imu)
        val clean = detectAnchors(imu, q, kin, calib).filter { it.kind == AnchorKind.LOW }.map { it.i0 }
        val k = clean[3]
        for (i in k - 1..k + 1) imu.valid[i] = false
        val got = detectAnchors(imu, q, kin, calib).filter { it.kind == AnchorKind.LOW }.map { it.i0 }
        assertEquals(clean, got)
    }

    /**
     * Lockouts are θ maxima (+20° between −30° pull and drop, prominence 50°). Force |f| above the
     * low gate everywhere: only the hand-held exclusion keeps them from becoming lows.
     */
    @Test
    fun thetaPeakInHandHeldWindowIsNeverALow() {
        val s = session("hold_after_snatch")
        val loud = Kinematics(s.kin.aCom, s.kin.omegaW, s.kin.alphaW, DoubleArray(s.imu.t.size) { 3.0 * G })
        val anchors = detectAnchors(s.imu, s.q, loud, s.calib)
        for (w in s.windows.filter { it.kind == "top_lockout" }) {
            assertTrue(anchors.none { it.kind == AnchorKind.LOW && w.i0 - 20 <= it.i0 && it.i0 <= w.i1 + 20 })
        }
        assertOneToOne(s.windows, anchors)
    }

    /**
     * The bell parked turned 120° before the swing set: the rest-based forward of that set is 60°
     * off (sign-continuous); the motion forward (bell-up sweep axis, sign from the forward
     * acceleration at the backswing lows) stays on the athlete's forward, +x here. The snatch
     * set's sign is decided although θ itself is not asymmetric enough (+40° / −30°).
     */
    @Test
    fun setForwardsFromMotionIgnoreParkedYaw() {
        val s = session("parked_yaw")
        val restBased = setForwards(s.q, s.calib, s.anchors)
        assertEquals(60.0, deg(acos(restBased[1][0])), 3.0)
        for (f in setForwards(s.q, s.calib, s.anchors, AnchorConfig(), s.imu, s.kin)) {
            assertEquals(0.0, f[2])
            assertEquals(1.0, norm(f), 1e-12)
            assertTrue(deg(acos(f[0].coerceIn(-1.0, 1.0))) < 2.0, "forward ${f.toList()}")
        }
        assertOneToOne(s.windows, s.anchors)
    }

    // ------------------------------------------------------------------- the motion forward (Review Focus 4)
    /**
     * A hand-built swing: bell-up sweeps the x-z plane, θ = 40° sin(2π t), |ω| up to 4.4 rad/s.
     * With [pushAtLows] the COM is pushed forward (+x, 10 m/s²) around the backswing lows (θ
     * maxima), which decides the sign; without, the acceleration is zero and the sign stays open.
     */
    private fun sweep(pushAtLows: Boolean): Pair<Mat, Kinematics> {
        val n = 1600
        val fs = 400.0
        val amp = Math.toRadians(40.0)
        val q = Mat(n, 4)
        val omega = Mat(n, 3)
        val aCom = Mat(n, 3)
        for (i in 0 until n) {
            val ph = 2 * PI * i / fs
            val th = amp * sin(ph)
            q.setRow(i, doubleArrayOf(cos(th / 2), 0.0, sin(th / 2), 0.0)) // rotation about y: up -> (sin θ, 0, cos θ)
            omega[i, 1] = amp * 2 * PI * cos(ph)
            if (pushAtLows && th > 0.9 * amp) aCom[i, 0] = 10.0
        }
        return q to Kinematics(aCom, omega, Mat(n, 3), DoubleArray(n) { G })
    }

    private fun negated(v: DoubleArray) = DoubleArray(v.size) { -v[it] }

    @Test
    fun eigenvectorSignDoesNotChangeTheForward() {
        val calib = syntheticCalib()
        val minProm = Math.toRadians(30.0)
        for (push in listOf(true, false)) {
            val (q, kin) = sweep(push)
            val n = q.rows
            val valid = BooleanArray(n) { true }
            val held = BooleanArray(n)
            for (hint in listOf(doubleArrayOf(1.0, 0.2, 0.0), doubleArrayOf(-1.0, 0.2, 0.0))) {
                val (f, m) = motionForward(q, calib, kin, valid, held, hint, minProm)
                val (g, mg) = motionForward(q, calib, kin, valid, held, hint, minProm, null) { negated(principalAxis(it)) }
                assertTrue(m.moving >= MOTION_MIN_SAMPLES)
                assertEquals(m.moving, mg.moving)
                if (push) {
                    // the motion decides: forward +x whatever the eigenvector's sign and the hint
                    assertNotNull(m.signRef)
                    assertContentEquals(m.signRef, mg.signRef)
                    assertContentEquals(f, g)
                    assertVec(doubleArrayOf(1.0, 0.0, 0.0), f, 1e-12)
                } else {
                    // undecided: the same axis, up to sign (here the hint picks it)
                    assertNull(m.signRef)
                    assertNull(mg.signRef)
                    assertTrue(abs(abs(f[0] * g[0] + f[1] * g[1]) - 1.0) < 1e-12, "${f.toList()} vs ${g.toList()}")
                    assertTrue(f[0] * hint[0] + f[1] * hint[1] >= 0.0)
                }
            }
        }
    }

    /**
     * The bell turned on the floor: tilted 10° and yawed ±40° (|ω| up to 4.4 rad/s), so the stretch
     * is moving but θ never moves by the 30° prominence under either sign: no cue, the sign stays
     * undecided (Python's `_peak_sign` returns +1 there, making the forward follow LAPACK's
     * arbitrary eigenvector sign; Kotlin deliberately differs, see `peakSign`). The forward is the
     * principal axis aligned with the hint, the same for either eigenvector sign.
     */
    @Test
    fun noQualifyingPeakLeavesTheSignUndecided() {
        val n = 1600
        val fs = 400.0
        val amp = Math.toRadians(40.0)
        val tilt = Math.toRadians(10.0)
        val q = Mat(n, 4)
        val omega = Mat(n, 3)
        for (i in 0 until n) {
            val ph = 2 * PI * i / fs
            val psi = amp * sin(ph)
            q.setRow(i, Quat.mul(doubleArrayOf(cos(psi / 2), 0.0, 0.0, sin(psi / 2)),
                doubleArrayOf(cos(tilt / 2), 0.0, sin(tilt / 2), 0.0)))
            omega[i, 2] = amp * 2 * PI * cos(ph)
        }
        val kin = Kinematics(Mat(n, 3), omega, Mat(n, 3), DoubleArray(n) { G })
        val calib = syntheticCalib()
        val valid = BooleanArray(n) { true }
        val held = BooleanArray(n)
        val minProm = Math.toRadians(30.0)
        for (hint in listOf(doubleArrayOf(1.0, 0.2, 0.0), doubleArrayOf(-1.0, 0.2, 0.0))) {
            val (f, m) = motionForward(q, calib, kin, valid, held, hint, minProm)
            val (g, mg) = motionForward(q, calib, kin, valid, held, hint, minProm, null) { negated(principalAxis(it)) }
            assertTrue(m.moving >= MOTION_MIN_SAMPLES, "moving ${m.moving}")
            assertNull(m.signRef)
            assertNull(mg.signRef)
            val axis = principalAxis(m.uu)
            val aligned = if (axis[0] * hint[0] + axis[1] * hint[1] >= 0.0) axis else negated(axis)
            assertContentEquals(aligned, f)
            assertContentEquals(f, g)
            assertVec(doubleArrayOf(hint[0], 0.0, 0.0), f, 1e-12) // the yaw sweep's axis is x
        }
    }

    @Test
    fun motionSumsAddThePriorAndKeepItsSign() {
        val calib = syntheticCalib()
        val (q, kin) = sweep(false)
        val n = q.rows
        val valid = BooleanArray(n) { it % 2 == 0 }
        val alone = motionSums(q, calib, kin.omegaW, valid)
        assertNull(alone.signRef)
        val prior = StretchMotion(doubleArrayOf(1.0, 2.0, 2.0, 3.0), 7, doubleArrayOf(0.0, 1.0, 0.0))
        val both = motionSums(q, calib, kin.omegaW, valid, prior)
        for (j in 0 until 4) assertEquals(alone.uu[j] + prior.uu[j], both.uu[j], 1e-9)
        assertEquals(alone.moving + 7, both.moving)
        assertContentEquals(prior.signRef, both.signRef)
        // a decided prior keeps its sign: the zero-acceleration sweep cannot overturn it
        val (f, _) = motionForward(q, calib, kin, BooleanArray(n) { true }, BooleanArray(n),
            doubleArrayOf(1.0, 0.0, 0.0), Math.toRadians(30.0), StretchMotion(doubleArrayOf(0.0, 0.0, 0.0, 0.0), 0,
                doubleArrayOf(-1.0, 0.0, 0.0)))
        assertVec(doubleArrayOf(-1.0, 0.0, 0.0), f, 1e-12)
    }

    @Test
    fun fewMovingSamplesGiveTheHint() {
        val (q, kin) = sweep(true)
        val n = 40 // < MOTION_MIN_SAMPLES samples
        val sub = Kinematics(kin.aCom.slice(0, n), kin.omegaW.slice(0, n), kin.alphaW.slice(0, n), kin.fNorm.copyOf(n))
        val (f, m) = motionForward(q.slice(0, n), syntheticCalib(), sub, BooleanArray(n) { true }, BooleanArray(n),
            doubleArrayOf(0.0, -2.0, 0.5), Math.toRadians(30.0))
        assertTrue(m.moving < MOTION_MIN_SAMPLES)
        assertVec(doubleArrayOf(0.0, -1.0, 0.0), f, 0.0)
    }

    // ------------------------------------------------------------------- ordering, refineRests
    @Test
    fun anchorsOrderLikeThePythonDataclass() {
        val xs = listOf(Anchor(5, 5, AnchorKind.TOP_SWING), Anchor(5, 5, AnchorKind.LOW), Anchor(5, 9, AnchorKind.REST),
            Anchor(5, 9, AnchorKind.TOP_LOCKOUT), Anchor(2, 30, AnchorKind.REST), Anchor(5, 5, AnchorKind.REST))
        // (i0, i1, kind label): "low" < "rest" < "top_lockout" < "top_swing"
        assertEquals(listOf(Anchor(2, 30, AnchorKind.REST), Anchor(5, 5, AnchorKind.LOW), Anchor(5, 5, AnchorKind.REST),
            Anchor(5, 5, AnchorKind.TOP_SWING), Anchor(5, 9, AnchorKind.REST), Anchor(5, 9, AnchorKind.TOP_LOCKOUT)),
            xs.sorted())
    }

    /** `test_integrate.test_refine_rests_synthetic` (the rest of `test_integrate` is Task 10's). */
    @Test
    fun refineRestsSynthetic() {
        val n = 400
        val pos = Mat(n, 3)
        for (i in 100 until 150) pos[i, 2] = 1.5 // high "rest" after a low: a quiet lockout
        for (i in 200 until 250) pos[i, 2] = -0.3 // back on the floor after a low
        for (i in 300 until 350) pos[i, 2] = 2.0 // high, but no low before it in its set (rest, rest)
        val anchors = listOf(a(0, 49, AnchorKind.REST), a(60, 60, AnchorKind.LOW), a(100, 149, AnchorKind.REST),
            a(170, 170, AnchorKind.LOW), a(200, 249, AnchorKind.REST), a(300, 349, AnchorKind.REST))
        val out = refineRests(anchors, pos, AnchorConfig())
        assertEquals(listOf("rest", "low", "top_lockout", "low", "rest", "rest"), out.map { it.kind.label })
        assertEquals(anchors.map { it.i0 to it.i1 }, out.map { it.i0 to it.i1 })
        assertEquals(AnchorKind.REST, anchors[2].kind) // input not modified
        for (i in 100 until 150) pos[i, 2] = Double.NaN // unknown height: not refined
        assertEquals(AnchorKind.REST, refineRests(anchors, pos, AnchorConfig())[2].kind)
    }

    @Test
    fun staticWindowsSplitRestsFromHeldWindows() {
        val s = session("hold_after_snatch")
        val (rests, held) = staticWindows(s.imu, AnchorConfig())
        assertEquals(s.anchors.filter { it.kind == AnchorKind.REST }.map { it.i0..it.i1 }, rests)
        assertTrue(held.isNotEmpty())
        val need = Math.ceil(0.08 * s.imu.fs - 1e-9).toInt()
        assertTrue((rests + held).all { it.last - it.first + 1 >= need })
    }
}
