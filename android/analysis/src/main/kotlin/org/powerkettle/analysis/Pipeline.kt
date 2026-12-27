package org.powerkettle.analysis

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

const val ALGORITHM_VERSION = "5"
// 2: put-down tops counted; 3: stretches split at unbridged gaps; 4: gyro offset allowed at rest;
// 5: power from the detrended acceleration, implausible reps do not qualify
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

/**
 * [warning] when the orientation reference (`calib.still.first`) lies more than
 * PRE_CALIBRATION_WARN_S into the run (the samples before it are integrated backwards).
 */
fun preCalibrationWarning(calib: Calibration, fs: Double): List<String> {
    val s = calib.still.first / fs
    if (s <= PRE_CALIBRATION_WARN_S) return emptyList()
    return listOf("${pyFixed(s, 1)} s of data before the calibration window (orientation integrated backwards from it)")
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
    /** [segmentPower]; false: [power] on the acceleration as measured, as algorithm 4 and the Python (oracle tests). */
    val detrendPower: Boolean = true,
)

/** The power of the velocity [v] of [segmentVelocity] on [anchors], as [AnalysisConfig.detrendPower] says. */
internal fun AnalysisConfig.powerOf(aCom: Mat, v: Mat, t: DoubleArray, anchors: List<Anchor>, massKg: Double): DoubleArray =
    if (detrendPower) segmentPower(aCom, v, t, anchors, massKg) else power(aCom, v, massKg)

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
    /**
     * JSON summary: session metrics, per-set metrics and per-rep scalar fields (Python's
     * `summary()`). Sets are numbered from 0 within this run (`reps[].set`; [SessionAnalysis]
     * numbers them from 1 across the session); `t_*` are seconds from the run's first sample.
     */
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
    /** The [staticMask] of the data (null: not kept). */
    internal val static: BooleanArray? = null,
    /** The hand-held windows of [staticWindows] (null: not kept). */
    internal val heldWins: List<IntRange>? = null,
)

/**
 * What the motion stages read of the data alone, not of the orientation, computed once for every
 * pass of the chain: the [static] mask, the [staticWindows] (rests, hand-held) [wins], the stretch
 * splits [cuts] ([gapCuts]) and the unbridged gap [regions] ([gapRegions]).
 */
private class StaticData(imu: ImuData, calib: Calibration, cfg: AnalysisConfig, quiet: ((Int, Int) -> Boolean)? = null) {
    val static = staticMask(imu)
    val wins = staticWindows(imu, cfg.anchors, static, quiet)
    val regions = gapRegions(imu, min(calib.still.first, imu.t.size - 1), static)
    // gapCuts reads the regions at s0 = min(max(still.first, 0), n - 1): the same s0 when still.first >= 0
    val cuts = gapCuts(imu, calib, static, if (calib.still.first >= 0) regions else null)
}

/** One pass of [motionStagesWith]'s chain, up to the refined anchors (all a tilt iteration reads). */
private class StagesPass(
    val q: Mat, val bias: Mat, val kin: Kinematics, val raw: List<Anchor>, val stretches: List<Stretch>, val anchors: List<Anchor>,
)

private fun stages(
    imu: ImuData, calib: Calibration, cfg: AnalysisConfig, sd: StaticData, forward0: DoubleArray?, motion0: StretchMotion?,
    o: Pair<Mat, BiasSteps>,
): StagesPass {
    val (q, biasSteps) = o
    val bias = biasSteps.toMat(imu.t.size)
    val kin = comAcceleration(imu, q, calib, bias)
    val (raw, stretches) = detectAnchorsCore(
        imu, q, kin.aCom, kin.omegaW, kin.fNorm, calib, cfg.anchors, forward0, motion0, sd.static, sd.wins, sd.cuts,
    )
    return StagesPass(q, bias, kin, raw, stretches, refinedAnchors(kin.aCom, imu.t, raw, cfg.anchors))
}

/**
 * [refineRests] on the position integrated on the [raw] anchors: its vertical column alone, the
 * only one it reads (each column is integrated on its own, so the heights are those of the full
 * integration), and garbage before the chain integrates again.
 */
