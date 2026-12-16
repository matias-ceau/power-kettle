package org.powerkettle.analysis

import java.math.BigDecimal
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.serialization.json.JsonObject

/*
 * End-to-end analysis of one run (spec §5-7), port of `pipeline.py`: the production chain of
 * every stage.
 *
 * [analyseRun] scales the run, calibrates (or carries a previous run's calibration over), divides
 * the accelerometer by the |g| measured at rest ([correctAccScale]), estimates orientation and
 * COM acceleration, finds anchors, integrates velocity / position (twice: before and after
 * [refineRests]), computes power, builds and classifies reps and sets, applies label corrections,
 * fills each rep's athlete-frame path and computes set and session metrics.
 *
 * Labels: a [RepLabel] keyed by the sensor sample index of a rep's low applies to the rep whose
 * low lies nearest to it, within LABEL_MATCH_S (two labels on one rep: the nearer wins). A label
 * overrides the classifier and adds the flag "relabelled". A kind other than snatch without a
 * hand gets hand "-"; a snatch without a hand keeps the classifier's hand if it was already a
 * snatch, else "?". A hand must fit the kind (L / R / ? for a snatch, "-" for swing and other),
 * else IllegalArgumentException (Python's ValueError). Labels that match no rep are ignored.
 *
 * Markers: [mapMarkers] places phone-clock markers on a run's sample index: the nearest packet
 * received at or before the marker (the first packet if none) plus the elapsed phone time x rate.
 *
 * [SessionResult.summary] is the JSON form (`Summary.kt`).
 */

const val ALGORITHM_VERSION = "3" // 2: put-down tops counted; 3: stretches split at unbridged gaps
val KINDS: List<String> = listOf("snatch", "swing", "other")
val SNATCH_HANDS: List<String> = listOf("L", "R", "?") // a snatch's hand; swing and other always have "-"
const val WARN_NOMINAL_RATE = "sample rate nominal (no status data)"
const val WARN_CARRIED_CALIBRATION = "calibration carried over from previous run"
const val PRE_CALIBRATION_WARN_S = 1.0 // more data than this before the calibration window: warning
const val LABEL_MATCH_S = 0.3 // a label applies to the rep whose low lies nearest, at most this far
const val GAP_TILT_MIN_S = 0.5 // anchored segment time needed to estimate the tilt error after a gap
const val GAP_TILT_STATIC_S = 0.1 // the static window closing a gap region: gravity averaged this long
const val GAP_TILT_MAX_ITER = 3 // tilt corrections after a gap, each on the anchors of the previous
const val GAP_TILT_STEP_DEG = 0.2 // a correction smaller than this ends the iteration
const val GAP_TILT_RESIDUAL_DEG = 2.0 // tilt error still estimated after the corrections: failed

/** Python's `f"{v:.1f}"`: the exact binary value rounded half to even (Java's `%.1f` rounds half up). */
private fun pyFixed1(v: Double): String = BigDecimal(v).setScale(1, RoundingMode.HALF_EVEN).toPlainString()

/**
 * [warning] when the orientation reference (`calib.still.first`) lies more than
 * PRE_CALIBRATION_WARN_S into the run (the samples before it are integrated backwards).
 */
fun preCalibrationWarning(calib: Calibration, fs: Double): List<String> {
    val s = calib.still.first / fs
    if (s <= PRE_CALIBRATION_WARN_S) return emptyList()
    return listOf("${pyFixed1(s)} s of data before the calibration window (orientation integrated backwards from it)")
}

/**
 * (calibration, [imu] with the accelerometer scale corrected, warnings) of a run (see
 * [analyseRun]); throws [CalibrationError] without a still window and without [prior].
 */
fun calibrateRun(
    imu: ImuData, bell: BellProfile, ccfg: CalibrationConfig, prior: Calibration? = null,
): Triple<Calibration, ImuData, MutableList<String>> {
    val warnings = ArrayList<String>()
    var calib: Calibration
    var corrected: ImuData
    try {
        calib = calibrate(imu, bell, ccfg)
        if (prior != null) calib = withMounting(calib, prior)
        corrected = correctAccScale(imu, calib)
    } catch (e: CalibrationError) {
        if (prior == null) throw e
        corrected = correctAccScale(imu, prior)
        calib = seededFromPrior(corrected, prior, staticMask(corrected))
        warnings.add(WARN_CARRIED_CALIBRATION)
    }
    warnings.addAll(calib.warnings)
    warnings.addAll(preCalibrationWarning(calib, corrected.fs))
    return Triple(calib, corrected, warnings)
}

