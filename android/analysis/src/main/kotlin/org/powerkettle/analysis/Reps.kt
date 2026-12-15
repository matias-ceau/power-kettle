package org.powerkettle.analysis

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

// Port of `reps.py`: rep and set segmentation and per-rep metrics (spec 6.1, 7.1). The metrics,
// flags and set rules are documented in the Python module.

const val PEAK_SMOOTH_S = 0.025 // moving-average window for peak power
val PLAUSIBLE_APEX_M: Pair<Double, Double> = 0.0 to 2.2 // a kettlebell rep's apex outside this range is impossible
const val PLAUSIBLE_SPEED_MS = 6.0 // ... as is a peak speed above this

/**
 * (iLow, iTop, iTopEnd, iEnd) of a rep: iTop / iTopEnd the first / last sample of the top anchor, iEnd the next low.
 * [putDown]: the bell was put down from the top (no closing backswing), iEnd is the first sample of the floor rest.
 */
data class RepSegment(val iLow: Int, val iTop: Int, val iTopEnd: Int, val iEnd: Int, val putDown: Boolean = false)

class Rep(
    val iLow: Int,
    val iTop: Int,
    val iTopEnd: Int, // last sample of the lockout window; = iTop for a swing top
    val iEnd: Int, // next low; the floor rest's first sample for a put-down rep (flag "put_down")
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
 * lies inside the [nSamples] recorded samples. A top followed by a floor rest (the bell put down
 * from the top: low -> top -> rest, no closing backswing; algorithm 2) closes a put-down rep whose
 * iEnd is the rest's first sample.
 */
fun segmentReps(anchors: List<Anchor>, nSamples: Int): List<RepSegment> {
    val a = anchors.sorted()
    val out = ArrayList<RepSegment>()
    for (k in 0 until a.size - 2) {
        val (lo, top, nxt) = Triple(a[k], a[k + 1], a[k + 2])
        if (lo.kind == AnchorKind.LOW && (top.kind == AnchorKind.TOP_SWING || top.kind == AnchorKind.TOP_LOCKOUT) &&
            (nxt.kind == AnchorKind.LOW || nxt.kind == AnchorKind.REST) && nxt.i0 < nSamples
        ) out.add(RepSegment(lo.i0, top.i0, top.i1, nxt.i0, putDown = nxt.kind == AnchorKind.REST))
    }
    return out
}

/** Anchors, velocity, position and power of a session with the put-down tops added ([withPutDownTops]). */
class PutDownTops(val anchors: List<Anchor>, val v: Mat, val pos: Mat, val p: DoubleArray)

/**
 * The anchors of [m] with a top added for every bell put down from the top (algorithm 2): the last
 * low of a set followed directly by its floor rest, with a top in between that the anchors do not
 * hold (they place a top only between two lows). Found as the live analyser does after a low
 * (`liveTop`): a hand-held static window between the low and the rest at least
 * `cfg.floorMaxHeightM` above the low (position integrated with the window as a zero-velocity
 * anchor), else the θ minimum since the low when θ rises `cfg.prominenceDeg` above it before the
 * rest (no falling-speed test: the rest ends the window) and it lies at least [minApexM] (the
 * smallest swing apex) above the low: a lower "top" is the bell moved about on the way to the floor. Velocity, position and power are
 * integrated again with the tops, which changes them only between the low and the rest; [m]'s
 * arrays are returned unchanged (and `anchors` is [m]'s) when no top is found.
 */
fun withPutDownTops(imu: ImuData, calib: Calibration, m: Motion, massKg: Double, cfg: AnchorConfig = AnchorConfig(), minApexM: Double = ClassifierConfig().swingMinApexM): PutDownTops {
    val sorted = m.anchors.sorted()
    var held: List<IntRange>? = null
    val tops = ArrayList<Anchor>()
    fun heightAbove(lo: Anchor, cand: Anchor): Double { // the top's height over the low, integrated with the top as an anchor
        val anchors = (sorted + cand).sorted()
        val pos = segmentPosition(segmentVelocity(m.kin.aCom, imu.t, anchors), imu.t, anchors)
        return pos[(cand.i0 + cand.i1) / 2, 2] - pos[lo.i0, 2]
    }
    for (k in 0 until sorted.size - 1) {
        val lo = sorted[k]
        val rest = sorted[k + 1]
        if (lo.kind != AnchorKind.LOW || rest.kind != AnchorKind.REST) continue
        val windows = held ?: staticWindows(imu, cfg).second.also { held = it }
        var top: Anchor? = null
        for (w in windows) {
            if (w.first <= lo.i0 || w.last >= rest.i0) continue
            val cand = Anchor(w.first, w.last, AnchorKind.TOP_LOCKOUT)
            if (heightAbove(lo, cand) >= cfg.floorMaxHeightM) { top = cand; break } // false for NaN
        }
        if (top == null && rest.i0 - lo.i0 >= 3) {
            val st = m.stretches.firstOrNull { lo.i0 >= it.s0 && lo.i0 < it.s1 }
            if (st != null) {
                val th = sagittalTilt(m.q.slice(lo.i0, rest.i0), calib, st.forward)
                var im = 0 // np.argmin: the first minimum, or the first NaN
                for (j in th.indices) {
                    if (th[j].isNaN()) { im = j; break }
                    if (th[j] < th[im]) im = j
                }
                if (npMax(th, im, th.size) - th[im] >= Math.toRadians(cfg.prominenceDeg)) { // false for NaN
                    val cand = Anchor(lo.i0 + im, lo.i0 + im, AnchorKind.TOP_SWING)
                    if (heightAbove(lo, cand) >= minApexM) top = cand // lower: moved about on the way to the floor
                }
            }
        }
        if (top != null) tops.add(top)
    }
    if (tops.isEmpty()) return PutDownTops(m.anchors, m.v, m.pos, m.P)
    val anchors = (sorted + tops).sorted()
    val v = segmentVelocity(m.kin.aCom, imu.t, anchors)
    return PutDownTops(anchors, v, segmentPosition(v, imu.t, anchors), power(m.kin.aCom, v, massKg))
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
    val apex = npMaxCol(pos, 2, iLow, iTopEnd + 1) - pos[iLow, 2]
    val speed = DoubleArray(iTop + 1 - iLow) {
        val i = iLow + it
        sqrt(v[i, 0] * v[i, 0] + v[i, 1] * v[i, 1] + v[i, 2] * v[i, 2])
    }
    val peakV = npMax(speed, 0, speed.size)
    val (lo, hi) = PLAUSIBLE_APEX_M
    if (apex < lo || apex > hi || peakV > PLAUSIBLE_SPEED_MS) flags.add("implausible") // false for NaN
    if (seg.putDown) flags.add("put_down") // no eccentric work or cycle time: they need the next low
    return RepMetrics(
        powerW = concentricPower(P, t, iLow, iTop),
        peakPowerW = if (peak > Double.NEGATIVE_INFINITY) peak else Double.NaN,
        peakVelocityMs = peakV,
        workConJ = work(P, t, iLow, iTop),
        workEccJ = if (seg.putDown) Double.NaN else work(P, t, iTopEnd, iEnd),
        apexM = apex,
        conDurationS = t[iTop] - t[iLow],
        cycleS = if (seg.putDown) Double.NaN else t[iEnd] - t[iLow],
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