private fun refinedAnchors(aCom: Mat, t: DoubleArray, raw: List<Anchor>, acfg: AnchorConfig): List<Anchor> =
    refineRestsCol(raw, segmentPosition(segmentVelocityFrom(aCom, t, raw, 2), t, raw), 0, acfg)

/**
 * Adds to [resets] the corrected orientation at the restart of each region of [regions] whose
 * tilt correction on the chain's [q], [aCom] and [anchors] is at least GAP_TILT_STEP_DEG; true if
 * any was added. [aCom] and [anchors] may be null when every region is closed by a static window
 * ([closedWindow]): the estimate then reads [q] and the measured acceleration only.
 */
private fun addTiltResets(
    q: Mat, aCom: Mat?, anchors: List<Anchor>?, imu: ImuData, static: BooleanArray, regions: List<Triple<Int, Int, Int>>,
    resets: MutableMap<Int, DoubleArray>,
): Boolean {
    var changed = false
    for ((restart, lo, hi) in regions) {
        val (c, angle) = tiltCorrection(q, aCom, anchors, imu, static, restart, lo, hi)
        if (angle >= GAP_TILT_STEP_DEG) { // false for NaN
            resets[restart] = Quat.mul(c, q.row(restart))
            changed = true
        }
    }
    return changed
}

private val IDENTITY = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
private val Z = doubleArrayOf(0.0, 0.0, 1.0)

/**
 * The rows of the static window that closes the gap region ([restart], [lo], [hi]) whose tilt
 * error [tiltCorrection] reads there: forward, the window starting at [hi]; backward, the one
 * ending at [lo]; at most GAP_TILT_STATIC_S of it. Null for a region still open (no such window).
 * It depends on the [static] mask alone, never on the orientation.
 */
private fun closedWindow(static: BooleanArray, fs: Double, restart: Int, lo: Int, hi: Int): IntRange? {
    val n = static.size
    val k = max(1, Math.rint(GAP_TILT_STATIC_S * fs).toInt())
    if (restart == lo && hi < n) { // forward region closed by a static window at hi
        var j = 0
        while (hi + j < n && static[hi + j]) j++
        val argmin = if (hi + j == n) 0 else j // np.argmin(static[hi:]): the first False, 0 if none
        return hi until hi + min(k, if (argmin != 0) argmin else n - hi)
    } else if (restart != lo && lo > 0) { // backward region closed by a static window ending at lo
        var last = lo - 1
        while (last >= 0 && static[last]) last--
        return max(lo - k, last + 1) until lo
    }
    return null
}

/**
 * (world rotation undoing the tilt error of the gap region [lo, hi), its angle in degrees),
 * (identity, NaN) without an estimate, from the chain's [q], [aCom] and (refined) [anchors]. The
 * error E is constant over the region, so it is read where it shows best: in the static window
 * that ends the region ([closedWindow]; forward: starting at hi; backward: ending at lo), as the
 * angle between the mean measured specific force turned to the world over its first
 * GAP_TILT_STATIC_S and z ([aCom] and [anchors] are not read); in a region still open, from the
 * mean a_com over its anchored segments ([anchoredMeanAcceleration]: g (E z - z)) if they last
 * GAP_TILT_MIN_S.
 */
