package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Port of `tests/test_classify.py`. The simulated-hands test runs on the oracle scenarios `hands_pos`
 * / `hands_neg` (the same session with `right_hand_twist_sign` +1 / -1).
 */
class ClassifyTest {
    private val cfg = ClassifierConfig()
    private val fs = 400.0

    private fun feats(apex: Double, tilt: Double, twist: Double, static: Double) =
        mapOf("apex_m" to apex, "top_tilt_deg" to tilt, "twist_deg" to twist, "top_static_s" to static)

    private fun approx(want: Double, got: Double, tol: Double = 1e-9, what: String = "") =
        assertTrue(abs(want - got) <= tol, "$what: want $want, got $got")

    // ------------------------------------------------------------------ classify
    @Test
    fun snatchHandsFromTwistSign() {
        val c = classify(feats(1.6, 25.0, 175.0, 0.4), cfg)
        assertEquals("snatch" to "R", c.kind to c.hand)
        // smallest margin: apex (1.6 - 1.25) / 1.25; tilt (60 - 25) / 60; static (0.4 - 0.1) / 0.1
        approx(0.28, c.confidence)
        val l = classify(feats(1.6, 25.0, -175.0, 0.4), cfg)
        assertEquals("snatch" to "L", l.kind to l.hand)
    }

    @Test
    fun swing() {
        val c = classify(feats(1.0, 92.0, 5.0, 0.0), cfg)
        assertEquals("swing" to "-", c.kind to c.hand)
        approx(0.75, c.confidence) // apex in [0.5, 1.3]: min(0.5, 0.3) / 0.4; tilt in (60, 130): min(32, 38) / 35
    }

    @Test
    fun other() {
        val c = classify(feats(0.4, 40.0, 0.0, 0.0), cfg)
        assertEquals("other" to "-", c.kind to c.hand)
        // snatch fails by max(0.68 apex, 1.0 static) = 1.0; swing by max(0.25 apex, 20/35 tilt); the smaller
        approx(20.0 / 35.0, c.confidence)
    }

    @Test
    fun smallTwistSnatchHandUnknown() {
        assertEquals("?", classify(feats(1.6, 25.0, 40.0, 0.4), cfg).hand)
        assertEquals("?", classify(feats(1.6, 25.0, -89.0, 0.4), cfg).hand)
        val c = classify(feats(1.6, 25.0, -90.0, 0.4), cfg)
        assertEquals("snatch" to "L", c.kind to c.hand)
    }

    @Test
    fun handSignMappingConfigurable() {
        val left = ClassifierConfig(rightHandTwistSign = -1)
        assertEquals("L", classify(feats(1.6, 25.0, 175.0, 0.4), left).hand)
        assertEquals("R", classify(feats(1.6, 25.0, -175.0, 0.4), left).hand)
    }

    @Test
    fun snatchNeedsStaticTopAndUprightBell() {
        assertEquals("other", classify(feats(1.6, 25.0, 175.0, 0.05), cfg).kind) // no lockout
        assertEquals("other", classify(feats(1.6, 75.0, 175.0, 0.4), cfg).kind) // too high for a swing
        assertEquals("other", classify(feats(1.2, 25.0, 175.0, 0.4), cfg).kind) // too low for a snatch
    }

    @Test
    fun swingNeedsTiltStrictlyAboveLowerBound() {
        // tilt == 60 satisfies the swing margin (0) but is a snatch tilt: swing needs 60 < tilt
        assertEquals("other", classify(feats(1.0, 60.0, 0.0, 0.0), cfg).kind)
    }

    @Test
    fun confidenceNearThresholdIsLowAndClipped() {
        val c = classify(feats(1.3, 25.0, 175.0, 0.4), cfg).confidence
        approx(0.04, c)
        assertTrue(c < cfg.lowConf)
        assertTrue(classify(feats(1.0, 95.0, 0.0, 0.0), cfg).confidence <= 1.0)
        assertEquals(1.0, classify(feats(5.0, 175.0, 0.0, 9.0), cfg).confidence) // far from both profiles
    }

    @Test
    fun nanFeaturesAreOtherWithZeroConfidence() {
        assertEquals(Classification("other", "-", 0.0), classify(feats(Double.NaN, 25.0, 175.0, 0.4), cfg))
        val c = classify(feats(1.6, 25.0, Double.NaN, 0.4), cfg)
        assertEquals("snatch" to "?", c.kind to c.hand)
    }

    // ------------------------------------------------------------------ rep_features
    private class Synth(val seg: RepSegment, val q: Mat, val calib: Calibration, val pos: Mat, val t: DoubleArray)