data class AnalysisConfig(
    val calibration: CalibrationConfig = CalibrationConfig(),
    val anchors: AnchorConfig = AnchorConfig(),
    val classifier: ClassifierConfig = ClassifierConfig(),
    val powerFloorW: Double? = null,
)

/**
 * A label correction of one rep: [kind] and [hand] may be absent (null). [phoneMs], the phone
 * clock time of the label, picks the run of a multi-run session ([analyseSession]); a run's sample
 * indices restart at 0 after a box restart, so the key alone does not say which run it is in.
 * A label without [phoneMs] applies to every run of a session (as Python's command line passes the
 * same labels to each run); the app always sets [phoneMs].
 */
data class RepLabel(val kind: String? = null, val hand: String? = null, val phoneMs: Double? = null)

/**
 * Result of [analyseRun]. Beyond the session-level fields, [setMetrics] holds one [SetMetrics]
 * per set (computed with the config's power floor) and [t] the run's sample times in s (rep
 * start times in [summary]).
 */
class SessionResult(
    val calib: Calibration,
    val sets: List<SetResult>,
    val metrics: SessionMetrics,
    val durationS: Double,
    val warnings: List<String>,
    val algorithmVersion: String,
    val setMetrics: List<SetMetrics>,
    val t: DoubleArray,
) {
    /** JSON summary: session metrics, per-set metrics and per-rep scalar fields (Python's `summary()`). */
    fun summary(): JsonObject = summaryOf(this)
}

/** Outputs of the stages from orientation to power ([motionStages]). */
class Motion(
    /** (N, 4) world <- sensor. */
    val q: Mat,
    /** (N, 3) working gyro bias, rad/s. */
    val bias: Mat,
    val kin: Kinematics,
    /** [detectAnchors] (rests not yet refined). */
    val rawAnchors: List<Anchor>,
    /** Between the raw rests, with their forwards (θ planes). */
    val stretches: List<Stretch>,
    /** After [refineRests]. */
    val anchors: List<Anchor>,
    /** (N, 3) m/s. */
    val v: Mat,
    /** (N, 3) m. */
    val pos: Mat,
    /** (N,) W. */
    val P: DoubleArray,
    /** (N,) orientation after an unbridged gap, not corrected. */
    val suspect: BooleanArray,
    /** A suspect gap region reaches the last sample (more data may still correct it). */
    val suspectOpen: Boolean = false,
)

private fun stages(
    imu: ImuData, calib: Calibration, bell: BellProfile, cfg: AnalysisConfig,
    forward0: DoubleArray?, motion0: StretchMotion?, resets: Map<Int, DoubleArray>?,
): Motion {
    val o = estimateOrientation(imu, calib, resets = resets)
    val kin = comAcceleration(imu, o.q, calib, o.bias)
    val (raw, stretches) = detectAnchorsAndForwards(imu, o.q, kin, calib, cfg.anchors, forward0, motion0)
    val anchors = refinedAnchors(kin, imu, raw, cfg.anchors)
    val v = segmentVelocity(kin.aCom, imu.t, anchors)
    val pos = segmentPosition(v, imu.t, anchors)
    return Motion(o.q, o.bias, kin, raw, stretches, anchors, v, pos, power(kin.aCom, v, bell.massKg), BooleanArray(imu.t.size))
}

/**
 * [refineRests] on the position integrated on the [raw] anchors. A function of its own so that
 * velocity and position on the raw anchors are garbage before the chain integrates again (a
 * 30-minute run's (N, 3) arrays are 17 MB each).
 */
private fun refinedAnchors(kin: Kinematics, imu: ImuData, raw: List<Anchor>, acfg: AnchorConfig): List<Anchor> {
    val v = segmentVelocity(kin.aCom, imu.t, raw)
    return refineRests(raw, segmentPosition(v, imu.t, raw), acfg)
}

/**
 * Adds to [resets] the corrected orientation at the restart of each region of [regions] whose
 * tilt correction on [m] is at least GAP_TILT_STEP_DEG; true if any was added. A function of its
 * own so that no local of the caller's frame holds [m] while the chain re-runs.
 */
private fun addTiltResets(
    m: Motion, imu: ImuData, static: BooleanArray, regions: List<Triple<Int, Int, Int>>, resets: MutableMap<Int, DoubleArray>,
): Boolean {
    var changed = false
    for ((restart, lo, hi) in regions) {
        val (c, angle) = tiltCorrection(m, imu, static, restart, lo, hi)
        if (angle >= GAP_TILT_STEP_DEG) { // false for NaN
            resets[restart] = Quat.mul(c, m.q.row(restart))
            changed = true
        }
    }
    return changed
}