private fun tiltCorrection(
    q: Mat, aCom: Mat?, anchors: List<Anchor>?, imu: ImuData, static: BooleanArray, restart: Int, lo: Int, hi: Int,
): Pair<DoubleArray, Double> {
    val n = imu.t.size
    val win = closedWindow(static, imu.fs, restart, lo, hi)
    val ez: DoubleArray
    if (win != null) {
        val from = win.first
        val until = win.last + 1
        ez = nanmean(Quat.rotate(q.slice(from, until), imu.acc.slice(from, until)), 0, until - from) // E z, as the estimate turns measured "up"
    } else {
        val (mean, dur) = anchoredMeanAcceleration(aCom!!, imu.t, anchors!!, lo, min(hi, n - 1))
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

/**
 * [motionStages] with at most [gapTiltMaxIter] tilt corrections (the tests force 0); [quiet] as in
 * [staticWindows] (live analysis); [probe]: tests. Velocity, position and power are integrated
 * once, on the final pass (a tilt iteration does not read them).
 */
internal fun motionStagesWith(
    imu: ImuData, calib: Calibration, bell: BellProfile, cfg: AnalysisConfig,
    forward0: DoubleArray?, motion0: StretchMotion?, suspect0: Boolean, gapTiltMaxIter: Int,
    quiet: ((Int, Int) -> Boolean)? = null, probe: TiltProbe? = null,
): Motion {
    val n = imu.t.size
    val sd = StaticData(imu, calib, cfg, quiet)
    val static = sd.static
    val m = tiltCorrected(
        imu, sd, gapTiltMaxIter, prepare = { OrientationPrep(imu, calib, static) },
        run = { o -> stages(imu, calib, cfg, sd, forward0, motion0, o) }, probe = probe,
    ) { c, resets -> addTiltResets(c.q, c.kin.aCom, c.anchors, imu, static, sd.regions, resets) }
    val v = segmentVelocity(m.kin.aCom, imu.t, m.anchors)
    val pos = segmentPosition(v, imu.t, m.anchors)
    val p = cfg.powerOf(m.kin.aCom, v, imu.t, m.anchors, bell.massKg)
    val suspect = BooleanArray(n)
    val open = markSuspect(suspect, m.q, m.kin.aCom, m.anchors, m.stretches, imu, static, sd.regions)
    if (suspect0) {
        val firstStatic = static.indexOfFirst { it }
        java.util.Arrays.fill(suspect, 0, if (firstStatic >= 0) firstStatic else n, true)
    }
    return Motion(
        m.q, m.bias, m.kin, m.raw, m.stretches, m.anchors, v, pos, p, suspect, open, static = static, heldWins = sd.wins.second,
    )
}

/**
 * Test hooks of [tiltCorrected]: [fullChain] forces the chain per iteration (as a region still
 * open does), [onResets] sees the resets after each iteration that added any.
 */
internal class TiltProbe(val fullChain: Boolean = false, val onResets: (Map<Int, DoubleArray>) -> Unit = {})

/**
 * The chain [run] on the orientation ([prepare], then [OrientationPrep.integrate] with the
 * orientation resets, none at first), re-run with tilt corrections after the unbridged gaps of
 * [sd]'s regions while [addResets] adds any, at most [maxIter] times.
 *
 * When every region is closed by a static window ([closedWindow]), an estimate reads the
 * orientation (at the region's restart and over that window) and the measured acceleration only,
 * so the iterations re-estimate the orientation alone ([closedRegionsOrientation]) and the chain
 * runs once, on the orientation integrated with the final resets: the resets are those the full
 * chain would add at each iteration, and the chain the one it would end with. A region still open
 * (its estimate needs the chain's anchors) keeps the full chain per iteration.
 *
 * Not inline: the lambdas' parameters would be locals of the caller's frame, keeping a dropped
 * chain alive.
 */
private fun <C : Any> tiltCorrected(
    imu: ImuData, sd: StaticData, maxIter: Int, prepare: () -> OrientationPrep, run: (Pair<Mat, BiasSteps>) -> C,
    probe: TiltProbe? = null, addResets: (C, MutableMap<Int, DoubleArray>) -> Boolean,
): C {
    val regions = sd.regions
    val iterations = if (regions.isNotEmpty()) maxIter else 0
    val resets = LinkedHashMap<Int, DoubleArray>()
    val windows = regions.map { (restart, lo, hi) -> closedWindow(sd.static, imu.fs, restart, lo, hi) }
    if (probe?.fullChain != true && windows.all { it != null }) {
        // The prepared data (its 17 MB gyro array for 30 minutes) is made inside, so it is garbage
        // once that returns: an argument evaluated here could be spilled to a local of this frame
        // (Kotlin does so before an inline lambda argument) and stay alive while the chain runs.
        val closed = windows.map { it!! }
        return run(closedRegionsOrientation(prepare, imu, sd.static, regions, closed, iterations, resets, probe))
    }
    var chain: C? = run(prepare().integrate(null))
    for (iter in 0 until iterations) {
        if (!addResets(chain!!, resets)) break
        probe?.onResets?.invoke(resets)
        // Drop the previous chain's arrays before re-running it: two chains of a 30-minute run
        // are not alive at once.
        chain = null
        chain = run(prepare().integrate(resets))
    }
    return chain!!
}

/**
 * The orientation-only iterations of [tiltCorrected] (every region closed by its static window
 * [windows]), on the data [prepare] gives: each integrates again only the rows its estimates read (the region's restart and
 * window, [OrientationPrep.integrateRows]), into the first pass's array; the orientation on the
 * final [resets] (every row) is returned.
 */
private fun closedRegionsOrientation(
    prepare: () -> OrientationPrep, imu: ImuData, static: BooleanArray, regions: List<Triple<Int, Int, Int>>, windows: List<IntRange>,
    iterations: Int, resets: MutableMap<Int, DoubleArray>, probe: TiltProbe?,
): Pair<Mat, BiasSteps> {
    val prep = prepare()
    val o = prep.integrate(null)
    val rows = regions.mapIndexed { k, (restart, _, _) -> min(restart, windows[k].first)..max(restart, windows[k].last) }
    var added = false
    for (iter in 0 until iterations) {
        if (!addTiltResets(o.first, null, null, imu, static, regions, resets)) break
        probe?.onResets?.invoke(resets)
        added = true
        for (r in rows) prep.integrateRows(o.first, resets, r.first, r.last)
    }
    if (added) prep.integrate(resets, into = o.first) // every row, on the final resets
    return o
}

/**
 * Marks in [suspect] the samples of the gap regions whose tilt error is not corrected (no
 * estimate, or GAP_TILT_RESIDUAL_DEG left on the final chain [q], [aCom], [anchors]) and those of
 * the [stretches] pieces whose θ plane is the hint read across a gap; true if a region left
 * suspect reaches the last sample.
 */
private fun markSuspect(
    suspect: BooleanArray, q: Mat, aCom: Mat, anchors: List<Anchor>, stretches: List<Stretch>, imu: ImuData,
    static: BooleanArray, regions: List<Triple<Int, Int, Int>>,
): Boolean {
    val n = imu.t.size
    var open = false
    for ((restart, lo, hi) in regions) {
        if (!(tiltCorrection(q, aCom, anchors, imu, static, restart, lo, hi).second < GAP_TILT_RESIDUAL_DEG)) {
            java.util.Arrays.fill(suspect, lo, hi, true)
            open = open || hi == n
        }
    }
    for (st in stretches) if (st.hintAcrossGap) java.util.Arrays.fill(suspect, st.s0, st.s1, true)
    return open
}

/** One run of the batch's chain ([batchMotion]): what the motion stages keep for the rest of it. */
private class BatchPass(
    val q: Mat, val omegaW: Mat, val aCom: Mat, val raw: List<Anchor>, val stretches: List<Stretch>, val anchors: List<Anchor>,
)

/**
 * The motion stages of [stages] for the batch, lean: no working-bias, alpha or |f| array, and no
 * velocity / position / power (integrated once, after the put-down tops, in [batchResult]).
 */
private fun batchPass(imu: ImuData, calib: Calibration, cfg: AnalysisConfig, sd: StaticData, o: Pair<Mat, BiasSteps>): BatchPass {
    val (q, bias) = o
    val omegaW = worldOmega(imu, q, bias)
    val aCom = comAccelerationFrom(imu, q, calib, omegaW, null)
    val (raw, stretches) = detectAnchorsCore(imu, q, aCom, omegaW, null, calib, cfg.anchors, null, null, sd.static, sd.wins, sd.cuts)
    return BatchPass(q, omegaW, aCom, raw, stretches, refinedAnchors(aCom, imu.t, raw, cfg.anchors))
}

/**
 * The orientation resets of the batch's gap tilt correction ([tiltCorrected]) after each iteration
 * that added any (tests): [fullChain] true re-runs the chain per iteration, false lets
 * [tiltCorrected] choose (the orientation alone when every region is closed).
 */
internal fun gapTiltResets(imu: ImuData, calib: Calibration, cfg: AnalysisConfig, fullChain: Boolean): List<Map<Int, DoubleArray>> {
    val sd = StaticData(imu, calib, cfg)
    val out = ArrayList<Map<Int, DoubleArray>>()
    tiltCorrected(
        imu, sd, GAP_TILT_MAX_ITER, prepare = { OrientationPrep(imu, calib, sd.static) },
        run = { o -> batchPass(imu, calib, cfg, sd, o) },
        probe = TiltProbe(fullChain) { r -> out.add(r.mapValues { it.value.copyOf() }) },
    ) { c, resets -> addTiltResets(c.q, c.aCom, c.anchors, imu, sd.static, sd.regions, resets) }
    return out
}

/** Whether every unbridged gap region of [imu] is closed by a static window (tests: the orientation-only iteration applies). */
internal fun gapRegionsClosed(imu: ImuData, calib: Calibration, cfg: AnalysisConfig): Boolean {
    val sd = StaticData(imu, calib, cfg)
    return sd.regions.all { (restart, lo, hi) -> closedWindow(sd.static, imu.fs, restart, lo, hi) != null }
}

/**
 * What the batch needs of a run after the motion stages: the sample times [t] (rate [fs]), the
 * [valid] and [saturated] masks and [firstIndex] of its [ImuData] (not its accelerometer and gyro),
 * the orientation [q], [aCom], the chain's [stretches] and refined [anchors], the [suspect] mask,
 * the hand-held static windows [heldWins] and, per set, the pieces of its stretch ([setPieces],
 * [setStretches]).
 */
private class BatchMotion(
    val t: DoubleArray, val valid: BooleanArray, val saturated: BooleanArray, val fs: Double, val firstIndex: Long,
    val q: Mat, val aCom: Mat, val stretches: List<Stretch>, val anchors: List<Anchor>, val suspect: BooleanArray,
    val heldWins: List<IntRange>, val setPieces: List<List<Stretch>>,
)

/**
 * [motionStages] for [analyseRun] (no forward0 / motion0 / suspect0), keeping only what the rest of
 * the batch reads ([BatchMotion]): the arrays that only the stages need (working bias, omegaW,
 * alpha, |f|, the accelerometer and gyro) are garbage once it returns. The static mask, static
 * windows and gap cuts are computed once ([StaticData]), the stretches per set are the chain's own
 * unless a rest was re-labelled ([setStretchesCore]).
 */
private fun batchMotion(imu: ImuData, calib: Calibration, cfg: AnalysisConfig): BatchMotion {
    val n = imu.t.size
    val sd = StaticData(imu, calib, cfg)
    val static = sd.static
    val regions = sd.regions
    val p = tiltCorrected(
        imu, sd, GAP_TILT_MAX_ITER, prepare = { OrientationPrep(imu, calib, static) },
        run = { o -> batchPass(imu, calib, cfg, sd, o) },
    ) { c, resets -> addTiltResets(c.q, c.aCom, c.anchors, imu, static, regions, resets) }
    val suspect = BooleanArray(n)
    markSuspect(suspect, p.q, p.aCom, p.anchors, p.stretches, imu, static, regions)
    val heldWins = sd.wins.second
    val pieces = setStretchesCore(
        p.q, calib, p.anchors, cfg.anchors, imu, p.aCom, p.omegaW, static, heldWins, p.raw to p.stretches, sd.cuts,
    )
    return BatchMotion(
        imu.t, imu.valid, imu.saturated, imu.fs, imu.firstIndex, p.q, p.aCom, p.stretches, p.anchors, suspect, heldWins, pieces,
    )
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
 * "motionStages", "buildSets+paths+metrics" (the speed check times these; velocity, position and
 * power are integrated in the last, once the put-down tops are known).
 */
internal fun analyseRunTimed(
    run: Run, bell: BellProfile, cfg: AnalysisConfig, labels: Map<Long, RepLabel>?, priorCalib: Calibration?,
    lap: (String) -> Unit,
): SessionResult {
    require(run.n > 0) { "cannot analyse an empty run" }
    val (calib, m, warnings) = calibratedMotion(run, bell, cfg, priorCalib, lap)
    lap("motionStages") // here: the scaled data is garbage once calibratedMotion has returned
    if (!run.rateEstimated) warnings.add(WARN_NOMINAL_RATE)
    return batchResult(m, calib, warnings, cfg, labels, bell).also { lap("buildSets+paths+metrics") }
}

/**
 * Scale, calibrate and the motion stages of [analyseRun] ([lap] after the first two). The scaled
 * data lives in this frame only: [calibrateRun] returns it with the accelerometer corrected (a
 * copy, so the uncorrected one is garbage during the motion stages), and only the parts
 * [BatchMotion] keeps outlive it.
 */
private fun calibratedMotion(
    run: Run, bell: BellProfile, cfg: AnalysisConfig, priorCalib: Calibration?, lap: (String) -> Unit,
): Triple<Calibration, BatchMotion, MutableList<String>> {
    val (calib, imu, warnings) = calibrateRun(scaleRunTimed(run, lap), bell, cfg.calibration, priorCalib)
    lap("calibrateRun")
    return Triple(calib, batchMotion(imu, calib, cfg), warnings)
}

private fun scaleRunTimed(run: Run, lap: (String) -> Unit): ImuData {
    val imu = scaleRun(run)
    lap("scaleRun")
    return imu
}

/** The rest of [analyseRun] after [motionStages] (a [Motion] of [imu]): sets, labels, paths and metrics. */
internal fun sessionResult(
    imu: ImuData, calib: Calibration, m: Motion, warnings: List<String>, cfg: AnalysisConfig, labels: Map<Long, RepLabel>?,
    bell: BellProfile,
): SessionResult {
    val bm = BatchMotion(
        imu.t, imu.valid, imu.saturated, imu.fs, imu.firstIndex, m.q, m.kin.aCom, m.stretches, m.anchors, m.suspect,
        staticWindows(imu, cfg.anchors).second, setStretches(m.q, calib, m.anchors, cfg.anchors, imu, m.kin),
    )
    return batchResult(bm, calib, warnings, cfg, labels, bell)
}

/** Sets, labels, paths and metrics of a run from its [BatchMotion]. */
private fun batchResult(
    m: BatchMotion, calib: Calibration, warnings: List<String>, cfg: AnalysisConfig, labels: Map<Long, RepLabel>?,
    bell: BellProfile,
): SessionResult {
    val t = m.t
    // algorithm 2: a final rep put down from the top counts
    val anchors = withTops(m.anchors, putDownTops(t, m.fs, calib, m.q, m.aCom, m.anchors, m.stretches, cfg.anchors) { m.heldWins })
    val v = segmentVelocity(m.aCom, t, anchors)
    val pos = segmentPosition(v, t, anchors)
    val sets = buildSets(anchors, t, m.valid, m.saturated, m.q, calib, v, pos, cfg.powerOf(m.aCom, v, t, anchors, bell.massKg), cfg.classifier, m.suspect)
    if (!labels.isNullOrEmpty()) applyLabels(sets.flatMap { it.reps }, labels, m.firstIndex, m.fs)

    val bounds = segmentSets(m.anchors) // one per run of non-rest anchors, as setStretches
    val stretches = m.setPieces
    for (s in sets) {
        val k = bounds.indexOf(s.iStart to s.iEnd)
        check(k >= 0) { "set (${s.iStart}, ${s.iEnd}) is not a run of anchors" }
        // the set's frame: per piece of its stretch where an unbridged gap splits it inside the
        // set (the heading differs on either side), each rep in the frame of its low's piece
        val pieces = stretches[k].filter { it.s1 > s.iStart && it.s0 <= s.iEnd }.ifEmpty { stretches[k].take(1) }
        val frames = pieces.map { p ->
            if (pieces.size == 1) athleteForward(v, s.iStart..s.iEnd, p.forward)
            else athleteForward(v, max(s.iStart, p.s0)..min(s.iEnd, p.s1 - 1), p.forward)
        }
        for (r in s.reps) {
            val fwd = frames[max(0, pieces.indexOfLast { it.s0 <= r.iLow })]
            r.path = repPath(pos, RepSegment(r.iLow, r.iTop, r.iTopEnd, r.iEnd), fwd, fs = m.fs)
        }
    }

    val duration = if (t.isNotEmpty()) t[t.size - 1] - t[0] else 0.0
    return SessionResult(
        calib = calib, sets = sets, metrics = sessionMetrics(sets, duration, cfg.powerFloorW), durationS = duration,
        warnings = warnings.toList(), algorithmVersion = ALGORITHM_VERSION,
        setMetrics = sets.map { setMetrics(it, cfg.powerFloorW) }, t = t,
    )
}