    /**
     * Bell-up from sensor z; R = R_z(psi) R_y(theta): world z-rate = psi', tilt from vertical = |theta|.
     * psi: 0 at the low, sign * 200 deg at the top (no wrap), back to 0 at the next low.
     */
    private fun syntheticRep(topEndExtra: Int = 40, sign: Double = 1.0): Synth {
        val iLow = 40
        val iTop = 240
        val iTopEnd = iTop + topEndExtra
        val iEnd = iTopEnd + 200
        val n = iEnd + 40
        val rad = PI / 180.0
        val psi = DoubleArray(n)
        val theta = DoubleArray(n) { 40.0 * rad }
        for (k in iLow..iTop) {
            val up = (k - iLow).toDouble() / (iTop - iLow)
            psi[k] = sign * 200.0 * rad * up
            theta[k] = 40.0 * rad + -60.0 * rad * up // 40 deg -> -20 deg
        }
        for (k in iTop..iTopEnd) {
            psi[k] = sign * 200.0 * rad
            val hold = if (topEndExtra != 0) -1.0 + 2.0 * (k - iTop) / (iTopEnd - iTop) else 0.0
            theta[k] = -20.0 * rad + 5.0 * rad * hold // -25..-15 deg
        }
        for (k in iTopEnd..iEnd) {
            val down = 1.0 - (k - iTopEnd).toDouble() / (iEnd - iTopEnd)
            psi[k] = sign * 200.0 * rad * down
        }
        val q = Quat.mul(Quat.fromAxisAngle(doubleArrayOf(0.0, 0.0, 1.0), psi),
            Quat.fromAxisAngle(doubleArrayOf(0.0, 1.0, 0.0), theta))
        val pos = Mat(n, 3)
        for (k in 0 until n) pos[k, 2] = 2.0 // outside the rep: ignored
        for (k in iLow..iEnd) pos[k, 2] = 1.55 * kotlin.math.sin(PI * (k - iLow) / (iEnd - iLow))
        val calib = Calibration(DoubleArray(3), doubleArrayOf(0.0, 0.0, 1.0), DoubleArray(3), DoubleArray(3),
            doubleArrayOf(1.0, 0.0, 0.0, 0.0), 0..0, G)
        return Synth(RepSegment(iLow, iTop, iTopEnd, iEnd), q, calib, pos, DoubleArray(n) { it / fs })
    }

    @Test
    fun repFeaturesLockout() {
        val s = syntheticRep()
        val f = repFeatures(s.seg, s.q, s.calib, s.pos, s.t)
        assertEquals(setOf("apex_m", "top_tilt_deg", "twist_deg", "top_static_s"), f.keys)
        approx(200.0, f["twist_deg"]!!, 0.01, "twist (no wrap at 180 deg)")
        approx(20.0, f["top_tilt_deg"]!!, 0.05, "tilt (mean over the lockout)")
        approx(40 / fs, f["top_static_s"]!!)
        approx(1.55, f["apex_m"]!!, 1e-3)
    }

    @Test
    fun repFeaturesSwingTopAndSign() {
        val s = syntheticRep(topEndExtra = 0, sign = -1.0)
        val f = repFeatures(s.seg, s.q, s.calib, s.pos, s.t)
        approx(-200.0, f["twist_deg"]!!, 0.01)
        approx(20.0, f["top_tilt_deg"]!!, 0.05) // theta(i_top) = -20 deg
        assertEquals(0.0, f["top_static_s"]!!)
    }

    @Test
    fun repFeaturesRelativeToLow() {
        val s = syntheticRep()
        for (k in 0 until s.pos.rows) s.pos[k, 2] = s.pos[k, 2] + 0.3
        approx(1.55, repFeatures(s.seg, s.q, s.calib, s.pos, s.t)["apex_m"]!!, 1e-3)
    }

    @Test
    fun worldZRotationOfShortInputIsZero() {
        assertEquals(0.0, worldZRotation(Mat(0, 4)))
        assertEquals(0.0, worldZRotation(Mat(1, 4, doubleArrayOf(1.0, 0.0, 0.0, 0.0))))
    }

    // ------------------------------------------------------------------ simulated hands
    private fun simulatedHands(scenario: String, sign: Int) {
        val c = runChain(scenario)
        val segs = segmentReps(c.anchors, c.imu.t.size)
        val truth = truthReps(scenario)
        assertEquals(11, truth.size)
        assertEquals(truth.size, segs.size)
        val own = ClassifierConfig(rightHandTwistSign = sign)
        val swapped = ClassifierConfig(rightHandTwistSign = -sign)
        for ((seg, r) in segs.zip(truth)) {
            val f = repFeatures(seg, c.q, c.calib, c.pos, c.imu.t)
            val k = classify(f, own)
            assertEquals(r.kind to r.hand, k.kind to k.hand, "$scenario $f")
            if (k.kind == "snatch") {
                assertTrue(abs(f["twist_deg"]!!) > 120.0, "$scenario twist ${f["twist_deg"]}")
                assertEquals(mapOf("R" to "L", "L" to "R")[r.hand], classify(f, swapped).hand)
            }
        }
    }

    @Test
    fun simulatedSnatchHandsPositiveSign() = simulatedHands("hands_pos", +1)

    @Test
    fun simulatedSnatchHandsNegativeSign() = simulatedHands("hands_neg", -1)
}