private val IDENTITY = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
private val Z = doubleArrayOf(0.0, 0.0, 1.0)

/**
 * (world rotation undoing the tilt error of the gap region [lo, hi), its angle in degrees),
 * (identity, NaN) without an estimate. The error E is constant over the region, so it is read
 * where it shows best: in the static window that ends the region (forward: starting at hi;
 * backward: ending at lo), as the angle between the mean measured specific force turned to the
 * world over its first GAP_TILT_STATIC_S and z; in a region still open, from the mean a_com over
 * its anchored segments ([anchoredMeanAcceleration]: g (E z - z)) if they last GAP_TILT_MIN_S.
 */
private fun tiltCorrection(m: Motion, imu: ImuData, static: BooleanArray, restart: Int, lo: Int, hi: Int): Pair<DoubleArray, Double> {
    val n = imu.t.size
    val k = max(1, Math.rint(GAP_TILT_STATIC_S * imu.fs).toInt())
    var from = -1
    var until = -1
    if (restart == lo && hi < n) { // forward region closed by a static window at hi
        var j = 0
        while (hi + j < n && static[hi + j]) j++
        val argmin = if (hi + j == n) 0 else j // np.argmin(static[hi:]): the first False, 0 if none
        from = hi
        until = hi + min(k, if (argmin != 0) argmin else n - hi)
    } else if (restart != lo && lo > 0) { // backward region closed by a static window ending at lo
        var last = lo - 1
        while (last >= 0 && static[last]) last--
        from = max(lo - k, last + 1)
        until = lo
    }
    val ez: DoubleArray
    if (from >= 0) {
        ez = nanmean(Quat.rotate(m.q.slice(from, until), imu.acc.slice(from, until)), 0, until - from) // E z, as the estimate turns measured "up"
    } else {
        val (mean, dur) = anchoredMeanAcceleration(m.kin.aCom, imu.t, m.anchors, lo, min(hi, n - 1))
        if (dur < GAP_TILT_MIN_S) return IDENTITY.copyOf() to Double.NaN
        ez = DoubleArray(3) { Z[it] + mean[it] / G } // E z (unnormalised)
    }
    if (!ez.all { it.isFinite() }) return IDENTITY.copyOf() to Double.NaN
    return Quat.fromTwoVectors(ez, Z) to Math.toDegrees(Quat.angleBetween(ez, Z))
}

/**
 * Orientation, COM acceleration, anchors, velocity / position, [refineRests], velocity / position
 * again on the refined anchors, and power (the chain of [analyseRun]; [forward0] and [motion0] as
 * in [detectAnchorsAndForwards]).
 *
 * Unbridged gaps ([gapRegions]): the rotation during the gap is lost, so the orientation after it
 * carries a constant world-frame error E until the next static window levels it. The tilt part of
 * E is estimated ([tiltCorrection]), the orientation is restarted at the region's first sample
 * (forward; its last, backward) with that tilt undone and the chain re-run, up to
 * GAP_TILT_MAX_ITER times. If no estimate is possible, or GAP_TILT_RESIDUAL_DEG remain, the
 * region's samples are marked `suspect` (reps over them get the flag "orientation"), and so are
 * those of a stretch piece whose θ plane falls back on a hint read across an unbridged gap
 * ([Stretch.hintAcrossGap]). [suspect0]: the orientation at sample 0 is already suspect (live):
 * so are the samples up to the first static one.
 */
fun motionStages(
    imu: ImuData, calib: Calibration, bell: BellProfile, cfg: AnalysisConfig,
    forward0: DoubleArray? = null, motion0: StretchMotion? = null, suspect0: Boolean = false,
): Motion = motionStagesWith(imu, calib, bell, cfg, forward0, motion0, suspect0, GAP_TILT_MAX_ITER)

