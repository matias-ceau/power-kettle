package org.powerkettle.analysis

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Port of `reps.py`: rep and set segmentation and per-rep metrics (spec 6.1, 7.1). The metrics,
// flags and set rules are documented in the Python module.

const val PEAK_SMOOTH_S = 0.025 // moving-average window for peak power
val PLAUSIBLE_APEX_M: Pair<Double, Double> = 0.0 to 2.2 // a kettlebell rep's apex outside this range is impossible
const val PLAUSIBLE_SPEED_MS = 6.0 // ... as is a peak speed above this

/** (iLow, iTop, iTopEnd, iEnd) of a rep: iTop / iTopEnd the first / last sample of the top anchor, iEnd the next low. */
data class RepSegment(val iLow: Int, val iTop: Int, val iTopEnd: Int, val iEnd: Int)

class Rep(
    val iLow: Int,
    val iTop: Int,
    val iTopEnd: Int, // last sample of the lockout window; = iTop for a swing top
    val iEnd: Int, // next low
    var kind: String, // snatch | swing | other
    var hand: String, // L | R | ? (snatch), - (swing, other)
    val confidence: Double,
    val features: Map<String, Double>,
    val flags: MutableSet<String>,
    val powerW: Double,
    val peakPowerW: Double,
    val peakVelocityMs: Double,
    val workConJ: Double,
    val workEccJ: Double,
    val apexM: Double,
    val conDurationS: Double,
    val cycleS: Double,
    var path: Mat? = null,
)

class SetResult(
    val reps: List<Rep>,
    val iStart: Int,
    val iEnd: Int,
    val tStart: Double,
    val tEnd: Double,
    /** Rest window(s) + dropped empty sets before the set, 0 if none. */
    val restBeforeS: Double,
)

/**
 * A rep for every low -> top -> low run of consecutive anchors (in position order) whose next low
 * lies inside the [nSamples] recorded samples.
 */
fun segmentReps(anchors: List<Anchor>, nSamples: Int): List<RepSegment> {
    val a = anchors.sorted()
    val out = ArrayList<RepSegment>()
    for (k in 0 until a.size - 2) {
        val (lo, top, nxt) = Triple(a[k], a[k + 1], a[k + 2])
        if (lo.kind == AnchorKind.LOW && (top.kind == AnchorKind.TOP_SWING || top.kind == AnchorKind.TOP_LOCKOUT) &&
            nxt.kind == AnchorKind.LOW && nxt.i0 < nSamples
        ) out.add(RepSegment(lo.i0, top.i0, top.i1, nxt.i0))
    }
    return out
}

/** (rest before or null, run of non-rest anchors, rest after or null) per set. */
private class SetRun(val before: Anchor?, val run: List<Anchor>, val after: Anchor?)

private fun setRuns(anchors: List<Anchor>): List<SetRun> {
    val out = ArrayList<SetRun>()
    var before: Anchor? = null
    var run = ArrayList<Anchor>()
    for (a in anchors.sorted()) {
        if (a.kind == AnchorKind.REST) {
            if (run.isNotEmpty()) out.add(SetRun(before, run, a))
            before = a
            run = ArrayList()
        } else {
            run.add(a)
        }
    }
    if (run.isNotEmpty()) out.add(SetRun(before, run, null))
    return out
}

private fun bounds(r: SetRun): Pair<Int, Int> =
    (r.before?.let { it.i1 + 1 } ?: r.run.first().i0) to (r.after?.let { it.i0 - 1 } ?: r.run.last().i1)

/**
 * (iStart, iEnd) inclusive per set (run of non-rest anchors between rests): the sample after the
 * rest before to the sample before the rest after; the run's first / last anchor where no rest
 * bounds it.
 */
fun segmentSets(anchors: List<Anchor>): List<Pair<Int, Int>> = setRuns(anchors).map { bounds(it) }

/**
 * Centred moving average over [k] samples (window [i - k/2, i + k - k/2)), truncated at the array
 * ends, of the finite samples only (sum of finite / count of finite): NaN where a window holds no
 * finite sample.
 */
fun movingAverage(x: DoubleArray, k: Int): DoubleArray {
    val kk = max(1, k)
    val n = x.size
    return DoubleArray(n) { i ->
        var sum = 0.0
        var count = 0
        for (j in max(0, i - kk / 2) until min(n, i + kk - kk / 2)) {
            if (x[j].isFinite()) { sum += x[j]; count++ }
        }
        if (count > 0) sum / count else Double.NaN
    }
}

private fun work(p: DoubleArray, t: DoubleArray, i0: Int, i1: Int): Double {
    var total = 0.0
    for (i in i0 until i1) total += 0.5 * (p[i + 1] + p[i]) * (t[i + 1] - t[i])
    return total
}

/** Numeric [Rep] fields and `flags` of one rep (`rep_metrics`). */
class RepMetrics(
    val powerW: Double,
    val peakPowerW: Double,
    val peakVelocityMs: Double,
    val workConJ: Double,
    val workEccJ: Double,
    val apexM: Double,
    val conDurationS: Double,
    val cycleS: Double,
    val flags: MutableSet<String>,
)

