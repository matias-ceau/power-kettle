package org.powerkettle.analysis

import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Zero-velocity anchors: backswing turnarounds (lows), swing tops, snatch lockouts, floor rests
 * (port of `anchors.py`; its module docstring is the full account).
 *
 * Velocity is integrated between consecutive anchors and detrended to zero at both ends, so a
 * false or missed anchor corrupts the reps around it.
 *
 * Sagittal tilt θ: the angle of the world bell-up vector u = R·up_s inside the vertical plane
 * that contains the athlete's forward, positive when bell-up leans forward:
 * θ = atan2(u · forward, u · z). Swing: θ ≈ +40° at the backswing, −90° at the top. Snatch: +40°
 * at the backswing, −30° mid-pull and on the drop, +20° at the lockout.
 *
 * Forward (the θ plane), per stretch between rests (`motionForward`): the principal axis
 * (uncentred) of the horizontal part of u over the stretch's valid samples (in a swing or snatch
 * u sweeps the sagittal plane). Its sign comes from the motion too: at a backswing low the bell
 * is reversed hard from moving back to moving forward, so the mean COM acceleration along the
 * forward at the θ maxima (prominence ≥ prominenceDeg, outside hand-held windows) is large and
 * positive under the right sign and ≈ 0 under the wrong one; the sign whose value exceeds the
 * other's by SIGN_MIN_ACC wins. The eigenvector's own sign (arbitrary, and not always numpy's)
 * never reaches the result: a sign decided from the cues (signRef) is the same for either sign of
 * the axis (negating the axis swaps the two cues), and an undecided one follows the hint. Where no
 * θ maximum qualifies under either sign, the sign is undecided here, unlike the Python (see
 * `peakSign`).
 *
 * The rest-based forward (`restForward`) is the fallback, for a stretch with fewer than
 * MOTION_MIN_SAMPLES samples rotating faster than MOTION_OMEGA_MIN, and for the sign when the
 * accelerations do not decide it: at a floor rest the front flat faces the lifter, so forward =
 * −horizontal(R·out_s), averaged over the rest window; each stretch's fallback is the forward of
 * the rest before it (the calibration window before the first rest), its axis re-read at every
 * rest, its sign kept continuous with the previous fallback; a rest where the bell does not stand
 * upright (mean bell-up within forwardUprightMaxDeg of vertical) keeps the previous one.
 *
 * Sets in anchor terms: a set is the run of anchors between two rest anchors. It opens and closes
 * with a low; a top anchor is only placed between two consecutive lows with no rest between them,
 * so a rest is always next to a low or another rest, never a top. Known limits: see `anchors.py`.
 *
 * Unbridged gaps (algorithm 3, not in the Python): the rotation during a gap that orientation
 * cannot bridge ([gapRegions]) is lost, so the heading on the far side of it (seen from the
 * calibration window) is off by an unknown yaw, up to ~90° for a gap mid snatch pull. A stretch
 * holding such a gap is therefore split there into pieces, each with its own motion sums, axis
 * and sign (and the stretch's rest-based hint): one shared θ plane would follow the heading of the
 * longer side and lose the reps of the other. Anchors are still found over the whole stretch, θ
 * of each sample in the plane of its piece, so the rep holding the gap keeps its low and top.
 *
 * Index windows: a static run [a, b) is the IntRange `a until b`; anchors and the rests given to
 * `stretchForwards` use inclusive (i0, i1) = (first, last).
 */

const val LOW_GATE_HALF_S = 0.025 // the |f| gate of a low looks this far (±10 samples at 400 Hz) around it
const val HELD_MARGIN_S = 0.05 // no low this close to a hand-held static window (θ plateau edges)
const val MOTION_OMEGA_MIN = 1.0 // rad/s: a sample rotating this fast counts towards the motion axis
const val MOTION_MIN_SAMPLES = 50 // fewer such samples in a stretch: the rest-based forward is used
const val SIGN_MIN_ACC = 2.0 // m/s^2: margin by which the motion decides the forward's sign

data class AnchorConfig(
    val prominenceDeg: Double = 30.0, // a low must stand out of θ by this much (hysteresis)
    val lowMinFG: Double = 1.3, // |f| at a low, in g (the arm pulls the bell out of the backswing)
    val staticMinS: Double = 0.08, // shortest static window considered (lockout / rest; staticMask itself needs 0.1 s)
    val restMinS: Double = 2.0,
    val tremorBand: Pair<Double, Double> = 4.0 to 12.0, // Hz, physiological tremor
    val tremorRmsMax: Double = 0.02, // m/s^2, band RMS of f above which a static window is hand-held
    val floorMaxHeightM: Double = 0.8, // a rest this high above its low is a lockout
    val forwardUprightMaxDeg: Double = 20.0, // a rest gives a forward only if the bell is this upright
)

enum class AnchorKind(val label: String) { LOW("low"), TOP_SWING("top_swing"), TOP_LOCKOUT("top_lockout"), REST("rest") }

/** A zero-velocity anchor over samples [i0, i1] (inclusive; i0 == i1 for a low or a top_swing). Ordered by (i0, i1, kind label). */
data class Anchor(val i0: Int, val i1: Int, val kind: AnchorKind) : Comparable<Anchor> {
    override fun compareTo(other: Anchor): Int = compareValuesBy(this, other, { it.i0 }, { it.i1 }, { it.kind.label })
}

/**
 * Sums over (the first part of) a stretch between rests that its forward comes from: [uu] the
 * 2x2 (row-major) Σ u_h u_hᵀ over the valid samples (u_h the horizontal part of world bell-up),
 * [moving] the valid samples with |ω| > MOTION_OMEGA_MIN, [signRef] the forward whose sign the
 * motion decided (null: undecided).
 */
class StretchMotion(val uu: DoubleArray, val moving: Int, val signRef: DoubleArray?)

/**
 * Samples [s0, s1) between rests (or a piece of them, split at an unbridged gap: see the file
 * comment), their rest-based [hint] (fallback) and their [forward] (θ plane). [afterGap]: the
 * piece starts at an unbridged gap and continues the stretch of the piece before it.
 * [hintAcrossGap]: the forward, or its sign, is the hint's (too few moving samples, or the sign
 * undecided), and the hint was read across an unbridged gap from the piece (under another heading):
 * the θ plane is unknown, and the pipeline marks the piece's samples orientation-suspect.
 */
class Stretch(
    val s0: Int, val s1: Int, val hint: DoubleArray, val forward: DoubleArray, val motion: StretchMotion,
    val afterGap: Boolean = false, val hintAcrossGap: Boolean = false,
)

/**
 * RMS (m/s^2) of the [band] (Hz, inclusive) content of the specific force over the window [acc]
 * (n, 3), combined over the three axes: each axis is linearly detrended and Hann-tapered, and the
 * band power is read from the DFT and corrected for the taper's power loss.
 */
fun tremorRms(acc: Mat, fs: Double, band: Pair<Double, Double>): Double =
    tremorRmsUntil(acc, fs, band, Double.POSITIVE_INFINITY, null)

/**
 * `tremorRms(acc, fs, band) <= max` (a static window quiet enough for a rest), stopping after the
 * first axis whose running RMS already exceeds [max]. Equal to the comparison for every input:
 * each axis adds a band power that is a sum of squares (>= 0) or NaN; while no NaN has appeared,
 * the IEEE sum of non-negative terms never decreases (a + b >= a for b >= 0 under round to
 * nearest), and the RMS taken of it (x 2, / n^2, / (w2 / n) with w2 > 0, sqrt: each correctly
 * rounded and monotone) never decreases either. So a running RMS > max implies a full RMS >= it
 * > max, or a NaN full RMS: "not quiet" both ways. A NaN running RMS never exceeds max, so a NaN
 * goes on to the full value, which is NaN, and NaN <= max is false; +inf exceeds any finite max,
 * as the full +inf or NaN fails it; a NaN [max] is never exceeded, so the full value decides.
 * [twiddles]: the FFT tables' cache of the caller (null: made anew).
 */
internal fun tremorQuiet(acc: Mat, fs: Double, band: Pair<Double, Double>, max: Double, twiddles: FftTwiddles? = null): Boolean =
    tremorRmsUntil(acc, fs, band, max, twiddles) <= max

/** [tremorRms], or the running RMS after the first axis where it exceeds [stop] (see [tremorQuiet]). */
private fun tremorRmsUntil(acc: Mat, fs: Double, band: Pair<Double, Double>, stop: Double, twiddles: FftTwiddles?): Double {
    val n = acc.rows
    if (n < 3) return 0.0
    val x = DoubleArray(n) { it.toDouble() }
    val w = hanning(n)
    var w2 = 0.0
    for (v in w) w2 += v * v
    val y = DoubleArray(n)
    val resid = DoubleArray(n)
    val plan = BandPowerPlan(n, fs, band.first, band.second, twiddles = twiddles) // one plan for the three axes
    var total = 0.0
    for (c in 0 until acc.cols) {
        for (i in 0 until n) y[i] = acc.data[i * acc.cols + c]
        val (slope, icpt) = polyfitLine(x, y)
        for (i in 0 until n) resid[i] = (y[i] - (x[i] * slope + icpt)) * w[i]
        total += plan.power(resid)
        val rms = sqrt(2.0 * total / (n.toDouble() * n) / (w2 / n))
        if (rms > stop) return rms
    }
    return sqrt(2.0 * total / (n.toDouble() * n) / (w2 / n))
}

/** θ (rad, in (−π, π]) of every sample of [up] (world bell-up, (N, 3)) in the plane of [f], over rows [from, until). */
private fun tilt(up: Mat, f: DoubleArray, from: Int, until: Int): DoubleArray {
    val d = up.data
    return DoubleArray(until - from) {
        val o = 3 * (from + it)
        atan2(d[o] * f[0] + d[o + 1] * f[1] + d[o + 2] * f[2], d[o + 2])
    }
}

/** (N,) signed tilt θ (rad) of bell-up in the vertical plane containing [forwardW] (unit, horizontal), positive when bell-up leans forward. */
fun sagittalTilt(quats: Mat, calib: Calibration, forwardW: DoubleArray): DoubleArray =
    tilt(Quat.rotate(quats, calib.upS), forwardW, 0, quats.rows)

/** Mean of `rotate(quats[i], v)` over rows [i0, i1]. */
private fun meanRotated(quats: Mat, v: DoubleArray, i0: Int, i1: Int): DoubleArray {
    val r = Quat.rotate(quats.slice(i0, min(i1 + 1, quats.rows)), v).data
    val s = DoubleArray(3)
    for (o in r.indices step 3) { s[0] += r[o]; s[1] += r[o + 1]; s[2] += r[o + 2] }
    val k = (r.size / 3).toDouble()
    return doubleArrayOf(s[0] / k, s[1] / k, s[2] / k)
}

/** Bell-up tilt from vertical (degrees) of the mean bell-up over [i0, i1]. */
private fun windowTiltDeg(quats: Mat, calib: Calibration, i0: Int, i1: Int): Double {
    val up = meanRotated(quats, calib.upS, i0, i1)
    return Math.toDegrees(atan2(hypot(up[0], up[1]), up[2]))
}

/** −horizontal(R·out_s) averaged over [i0, i1], unit; null unless bell-up is within [uprightMaxDeg] of vertical there. */
private fun windowForward(quats: Mat, calib: Calibration, i0: Int, i1: Int, uprightMaxDeg: Double): DoubleArray? {
    if (windowTiltDeg(quats, calib, i0, i1) > uprightMaxDeg) return null // NaN tilt passes, as in Python
    val out = meanRotated(quats, calib.outS, i0, i1)
    val nrm = sqrt(out[0] * out[0] + out[1] * out[1])
    return doubleArrayOf(-out[0] / nrm, -out[1] / nrm, 0.0)
}

/**
 * Unit horizontal forward −horizontal(R·out_s), averaged over the rest window. Throws
 * [IllegalArgumentException] unless the bell stands upright there (mean bell-up within
 * [uprightMaxDeg] of vertical); a bell lying on its side or a flat gives no forward.
 */
fun restForward(
    quats: Mat, calib: Calibration, rest: Anchor, uprightMaxDeg: Double = AnchorConfig().forwardUprightMaxDeg,
): DoubleArray = windowForward(quats, calib, rest.i0, rest.i1, uprightMaxDeg)
    ?: throw IllegalArgumentException(
        "rest ${rest.i0}..${rest.i1}: bell-up ${Math.round(windowTiltDeg(quats, calib, rest.i0, rest.i1))}° from " +
            "vertical (not standing upright), forward undefined")

private fun neg(v: DoubleArray) = DoubleArray(v.size) { -v[it] }

/**
 * Forward of the calibration window (or [first], when given), then of each rest (inclusive
 * ranges) in order: the rest's own axis with its sign kept continuous with the previous forward;
 * the previous forward where the rest gives none (bell not upright).
 */
private fun forwardChain(
    quats: Mat, calib: Calibration, rests: List<IntRange>, uprightMaxDeg: Double, first: DoubleArray?,
): Pair<DoubleArray, List<DoubleArray>> {
    val start = first?.copyOf()
        ?: windowForward(quats, calib, calib.still.first, calib.still.last, uprightMaxDeg)
        ?: doubleArrayOf(1.0, 0.0, 0.0) // calibration defines world +x as forward
    var prev = start
    val chain = ArrayList<DoubleArray>(rests.size)
    for (r in rests) {
        var f = windowForward(quats, calib, r.first, r.last, uprightMaxDeg)
        f = if (f == null) prev else if (dot3(f, prev) < 0.0) neg(f) else f
        chain.add(f)
        prev = f
    }
    return start to chain
}

private fun horizontal(v: DoubleArray): DoubleArray {
    val nrm = sqrt(v[0] * v[0] + v[1] * v[1])
    return doubleArrayOf(v[0] / nrm, v[1] / nrm, 0.0)
}

/** Topographic prominence of the peak th[i] (edges bound the search, as scipy's peak_prominences); NaN as in the Python. */
private fun prominence(th: DoubleArray, i: Int): Double {
    val v = th[i]
    var start = 0
    for (j in i - 1 downTo 0) if (th[j] > v) { start = j + 1; break }
    var stop = th.size
    for (j in i + 1 until th.size) if (th[j] > v) { stop = j; break }
    val left = npMin(th, start, i + 1)
    val right = npMin(th, i, stop)
    return v - (if (right > left) right else left) // Python's builtin max(left, right)
}

/** Whether th[i] is a local maximum: th[i] > th[i-1] and th[i] >= th[i+1] (1 <= i <= n-2). */
private fun isPeak(th: DoubleArray, i: Int) = th[i] > th[i - 1] && th[i] >= th[i + 1]

/**
 * +1 / −1 for the sign of the forward under which θ = [th] (computed with the + sign) is right,
 * from the mean COM acceleration [aFwd] along that forward at the θ maxima; 0 when undecided.
 * [held] is read at `heldFrom + i`.
 *
 * Deliberate divergence from Python's `_peak_sign`: when no θ maximum qualifies under either sign
 * (both cues −inf, e.g. the bell turned on the floor: fast rotation, θ excursion < prominenceDeg),
 * this returns 0 (undecided), where Python's `-inf >= -inf + SIGN_MIN_ACC` returns +1. That +1
 * would make signRef the raw eigenvector, whose sign is arbitrary (LAPACK's in Python, [eigh2]'s
 * here, which differ), and live analysis would carry it into later windows. Undecided, the forward
 * follows the rest hint and a later window may still decide. A finite cue against −inf, and two
 * finite cues, decide exactly as in Python.
 */
private fun peakSign(th: DoubleArray, aFwd: DoubleArray, held: BooleanArray, heldFrom: Int, minProm: Double): Int {
    val cue = DoubleArray(2)
    val ts = DoubleArray(th.size)
    for ((k, sgn) in doubleArrayOf(1.0, -1.0).withIndex()) {
        for (i in th.indices) ts[i] = sgn * th[i]
        var sum = 0.0
        var count = 0
        for (i in 1 until ts.size - 1) {
            if (!isPeak(ts, i) || held[heldFrom + i] || !aFwd[i].isFinite()) continue
            if (prominence(ts, i) >= minProm) { sum += sgn * aFwd[i]; count++ }
        }
        cue[k] = if (count > 0) sum / count else Double.NEGATIVE_INFINITY
    }
    if (cue[0] == Double.NEGATIVE_INFINITY && cue[1] == Double.NEGATIVE_INFINITY) return 0 // see the KDoc
    if (cue[0] >= cue[1] + SIGN_MIN_ACC) return 1
    if (cue[1] >= cue[0] + SIGN_MIN_ACC) return -1
    return 0
}

/**
 * Motion sums over rows [from, until) of the session-level [omegaW] and [valid] and of [up] (world
 * bell-up, whose row 0 is row [upRow0]), plus [prior].
 */
private fun motionSumsRange(
    up: Mat, upRow0: Int, omegaW: Mat, valid: BooleanArray, from: Int, until: Int, prior: StretchMotion?,
): StretchMotion {
    var sxx = 0.0
    var sxy = 0.0
    var syy = 0.0
    var fast = 0
    val u = up.data
    val w = omegaW.data
    for (i in from until until) {
        val o = 3 * i
        val ou = 3 * (i - upRow0)
        if (!valid[i] || !(u[ou].isFinite() && u[ou + 1].isFinite() && u[ou + 2].isFinite())) continue
        sxx += u[ou] * u[ou]
        sxy += u[ou] * u[ou + 1]
        syy += u[ou + 1] * u[ou + 1]
        if (sqrt(w[o] * w[o] + w[o + 1] * w[o + 1] + w[o + 2] * w[o + 2]) > MOTION_OMEGA_MIN) fast++ // NaN: not fast
    }
    if (prior == null) return StretchMotion(doubleArrayOf(sxx, sxy, sxy, syy), fast, null)
    val p = prior.uu
    return StretchMotion(doubleArrayOf(sxx + p[0], sxy + p[1], sxy + p[2], syy + p[3]), fast + prior.moving, prior.signRef)
}

/**
 * [StretchMotion] sums over the samples ([quats], world [omegaW], [valid]) of a stretch, plus those
 * of [prior] (an earlier part of the same stretch, whose sign decision is kept).
 */
fun motionSums(quats: Mat, calib: Calibration, omegaW: Mat, valid: BooleanArray, prior: StretchMotion? = null): StretchMotion =
    motionSumsRange(Quat.rotate(quats, calib.upS), 0, omegaW, valid, 0, quats.rows, prior)

/** The principal axis of the 2x2 [uu] (`np.linalg.eigh`'s last eigenvector) as a horizontal 3-vector; its sign is arbitrary. */
internal fun principalAxis(uu: DoubleArray): DoubleArray {
    val vecs = eigh2(uu[0], uu[1], uu[3]).second
    return doubleArrayOf(vecs[0][1], vecs[1][1], 0.0)
}

/**
 * [motionForward] over rows [from, until) of session-level arrays ([aCom], [omegaW], [valid],
 * [held]; [up] = world bell-up, whose row 0 is row [upRow0]).
 */
private fun motionForwardRange(
    up: Mat, upRow0: Int, aCom: Mat, omegaW: Mat, valid: BooleanArray, held: BooleanArray, from: Int, until: Int,
    hint: DoubleArray, minProm: Double, prior: StretchMotion?, axisOf: (DoubleArray) -> DoubleArray,
): Pair<DoubleArray, StretchMotion> {
    var m = motionSumsRange(up, upRow0, omegaW, valid, from, until, prior)
    val h = horizontal(hint)
    if (m.moving < MOTION_MIN_SAMPLES) return h to m
    val f = axisOf(m.uu)
    if (m.signRef == null) {
        val th = tilt(up, f, from - upRow0, until - upRow0)
        for (i in th.indices) if (!valid[from + i]) th[i] = Double.NaN
        val a = aCom.data
        val aFwd = DoubleArray(until - from) {
            val o = 3 * (from + it)
            a[o] * f[0] + a[o + 1] * f[1] + a[o + 2] * f[2]
        }
        val sgn = peakSign(th, aFwd, held, from, minProm)
        if (sgn != 0) m = StretchMotion(m.uu, m.moving, DoubleArray(3) { sgn * f[it] })
    }
    val ref = m.signRef ?: h
    return (if (dot3(f, ref) >= 0.0) f else neg(f)) to m
}

/**
 * (unit horizontal forward, motion sums) of a stretch from its samples ([quats], [kin], [valid],
 * [held] = hand-held static mask, all over the stretch) and the rest-based [hint]. [prior] holds
 * the sums over an earlier part of the same stretch (live analysis): they are added, and a sign
 * it has decided is kept.
 */
fun motionForward(
    quats: Mat, calib: Calibration, kin: Kinematics, valid: BooleanArray, held: BooleanArray, hint: DoubleArray,
    minProm: Double, prior: StretchMotion? = null,
): Pair<DoubleArray, StretchMotion> = motionForward(quats, calib, kin, valid, held, hint, minProm, prior, ::principalAxis)

/** [motionForward] with the motion axis taken from [axisOf] (the eigenvector-sign test). */
internal fun motionForward(
    quats: Mat, calib: Calibration, kin: Kinematics, valid: BooleanArray, held: BooleanArray, hint: DoubleArray,
    minProm: Double, prior: StretchMotion?, axisOf: (DoubleArray) -> DoubleArray,
): Pair<DoubleArray, StretchMotion> =
    motionForwardRange(
        Quat.rotate(quats, calib.upS), 0, kin.aCom, kin.omegaW, valid, held, 0, quats.rows, hint, minProm, prior, axisOf,
    )

/** Hand-held static windows widened by HELD_MARGIN_S (the θ maximum of a lockout plateau can fall a few samples outside). */
private fun heldMask(n: Int, fs: Double, heldWins: List<IntRange>): BooleanArray {
    val held = BooleanArray(n)
    val margin = Math.rint(HELD_MARGIN_S * fs).toInt()
    for (r in heldWins) java.util.Arrays.fill(held, max(0, r.first - margin), min(n, r.last + 1 + margin), true)
    return held
}

/**
 * An unbridged gap ([gapRegions]) at which a stretch splits: rows [a, b) are the gap (invalid),
 * the next piece starts at row [at]: for a gap after the calibration window its restart ([b]);
 * for one before it (integrated backwards) the gap's first row ([a]; the gap's rows hold the
 * orientation of the side after it).
 */
internal class GapCut(val at: Int, val a: Int, val b: Int)

/**
 * The [GapCut]s of [imu] (with the calibration window's start and [static], as the orientation),
 * sorted. A region lies after the calibration window start s0 when its restart does (restart = b >
 * a > s0); one before it has restart = a - 1 < s0. (`restart == lo` does not tell them apart: a
 * backward region whose only non-static row is a - 1 has lo == restart too.) [regions]: the
 * [gapRegions] of [imu] at that s0, if the caller has them.
 */
internal fun gapCuts(
    imu: ImuData, calib: Calibration, static: BooleanArray, regions: List<Triple<Int, Int, Int>>? = null,
): List<GapCut> {
    val n = imu.t.size
    if (n == 0) return emptyList()
    val g = imu.gyro.data
    fun ok(i: Int) = imu.valid[i] && g[3 * i].isFinite() && g[3 * i + 1].isFinite() && g[3 * i + 2].isFinite()
    val s0 = min(max(calib.still.first, 0), n - 1)
    return (regions ?: gapRegions(imu, s0, static)).map { (restart, _, hi) ->
        if (restart > s0) { // after the calibration window: the gap ends at the restart
            var a = restart
            while (a > 0 && !ok(a - 1)) a--
            GapCut(restart, a, restart)
        } else { // before it: the gap starts at hi
            var b = hi
            while (b < n && !ok(b)) b++
            GapCut(hi, hi, b)
        }
    }.sortedBy { it.at }
}

/**
 * [stretchForwards] from session-level [aCom] and [omegaW]; world bell-up is computed per stretch
 * between rests (a whole-run array of it is 17 MB for a 30-minute run).
 */
private fun stretchForwardsCore(
    imu: ImuData, quats: Mat, aCom: Mat, omegaW: Mat, calib: Calibration, rests: List<IntRange>, held: BooleanArray,
    cfg: AnchorConfig, forward0: DoubleArray?, motion0: StretchMotion?, cuts: List<GapCut>,
): List<Stretch> {
    val (first, chain) = forwardChain(quats, calib, rests, cfg.forwardUprightMaxDeg, forward0)
    val minProm = Math.toRadians(cfg.prominenceDeg)
    val out = ArrayList<Stretch>(rests.size + 1 + cuts.size)
    for (k in 0..rests.size) {
        val s0 = if (k == 0) 0 else rests[k - 1].last + 1
        val s1 = if (k == rests.size) imu.t.size else rests[k].first
        val hint = if (k == 0) first else chain[k - 1]
        // the row the hint was read at: the rest before the stretch, the calibration window, or
        // (live) the window's first row
        val hintRow = if (k > 0) rests[k - 1].last else if (forward0 != null) 0 else calib.still.first
        val inside = cuts.filter { s0 < it.at && it.at < s1 }
        val up = Quat.rotate(quats, calib.upS, s0, max(s0, s1))
        for (j in 0..inside.size) {
            val p0 = if (j == 0) s0 else inside[j - 1].at
            val p1 = if (j == inside.size) s1 else inside[j].at
            // the piece's motion leaves out the gap's rows: their θ (NaN) at its edge would void
            // the prominence of the θ maxima next to it, and with it the sign decision
            val from = if (j == 0) p0 else min(max(p0, inside[j - 1].b), p1)
            val until = if (j == inside.size) p1 else max(min(p1, inside[j].a), from)
            val (fwd, motion) = motionForwardRange(up, s0, aCom, omegaW, imu.valid, held, from, until, hint, minProm,
                if (k == 0 && p0 == 0) motion0 else null, ::principalAxis)
            val fromHint = motion.moving < MOTION_MIN_SAMPLES || motion.signRef == null
            val across = cuts.any { (hintRow < it.at && it.at <= p0) || (p0 < it.at && it.at <= hintRow) }
            out.add(Stretch(p0, p1, hint, fwd, motion, afterGap = j > 0, hintAcrossGap = fromHint && across))
        }
    }
    return out
}

/**
 * One [Stretch] per stretch between the rest windows [rests] (inclusive ranges, sorted): before
 * the first, between consecutive ones, after the last (empty stretches included), each split
 * into pieces at the unbridged gaps it holds (file comment). [forward0] / [motion0]: the fallback
 * forward and motion sums carried into the stretch holding sample 0 (live analysis; default: the
 * calibration window's forward).
 */
fun stretchForwards(
    imu: ImuData, quats: Mat, kin: Kinematics, calib: Calibration, rests: List<IntRange>, held: BooleanArray,
    cfg: AnchorConfig, forward0: DoubleArray? = null, motion0: StretchMotion? = null,
): List<Stretch> = stretchForwardsCore(
    imu, quats, kin.aCom, kin.omegaW, calib, rests, held, cfg, forward0, motion0, gapCuts(imu, calib, staticMask(imu)),
)

/**
 * θ of rows [from, until) of [quats], in the θ plane of the piece of [stretches] holding row
 * [from] (in a rest: the stretch after it), and from a piece's end on in that of the next piece
 * when it continues the stretch after an unbridged gap ([Stretch.afterGap]).
 */
internal fun stretchTilt(quats: Mat, calib: Calibration, stretches: List<Stretch>, from: Int, until: Int): DoubleArray =
    stretchTiltUp(Quat.rotate(quats, calib.upS, from, until), from, stretches, from, until)

/** [stretchTilt] from world bell-up [up], whose row 0 is sample [upRow0]. */
private fun stretchTiltUp(up: Mat, upRow0: Int, stretches: List<Stretch>, from: Int, until: Int): DoubleArray {
    var k = stretches.indexOfFirst { from < it.s1 }.let { if (it < 0) stretches.size - 1 else it }
    val th = DoubleArray(until - from)
    var i = from
    while (i < until) {
        val next = stretches.getOrNull(k + 1)
        val end = if (next != null && next.afterGap && next.s0 == stretches[k].s1 && next.s0 < until) next.s0 else until
        tilt(up, stretches[k].forward, i - upRow0, end - upRow0).copyInto(th, i - from)
        i = end
        k++
    }
    return th
}

/**
 * One unit horizontal forward per set (run of non-rest anchors between rests): with [imu] and
 * [kin], the forward of the set's stretch from the motion, as [detectAnchors] (of its first piece
 * where it is split at an unbridged gap); without, the rest-based forward of the rest before the
 * set (the calibration window if no rest precedes it), sign-continuous, a rest where the bell is
 * not upright keeping the previous forward.
 */
fun setForwards(
    quats: Mat, calib: Calibration, anchors: List<Anchor>, cfg: AnchorConfig = AnchorConfig(),
    imu: ImuData? = null, kin: Kinematics? = null,
): List<DoubleArray> {
    if (imu != null && kin != null) return setStretches(quats, calib, anchors, cfg, imu, kin).map { it.first().forward.copyOf() }
    val sorted = anchors.sorted()
    val rests = sorted.filter { it.kind == AnchorKind.REST }.map { it.i0..it.i1 }
    val (first, chain) = forwardChain(quats, calib, rests, cfg.forwardUprightMaxDeg, null)
    return perSet(sorted, listOf(first) + chain).map { it.copyOf() }
}

/**
 * Per set (as [setForwards]), the pieces of its stretch ([stretchForwards] between the rests of
 * [anchors]): one unless the stretch is split at an unbridged gap.
 */
internal fun setStretches(
    quats: Mat, calib: Calibration, anchors: List<Anchor>, cfg: AnchorConfig, imu: ImuData, kin: Kinematics,
): List<List<Stretch>> {
    val static = staticMask(imu)
    return setStretchesCore(quats, calib, anchors, cfg, imu, kin.aCom, kin.omegaW, static, staticWindows(imu, cfg, static).second)
}

/**
 * [setStretches] from session-level [aCom], [omegaW], the [static] mask and the hand-held windows
 * [heldWins] of [imu]. [chain]: the stretches that [detectAnchorsAndForwards] found on the same
 * data (no forward0 / motion0), or null: where [anchors] hold the same rests as the anchors they
 * came with (no rest re-labelled by [refineRests]), they are the stretches this would compute, and
 * are used as they are. [cuts]: the [gapCuts] of [imu] (null: computed).
 */
internal fun setStretchesCore(
    quats: Mat, calib: Calibration, anchors: List<Anchor>, cfg: AnchorConfig, imu: ImuData, aCom: Mat, omegaW: Mat,
    static: BooleanArray, heldWins: List<IntRange>, chain: Pair<List<Anchor>, List<Stretch>>? = null,
    cuts: List<GapCut>? = null,
): List<List<Stretch>> {
    val sorted = anchors.sorted()
    val rests = sorted.filter { it.kind == AnchorKind.REST }.map { it.i0..it.i1 }
    val chainRests = chain?.first?.sorted()?.filter { it.kind == AnchorKind.REST }?.map { it.i0..it.i1 }
    val stretches = if (chain != null && chainRests == rests) {
        chain.second
    } else {
        stretchForwardsCore(
            imu, quats, aCom, omegaW, calib, rests, heldMask(imu.t.size, imu.fs, heldWins), cfg, null, null,
            cuts ?: gapCuts(imu, calib, static),
        )
    }
    val groups = ArrayList<List<Stretch>>()
    for (st in stretches) {
        if (st.afterGap) groups[groups.size - 1] = groups.last() + st else groups.add(listOf(st))
    }
    return perSet(sorted, groups)
}

/** [perStretch] (one per stretch between the rests of [sorted]) picked once per set, in order. */
private fun <T> perSet(sorted: List<Anchor>, perStretch: List<T>): List<T> {
    val out = ArrayList<T>()
    var k = 0
    var inSet = false
    for (a in sorted) {
        if (a.kind == AnchorKind.REST) {
            k++
            inSet = false
        } else if (!inSet) {
            out.add(perStretch[k])
            inSet = true
        }
    }
    return out
}

/** Static runs `a until b` of at least staticMinS, split into (rests, hand-held windows). */
fun staticWindows(imu: ImuData, cfg: AnchorConfig): Pair<List<IntRange>, List<IntRange>> = staticWindows(imu, cfg, staticMask(imu))

/**
 * [staticWindows] from the [static] mask of [imu]; [quiet] decides whether the static run [a, b)
 * is quiet enough for a rest ([tremorQuiet]; null: decided here; live analysis keeps the decisions
 * on the runs it has already seen).
 */
internal fun staticWindows(
    imu: ImuData, cfg: AnchorConfig, static: BooleanArray, quiet: ((Int, Int) -> Boolean)? = null,
): Pair<List<IntRange>, List<IntRange>> {
    // No FFT table cache here: in the batch its tables outlive their plan, get promoted, and raised
    // the smallest heap live + finish() fits by one step (152 -> 156 MB). The live analyser passes
    // [quiet] and keeps its own tables.
    val need = max(1, ceil(cfg.staticMinS * imu.fs - 1e-9).toInt())
    val needRest = ceil(cfg.restMinS * imu.fs - 1e-9).toInt()
    val rests = ArrayList<IntRange>()
    val held = ArrayList<IntRange>()
    val (starts, stops) = runs(static)
    for (r in starts.indices) {
        val a = starts[r]
        val b = stops[r]
        if (b - a < need) continue
        // a window shorter than restMinS is hand-held whatever its tremor: the RMS is not needed
        val rest = b - a >= needRest &&
            (quiet?.invoke(a, b) ?: tremorQuiet(imu.acc.slice(a, b), imu.fs, cfg.tremorBand, cfg.tremorRmsMax))
        (if (rest) rests else held).add(a until b)
    }
    return rests to held
}

/**
 * (N,): the max |f| over the valid samples within ±[half] samples reaches [fMin] (false where that
 * neighbourhood holds no valid sample), so one invalid (gap-guard) sample at a backswing apex does
 * not drop the low. |f| is [fNorm], or (null) that of each row of [acc] as [comAcceleration]
 * computes it. A maximum reaches fMin exactly when one of its values does, so this counts the
 * qualifying samples in a sliding window (no whole-run double arrays).
 */
private fun fGate(fNorm: DoubleArray?, acc: Mat, valid: BooleanArray, half: Int, fMin: Double): BooleanArray {
    val n = valid.size
    val a = acc.data
    val hit = BooleanArray(n) { i ->
        val f = fNorm?.get(i) ?: sqrt(a[3 * i] * a[3 * i] + a[3 * i + 1] * a[3 * i + 1] + a[3 * i + 2] * a[3 * i + 2])
        valid[i] && f.isFinite() && f >= fMin
    }
    val out = BooleanArray(n)
    var count = 0 // hits in rows [i - half, i + half]
    for (j in 0 until min(half, n)) if (hit[j]) count++
    for (i in 0 until n) {
        if (i + half < n && hit[i + half]) count++
        if (i - half - 1 >= 0 && hit[i - half - 1]) count--
        out[i] = count > 0
    }
    return out
}

/** Indices into [th] of the local maxima of θ that are not hand-held, pass the |f| gate and stand out by [minProm] ([fOk] / [held] read at `from + i`). */
private fun lows(th: DoubleArray, fOk: BooleanArray, held: BooleanArray, from: Int, minProm: Double): List<Int> {
    val out = ArrayList<Int>()
    for (i in 1 until th.size - 1) {
        if (isPeak(th, i) && fOk[from + i] && !held[from + i] && prominence(th, i) >= minProm) out.add(i)
    }
    return out
}

/** Rests, lows, swing tops and lockouts, sorted by position ([detectAnchorsAndForwards] without the stretches). */
fun detectAnchors(
    imu: ImuData, quats: Mat, kin: Kinematics, calib: Calibration, cfg: AnchorConfig = AnchorConfig(),
    forward0: DoubleArray? = null,
): List<Anchor> = detectAnchorsAndForwards(imu, quats, kin, calib, cfg, forward0).first

/**
 * Rests, lows, swing tops and lockouts, sorted by position, and the stretches between the rests
 * with their forwards ([stretchForwards]). [forward0] replaces the calibration window's forward as
 * the fallback in force at sample 0, and [motion0] holds the motion sums of the stretch's part
 * before sample 0, for data that starts after the calibration window (live).
 *
 * 1. Static windows of at least staticMinS: a rest if the tremor-band RMS of f is at most
 *    tremorRmsMax and it lasts restMinS; otherwise hand-held.
 * 2. Between rests, θ uses the stretch's forward from the motion (each piece's, where the stretch
 *    is split at unbridged gaps).
 * 3. Lows: local maxima of θ with prominence ≥ prominenceDeg (within the stretch), outside
 *    hand-held windows (widened by ±50 ms), with |f| ≥ lowMinFG·g at some valid sample within ±25 ms.
 * 4. Between consecutive lows of a stretch: the longest hand-held window inside the interval
 *    (top_lockout), else the θ minimum (top_swing).
 */
fun detectAnchorsAndForwards(
    imu: ImuData, quats: Mat, kin: Kinematics, calib: Calibration, cfg: AnchorConfig = AnchorConfig(),
    forward0: DoubleArray? = null, motion0: StretchMotion? = null,
): Pair<List<Anchor>, List<Stretch>> =
    detectAnchorsCore(imu, quats, kin.aCom, kin.omegaW, kin.fNorm, calib, cfg, forward0, motion0, staticMask(imu))

/**
 * [detectAnchorsAndForwards] from session-level [aCom], [omegaW] and [fNorm] (null: |f| of
 * `imu.acc`, computed as [comAcceleration] does), the [static] mask of [imu], its [staticWindows]
 * [wins] and its [gapCuts] [cuts] (they depend on the data alone, not on the orientation: the
 * motion stages compute them once for every pass of the chain).
 */
internal fun detectAnchorsCore(
    imu: ImuData, quats: Mat, aCom: Mat, omegaW: Mat, fNorm: DoubleArray?, calib: Calibration, cfg: AnchorConfig,
    forward0: DoubleArray?, motion0: StretchMotion?, static: BooleanArray,
    wins: Pair<List<IntRange>, List<IntRange>> = staticWindows(imu, cfg, static), cuts: List<GapCut> = gapCuts(imu, calib, static),
): Pair<List<Anchor>, List<Stretch>> {
    val n = imu.t.size
    val (rests, heldWins) = wins
    val held = heldMask(n, imu.fs, heldWins)
    val fOk = fGate(fNorm, imu.acc, imu.valid, max(0, Math.rint(LOW_GATE_HALF_S * imu.fs).toInt()), cfg.lowMinFG * G)
    val stretches = stretchForwardsCore(imu, quats, aCom, omegaW, calib, rests, held, cfg, forward0, motion0, cuts)

    val anchors = ArrayList<Anchor>()
    for (r in rests) anchors.add(Anchor(r.first, r.last, AnchorKind.REST))
    val minProm = Math.toRadians(cfg.prominenceDeg)
    var p = 0
    while (p < stretches.size) { // a stretch between rests: its pieces (one unless split at gaps)
        var e = p + 1
        while (e < stretches.size && stretches[e].afterGap) e++
        val s0 = stretches[p].s0
        val s1 = stretches[e - 1].s1
        p = e
        if (s1 - s0 < 3) continue
        val th = stretchTiltUp(Quat.rotate(quats, calib.upS, s0, s1), s0, stretches, s0, s1)
        val ls = lows(th, fOk, held, s0, minProm)
        for (i in ls) anchors.add(Anchor(s0 + i, s0 + i, AnchorKind.LOW))
        for (k in 0 until ls.size - 1) {
            val l0 = ls[k]
            val l1 = ls[k + 1]
            val inside = heldWins.filter { it.first >= s0 + l0 && it.last <= s0 + l1 }
            if (inside.isNotEmpty()) {
                val w = inside.maxBy { it.last - it.first } // the first of the longest, as Python's max
                anchors.add(Anchor(w.first, w.last, AnchorKind.TOP_LOCKOUT))
            } else {
                var im = l0 // np.argmin: the first minimum, or the first NaN
                for (j in l0..l1) {
                    if (th[j].isNaN()) { im = j; break }
                    if (th[j] < th[im]) im = j
                }
                anchors.add(Anchor(s0 + im, s0 + im, AnchorKind.TOP_SWING))
            }
        }
    }
    anchors.sort()
    return anchors to stretches
}

/**
 * Re-label as top_lockout every rest window held at least floorMaxHeightM above the preceding low
 * anchor of its set (a tremor-free overhead hold, which [detectAnchors] cannot tell from a floor
 * rest). Height = pos z at the window's middle sample minus pos z at that low, with [pos] from
 * `segmentPosition` on these anchors. Position restarts at 0 at the end of every rest core, so
 * after a rest is re-labelled, later rests of the set add its height (running offset, reset at
 * each low). A rest whose set has no low before it, or whose height is NaN, stays a rest. Returns a
 * new sorted list; callers then re-run segmentVelocity / segmentPosition once on the result.
 */
fun refineRests(anchors: List<Anchor>, pos: Mat, cfg: AnchorConfig = AnchorConfig()): List<Anchor> =
    refineRestsCol(anchors, pos, 2, cfg)

/** [refineRests] with the height read from column [zCol] of [pos] (0 for the vertical position alone). */
internal fun refineRestsCol(anchors: List<Anchor>, pos: Mat, zCol: Int, cfg: AnchorConfig): List<Anchor> {
    val out = ArrayList<Anchor>()
    var base: Double? = null // height of the current position origin above the set's low
    for (a in anchors.sorted()) {
        if (a.kind == AnchorKind.LOW) {
            base = -pos[a.i0, zCol] // 0 for segmentPosition (it restarts at lows)
        } else if (a.kind == AnchorKind.REST) {
            val b = base
            if (b != null) {
                val height = b + pos[(a.i0 + a.i1) / 2, zCol]
                if (height >= cfg.floorMaxHeightM) { // false for NaN
                    out.add(Anchor(a.i0, a.i1, AnchorKind.TOP_LOCKOUT))
                    base = height // segmentPosition restarted at 0 at this rest's core end
                    continue
                }
            }
            base = null // a (floor) rest ends the set
        }
        out.add(a)
    }
    return out
}