/** [motionStages] with at most [gapTiltMaxIter] tilt corrections (the tests force 0). */
internal fun motionStagesWith(
    imu: ImuData, calib: Calibration, bell: BellProfile, cfg: AnalysisConfig,
    forward0: DoubleArray?, motion0: StretchMotion?, suspect0: Boolean, gapTiltMaxIter: Int,
): Motion {
    var mOrNull: Motion? = stages(imu, calib, bell, cfg, forward0, motion0, null)
    val n = imu.t.size
    val static = staticMask(imu)
    val regions = gapRegions(imu, min(calib.still.first, n - 1), static)
    val resets = LinkedHashMap<Int, DoubleArray>()
    for (iter in 0 until if (regions.isNotEmpty()) gapTiltMaxIter else 0) {
        if (!addTiltResets(mOrNull!!, imu, static, regions, resets)) break
        // Drop the previous chain's arrays before re-running it: two Motions of a 30-minute run
        // (~140 MB each) are not alive at once.
        mOrNull = null
        mOrNull = stages(imu, calib, bell, cfg, forward0, motion0, resets)
    }
    val m = mOrNull!!
    var open = false
    for ((restart, lo, hi) in regions) {
        if (!(tiltCorrection(m, imu, static, restart, lo, hi).second < GAP_TILT_RESIDUAL_DEG)) {
            java.util.Arrays.fill(m.suspect, lo, hi, true)
            open = open || hi == n
        }
    }
    for (st in m.stretches) if (st.hintAcrossGap) java.util.Arrays.fill(m.suspect, st.s0, st.s1, true)
    if (suspect0) {
        val firstStatic = static.indexOfFirst { it }
        java.util.Arrays.fill(m.suspect, 0, if (firstStatic >= 0) firstStatic else n, true)
    }
    return Motion(m.q, m.bias, m.kin, m.rawAnchors, m.stretches, m.anchors, m.v, m.pos, m.P, m.suspect, open)
}

/** (sample index, text) per phone-time marker (see the file comment); empty without packet times. */
fun mapMarkers(run: Run, markers: List<Pair<Double, String>>): List<Pair<Long, String>> {
    val pt = run.packetTimes
    if (pt.isEmpty()) return emptyList()
    val ms = DoubleArray(pt.size) { pt[it][0] }
    return markers.map { (t, text) ->
        val k = max(0, searchsortedRight(ms, t) - 1)
        Math.rint(pt[k][1] + (t - pt[k][0]) / 1000.0 * run.rateHz).toLong() to text
    }
}

/**
 * {rep position: label} for the [labels] (keyed by a low's sample index) whose nearest low in
 * [lows] (sample indices) lies within [maxDist] samples; the nearer label wins a rep (the first,
 * in the labels' order, on a tie).
 */
private fun matchLabels(lows: List<Long>, labels: Map<Long, RepLabel>, maxDist: Double): Map<Int, RepLabel> {
    if (lows.isEmpty()) return emptyMap()
    val best = HashMap<Int, Pair<Double, RepLabel>>()
    for ((key, lab) in labels) {
        var i = 0
        for (j in lows.indices) if (abs((lows[j] - key).toDouble()) < abs((lows[i] - key).toDouble())) i = j
        val d = abs((lows[i] - key).toDouble())
        val prev = best[i]
        if (d <= maxDist && (prev == null || d < prev.first)) best[i] = d to lab
    }
    return best.mapValues { it.value.second }
}

/** Python's `repr` of a str. */
private fun pyRepr(s: String): String =
    if ('\'' in s && '"' !in s) "\"" + s.replace("\\", "\\\\") + "\""
    else "'" + s.replace("\\", "\\\\").replace("'", "\\'") + "'"

/** Python's `repr` of a tuple of str. */
private fun pyTuple(items: List<String>): String =
    if (items.size == 1) "(${pyRepr(items[0])},)" else items.joinToString(", ", "(", ")") { pyRepr(it) }

private fun applyLabels(reps: List<Rep>, labels: Map<Long, RepLabel>, firstIndex: Long, fs: Double) {
    val matched = matchLabels(reps.map { firstIndex + it.iLow }, labels, LABEL_MATCH_S * fs)
    for (i in matched.keys.sorted()) {
        val r = reps[i]
        val lab = matched.getValue(i)
        val kind = lab.kind ?: r.kind
        require(kind in KINDS) { "label for rep $i: kind ${pyRepr(kind)} not in ${pyTuple(KINDS)}" }
        val hand = lab.hand ?: if (kind == "snatch") (if (r.kind == "snatch") r.hand else "?") else "-"
        val allowed = if (kind == "snatch") SNATCH_HANDS else listOf("-")
        require(hand in allowed) {
            "label for rep $i: hand ${pyRepr(hand)} invalid for kind ${pyRepr(kind)} (allowed: ${pyTuple(allowed)})"
        }
        r.kind = kind
        r.hand = hand
        r.flags.add("relabelled")
    }
}