/**
 * Metrics and flags of the rep [seg] from the `Integrate` arrays [v], [pos], [P], the [ImuData]
 * masks [valid], [saturated] and the orientation-suspect mask [suspect] (optional).
 */
fun repMetrics(
    seg: RepSegment, t: DoubleArray, v: Mat, pos: Mat, P: DoubleArray,
    valid: BooleanArray, saturated: BooleanArray, suspect: BooleanArray? = null,
): RepMetrics {
    val (iLow, iTop, iTopEnd, iEnd) = seg
    val fs = if (t.size > 1 && t[t.size - 1] > t[0]) (t.size - 1) / (t[t.size - 1] - t[0]) else 1.0
    val k = max(1, Math.rint(PEAK_SMOOTH_S * fs).toInt())
    val s0 = max(0, iLow - k)
    val s1 = min(P.size, iTop + k + 1) // padded: full windows at the ends
    val avg = movingAverage(P.copyOfRange(s0, s1), k)
    var peak = Double.NEGATIVE_INFINITY
    for (i in iLow..iTop) { // in-rep samples with a finite P and a finite smoothed value
        val s = avg[i - s0]
        if (P[i].isFinite() && s.isFinite() && s > peak) peak = s
    }
    val flags = LinkedHashSet<String>()
    var allValid = true
    var anySaturated = false
    var anySuspect = false
    for (i in iLow..iEnd) {
        if (!(valid[i] && v[i, 0].isFinite() && v[i, 1].isFinite() && v[i, 2].isFinite())) allValid = false
        if (saturated[i]) anySaturated = true
        if (suspect != null && suspect[i]) anySuspect = true
    }
    if (!allValid) flags.add("gap")
    if (anySaturated) flags.add("saturated")
    if (anySuspect) flags.add("orientation")
    val z = DoubleArray(pos.rows) { pos[it, 2] }
    val apex = npMax(z, iLow, iTopEnd + 1) - z[iLow]
    val speed = DoubleArray(iTop + 1 - iLow) {
        val i = iLow + it
        sqrt(v[i, 0] * v[i, 0] + v[i, 1] * v[i, 1] + v[i, 2] * v[i, 2])
    }
    val peakV = npMax(speed, 0, speed.size)
    val (lo, hi) = PLAUSIBLE_APEX_M
    if (apex < lo || apex > hi || peakV > PLAUSIBLE_SPEED_MS) flags.add("implausible") // false for NaN
    return RepMetrics(
        powerW = concentricPower(P, t, iLow, iTop),
        peakPowerW = if (peak > Double.NEGATIVE_INFINITY) peak else Double.NaN,
        peakVelocityMs = peakV,
        workConJ = work(P, t, iLow, iTop),
        workEccJ = work(P, t, iTopEnd, iEnd),
        apexM = apex,
        conDurationS = t[iTop] - t[iLow],
        cycleS = t[iEnd] - t[iLow],
        flags = flags,
    )
}

/**
 * Segment, measure ([repMetrics]), describe ([repFeatures]) and classify every rep, grouped into
 * sets; a rep belongs to the set whose span holds its low. Reps whose confidence is below
 * `cfg.lowConf` get the flag "low_conf". A set without reps (bell picked up and put down) is
 * dropped and its time merged into the next set's `restBeforeS`, which runs from the start of the
 * rest before (the earliest one, after dropped sets) to the set's first sample. [suspect]: reps
 * over a suspect sample get the flags "orientation" and "low_conf".
 */
fun buildSets(
    anchors: List<Anchor>, imu: ImuData, quats: Mat, calib: Calibration, v: Mat, pos: Mat, P: DoubleArray,
    cfg: ClassifierConfig = ClassifierConfig(), suspect: BooleanArray? = null,
): List<SetResult> {
    val t = imu.t
    val reps = ArrayList<Rep>()
    for (seg in segmentReps(anchors, t.size)) {
        val m = repMetrics(seg, t, v, pos, P, imu.valid, imu.saturated, suspect)
        val feats = repFeatures(seg, quats, calib, pos, t)
        val c = classify(feats, cfg)
        val flags = m.flags
        if (c.confidence < cfg.lowConf || "orientation" in flags || "implausible" in flags) flags.add("low_conf")
        reps.add(Rep(
            seg.iLow, seg.iTop, seg.iTopEnd, seg.iEnd, c.kind, c.hand, c.confidence, feats, flags,
            m.powerW, m.peakPowerW, m.peakVelocityMs, m.workConJ, m.workEccJ, m.apexM, m.conDurationS, m.cycleS,
        ))
    }
    val sets = ArrayList<SetResult>()
    var since = -1 // start of the stretch without a kept set: rests and dropped (empty) sets
    for (r in setRuns(anchors)) {
        val (i0, i1) = bounds(r)
        if (since < 0) since = r.before?.i0 ?: i0
        val inSet = reps.filter { it.iLow in i0..i1 }
        if (inSet.isEmpty()) continue // no rep (e.g. picked up and put down): its time counts as rest
        sets.add(SetResult(inSet, i0, i1, t[i0], t[i1], t[i0] - t[since]))
        since = -1
    }
    return sets
}
