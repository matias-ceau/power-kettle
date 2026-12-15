package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Port of `classify.py`: per-rep features and the rule-based snatch / swing / other classifier
// (spec 6.2). Features, rules, margins and confidence are documented in the Python module.

data class ClassifierConfig(
    val snatchMinApexM: Double = 1.25,
    val snatchMaxTopTiltDeg: Double = 60.0,
    val snatchMinStaticS: Double = 0.1,
    val swingMinApexM: Double = 0.5,
    val swingMaxApexM: Double = 1.3,
    val swingTopTiltDeg: Pair<Double, Double> = 60.0 to 130.0,
    val handMinTwistDeg: Double = 90.0,
    val rightHandTwistSign: Int = 1, // sign of the twist about world z of a right-hand snatch
    val lowConf: Double = 0.2,
)

/** kind is snatch | swing | other; hand is L | R | ? (snatch) or - (swing, other). */
data class Classification(val kind: String, val hand: String, val confidence: Double)

/** `np.max` over x[from, until): NaN if any element is NaN. */
internal fun npMax(x: DoubleArray, from: Int, until: Int): Double {
    var m = Double.NEGATIVE_INFINITY
    for (j in from until until) {
        val v = x[j]
        if (v.isNaN()) return Double.NaN
        if (v > m) m = v
    }
    return m
}

/** `np.max` over column [col] of [m], rows [from, until), read in place: NaN if any element is NaN. */
internal fun npMaxCol(m: Mat, col: Int, from: Int, until: Int): Double {
    var best = Double.NEGATIVE_INFINITY
    for (j in from until until) {
        val v = m[j, col]
        if (v.isNaN()) return Double.NaN
        if (v > best) best = v
    }
    return best
}

/**
 * Signed rotation (rad) about world z accumulated over consecutive world <- body quaternions:
 * the sum of the z-component of the rotation vector of q[k+1] * conj(q[k]) (= the integral of
 * omega_w . z dt).
 */
fun worldZRotation(quats: Mat): Double {
    if (quats.rows < 2) return 0.0
    val n = quats.rows
    val dq = Quat.mul(quats.slice(1, n), Quat.conj(quats.slice(0, n - 1))).data
    var total = 0.0
    for (k in 0 until n - 1) {
        val o = 4 * k
        val sgn = if (dq[o] < 0.0) -1.0 else 1.0 // shortest rotation (w >= 0)
        val w = dq[o] * sgn
        val x = dq[o + 1] * sgn
        val y = dq[o + 2] * sgn
        val z = dq[o + 3] * sgn
        val s = sqrt(x * x + y * y + z * z)
        val angle = 2.0 * atan2(s, w)
        val scale = if (s > 1e-12) angle / s else 2.0 // -> 2 as s -> 0
        total += scale * z
    }
    return total
}

private fun tiltDeg(up: Mat, i: Int): Double =
    Math.toDegrees(atan2(hypot(up[i, 0], up[i, 1]), up[i, 2]))

/**
 * `apex_m`, `top_tilt_deg`, `twist_deg`, `top_static_s` of the rep [seg]. [quats] world <- sensor,
 * [Calibration.upS] bell-up in the sensor frame, [pos] from `segmentPosition`, [t] the sample times.
 */
fun repFeatures(seg: RepSegment, quats: Mat, calib: Calibration, pos: Mat, t: DoubleArray): Map<String, Double> {
    val (iLow, iTop, iTopEnd) = Triple(seg.iLow, seg.iTop, seg.iTopEnd)
    val up = Quat.rotate(quats.slice(iTop, iTopEnd + 1), calib.upS)
    var tilt = 0.0
    for (i in 0 until up.rows) tilt += tiltDeg(up, i)
    return linkedMapOf(
        "apex_m" to npMaxCol(pos, 2, iLow, iTopEnd + 1) - pos[iLow, 2],
        "top_tilt_deg" to tilt / up.rows,
        "twist_deg" to Math.toDegrees(worldZRotation(quats.slice(iLow, iTop + 1))),
        "top_static_s" to t[iTopEnd] - t[iTop],
    )
}

private fun lower(x: Double, lo: Double) = (x - lo) / lo
private fun upper(x: Double, hi: Double) = (hi - x) / hi
private fun range(x: Double, lo: Double, hi: Double) = min(x - lo, hi - x) / ((hi - lo) / 2.0)

private fun hand(twistDeg: Double, cfg: ClassifierConfig): String {
    if (!(abs(twistDeg) >= cfg.handMinTwistDeg)) return "?" // false for NaN
    return if (twistDeg * cfg.rightHandTwistSign > 0.0) "R" else "L"
}

/** (kind, hand, confidence) of a rep from its [repFeatures]. */
fun classify(features: Map<String, Double>, cfg: ClassifierConfig = ClassifierConfig()): Classification {
    val apex = features.getValue("apex_m")
    val tilt = features.getValue("top_tilt_deg")
    val static = features.getValue("top_static_s")
    if (!(apex.isFinite() && tilt.isFinite() && static.isFinite())) return Classification("other", "-", 0.0)
    val (lo, hi) = cfg.swingTopTiltDeg
    val snatch = doubleArrayOf(
        lower(apex, cfg.snatchMinApexM), upper(tilt, cfg.snatchMaxTopTiltDeg), lower(static, cfg.snatchMinStaticS),
    )
    val swing = doubleArrayOf(range(apex, cfg.swingMinApexM, cfg.swingMaxApexM), range(tilt, lo, hi))
    val snatchOk = snatch.all { it >= 0.0 }
    // tilt == lo satisfies the swing margin but is a snatch tilt: swing needs lo < tilt
    val swingOk = swing.all { it >= 0.0 } && tilt > lo
    val kind: String
    val hand: String
    val conf: Double
    if (snatchOk) {
        kind = "snatch"; hand = hand(features.getValue("twist_deg"), cfg); conf = snatch.min()
    } else if (swingOk) {
        kind = "swing"; hand = "-"; conf = swing.min()
    } else {
        kind = "other"; hand = "-"
        conf = min(snatch.maxOf { -it }, swing.maxOf { -it })
    }
    return Classification(kind, hand, max(0.0, min(1.0, conf)))
}