/**
 * Analyse one run (every stage of spec §5-7).
 *
 * Calibration: from the run's first still window. [priorCalib] is the calibration of a previous
 * run of the session (a reconnect): its mounting is kept and only gyro bias and q0 come from the
 * run's still window ([withMounting]); without a still window, its gyro bias and |g| too, with q0
 * levelled on the first static samples ([seededFromPrior]) and a warning. Throws
 * [CalibrationError] when the run has no still window and no [priorCalib] is given, and
 * IllegalArgumentException on an empty run (Python: IndexError). The orientation is integrated
 * backwards over the samples before that reference; beyond 1 s a warning says how long they last.
 */
fun analyseRun(
    run: Run, bell: BellProfile = BellProfile(), cfg: AnalysisConfig = AnalysisConfig(),
    labels: Map<Long, RepLabel>? = null, priorCalib: Calibration? = null,
): SessionResult = analyseRunTimed(run, bell, cfg, labels, priorCalib) {}

/**
 * [analyseRun], calling [lap] with each stage's name as it finishes: "scaleRun", "calibrateRun",
 * "motionStages", "buildSets+paths+metrics" (the speed check times these).
 */
internal fun analyseRunTimed(
    run: Run, bell: BellProfile, cfg: AnalysisConfig, labels: Map<Long, RepLabel>?, priorCalib: Calibration?,
    lap: (String) -> Unit,
): SessionResult {
    require(run.n > 0) { "cannot analyse an empty run" }
    // the scaled data is not kept in a local of this frame: calibrateRun returns it with the
    // accelerometer corrected (a copy), so the uncorrected one is garbage during the motion stages
    val (calib, imu, warnings) = calibrateRun(scaleRunTimed(run, lap), bell, cfg.calibration, priorCalib)
    if (!run.rateEstimated) warnings.add(WARN_NOMINAL_RATE)
    lap("calibrateRun")
    val m = motionStages(imu, calib, bell, cfg).also { lap("motionStages") }
    return sessionResult(imu, calib, m, warnings, cfg, labels, bell).also { lap("buildSets+paths+metrics") }
}

private fun scaleRunTimed(run: Run, lap: (String) -> Unit): ImuData {
    val imu = scaleRun(run)
    lap("scaleRun")
    return imu
}

/** The rest of [analyseRun] after [motionStages]: sets, labels, paths and metrics. */
internal fun sessionResult(
    imu: ImuData, calib: Calibration, m: Motion, warnings: List<String>, cfg: AnalysisConfig, labels: Map<Long, RepLabel>?,
    bell: BellProfile,
): SessionResult {
    val pd = withPutDownTops(imu, calib, m, bell.massKg, cfg.anchors) // algorithm 2: a final rep put down from the top counts
    val sets = buildSets(pd.anchors, imu, m.q, calib, pd.v, pd.pos, pd.p, cfg.classifier, m.suspect)
    if (!labels.isNullOrEmpty()) applyLabels(sets.flatMap { it.reps }, labels, imu.firstIndex, imu.fs)

    val bounds = segmentSets(m.anchors) // one per run of non-rest anchors, as setStretches
    val stretches = setStretches(m.q, calib, m.anchors, cfg.anchors, imu, m.kin)
    for (s in sets) {
        val k = bounds.indexOf(s.iStart to s.iEnd)
        check(k >= 0) { "set (${s.iStart}, ${s.iEnd}) is not a run of anchors" }
        // the set's frame: per piece of its stretch where an unbridged gap splits it inside the
        // set (the heading differs on either side), each rep in the frame of its low's piece
        val pieces = stretches[k].filter { it.s1 > s.iStart && it.s0 <= s.iEnd }.ifEmpty { stretches[k].take(1) }
        val frames = pieces.map { p ->
            if (pieces.size == 1) athleteForward(pd.v, s.iStart..s.iEnd, p.forward)
            else athleteForward(pd.v, max(s.iStart, p.s0)..min(s.iEnd, p.s1 - 1), p.forward)
        }
        for (r in s.reps) {
            val fwd = frames[max(0, pieces.indexOfLast { it.s0 <= r.iLow })]
            r.path = repPath(pd.pos, RepSegment(r.iLow, r.iTop, r.iTopEnd, r.iEnd), fwd, fs = imu.fs)
        }
    }

    val t = imu.t
    val duration = if (t.isNotEmpty()) t[t.size - 1] - t[0] else 0.0
    return SessionResult(
        calib = calib, sets = sets, metrics = sessionMetrics(sets, duration, cfg.powerFloorW), durationS = duration,
        warnings = warnings.toList(), algorithmVersion = ALGORITHM_VERSION,
        setMetrics = sets.map { setMetrics(it, cfg.powerFloorW) }, t = t,
    )
}
