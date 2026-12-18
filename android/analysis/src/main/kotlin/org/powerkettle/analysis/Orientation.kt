package org.powerkettle.analysis

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Orientation (world <- sensor) from gyro integration with a static gravity correction (port of
 * `orientation.py`).
 *
 * The bias-corrected gyro is integrated exactly (exponential map, midpoint rule: each step uses
 * the mean of its two end-point rates). Only while the bell is static does the measured
 * specific-force direction pull the estimate's tilt towards gravity; the correction is a rotation
 * about an axis perpendicular to gravity, so heading (yaw), which gravity cannot observe, is never
 * changed.
 *
 * The integration is one flat loop over primitive arrays (no per-sample object): Python's scan
 * for the moving stretches and its per-stretch loop for the static ones become the same step
 * (multiply, level where static, normalise), which also keeps the orientation unit-length.
 */

const val STATIC_HOLD_SECONDS = 0.1 // a static run must last at least this long
const val GAP_INTERP_MAX_S = 0.25 // default longest gap bridged by interpolation (estimateOrientation)
private const val EPS = 1e-12

/** The world <- sensor orientation of every sample (`(N, 4)`, scalar-first) and the working gyro bias subtracted at each (`(N, 3)`). */
data class OrientationResult(val q: Mat, val bias: Mat)

/** Start (inclusive) and stop (exclusive) indices of the true runs of [mask]. */
internal fun runs(mask: BooleanArray): Pair<IntArray, IntArray> {
    var count = 0
    for (i in mask.indices) if (mask[i] && (i == 0 || !mask[i - 1])) count++
    val starts = IntArray(count)
    val stops = IntArray(count)
    var k = 0
    for (i in mask.indices) {
        if (mask[i] && (i == 0 || !mask[i - 1])) starts[k] = i
        if (mask[i] && (i == mask.size - 1 || !mask[i + 1])) stops[k++] = i + 1
    }
    return starts to stops
}


private fun isFinite3(d: DoubleArray, o: Int) = d[o].isFinite() && d[o + 1].isFinite() && d[o + 2].isFinite()

/**
 * Samples where the bell is static: |omega| < [gyroMax] (rad/s) and | |f| - g | < [accTol] * g,
 * in a run of valid samples that lasts at least 0.1 s.
 */
fun staticMask(imu: ImuData, gyroMax: Double = 0.3, accTol: Double = 0.05): BooleanArray {
    val n = imu.t.size
    val calm = BooleanArray(n)
    // NaN compares false, so missing samples are excluded already
    for (i in 0 until n) {
        calm[i] = imu.valid[i] && norm3(imu.gyro.data, 3 * i) < gyroMax &&
            abs(norm3(imu.acc.data, 3 * i) - G) < accTol * G
    }
    val out = BooleanArray(n)
    val need = max(1, ceil(STATIC_HOLD_SECONDS * imu.fs - 1e-9).toInt())
    val (starts, stops) = runs(calm)
    for (r in starts.indices) if (stops[r] - starts[r] >= need) java.util.Arrays.fill(out, starts[r], stops[r], true)
    return out
}

/**
 * The rotation of step j -> j + 1 into [out] (w, x, y, z), from the mean of the two end-point rates
 * of [o] ((N, 3) row-major); the identity where either end is not [ok]. Computed per step as the
 * integration needs it (an (N - 1, 4) array of them is 23 MB for a 30-minute run).
 */
private fun stepQuaternion(o: DoubleArray, ok: BooleanArray, j: Int, dt: Double, out: DoubleArray) {
    var wx = 0.0; var wy = 0.0; var wz = 0.0
    if (ok[j] && ok[j + 1]) {
        wx = 0.5 * (o[3 * j] + o[3 * j + 3])
        wy = 0.5 * (o[3 * j + 1] + o[3 * j + 4])
        wz = 0.5 * (o[3 * j + 2] + o[3 * j + 5])
    }
    val theta = sqrt(wx * wx + wy * wy + wz * wz) * dt
    val half = 0.5 * theta
    val k = if (theta < 1e-12) 0.5 * dt else sin(half) / theta * dt
    out[0] = cos(half)
    out[1] = k * wx
    out[2] = k * wy
    out[3] = k * wz
}

/** Whether the not-ok run [a, b) of n samples is interior and short enough to bridge. */
private fun bridgeable(a: Int, b: Int, n: Int, fs: Double, maxS: Double) =
    !(a == 0 || b == n || (b - a + 1) / fs > maxS + 1e-9)

/**
 * Fills, in place in [omega], every interior run of not-ok samples whose bracketing ok samples
 * p0 = a - 1 and p1 = b lie at most [maxS] apart filled (and marked ok) by a cubic Hermite curve
 * through p0 and p1. Each end's slope is the one-sample difference to its outer neighbour
 * (a - 2, b + 1) when that neighbour is ok, else the secant p0 -> p1. With both slopes at the
 * secant, the curve is the straight line. Returns which samples are ok after the filling (a
 * copy of [okIn] with the filled runs set); [okIn] is not modified. In place: [omega] is the
 * caller's own working array, and the slopes and end points read only samples that were ok in
 * [okIn], which no fill writes.
 *
 * A cubic, not a straight line: in mid-pull the rate changes fast and a 0.1 s straight-line
 * bridge leaves about 2.7 degrees of tilt error.
 */
private fun bridgeGapsInPlace(omega: Mat, okIn: BooleanArray, fs: Double, maxS: Double): BooleanArray {
    val ok = okIn.copyOf()
    val n = ok.size
    val d = omega.data
    val (starts, stops) = runs(BooleanArray(n) { !okIn[it] })
    for (r in starts.indices) {
        val a = starts[r]
        val b = stops[r]
        if (!bridgeable(a, b, n, fs, maxS)) continue
        val span = (b - (a - 1)).toDouble() // in samples
        val useM0 = a >= 2 && okIn[a - 2] // slopes come from measured samples only, never from a filled gap
        val useM1 = b + 1 < n && okIn[b + 1]
        for (c in 0 until 3) {
            val p0 = d[3 * (a - 1) + c]
            val p1 = d[3 * b + c]
            val secant = (p1 - p0) / span
            val m0 = if (useM0) d[3 * (a - 1) + c] - d[3 * (a - 2) + c] else secant
            val m1 = if (useM1) d[3 * (b + 1) + c] - d[3 * b + c] else secant
            for (i in a until b) {
                val s = (i - (a - 1)) / span
                val s2 = s * s
                val s3 = s2 * s
                val h00 = 2 * s3 - 3 * s2 + 1
                val h10 = s3 - 2 * s2 + s
                val h01 = -2 * s3 + 3 * s2
                val h11 = s3 - s2
                d[3 * i + c] = h00 * p0 + h10 * span * m0 + h01 * p1 + h11 * span * m1
            }
        }
        for (i in a until b) ok[i] = true
    }
    return ok
}

/**
 * (N, 3) gyro bias used for integration: [bias0], replaced from the start of every accepted
 * static run by the mean raw gyro over that run (valid, finite samples only), until the next
 * accepted run. A static run is accepted if it lasts >= [minSeconds], the per-axis std of the raw
 * gyro over it is < [maxStd] (rad/s) and its mean lies within [maxJump] (rad/s, vector norm) of
 * the bias in force; otherwise a slow genuine rotation would be absorbed as bias. Runs ending at
 * or before sample [start] are ignored. Offline: the mean is applied from the start of the run,
 * so it uses samples later than the ones it corrects.
 */
fun workingBias(
    imu: ImuData, bias0: DoubleArray, static: BooleanArray, start: Int = 0,
    minSeconds: Double = 1.0, maxStd: Double = 0.01, maxJump: Double = 0.03,
): Mat = workingBiasSteps(imu, bias0, static, start, minSeconds, maxStd, maxJump).toMat(imu.t.size)

/**
 * A piecewise-constant (N, 3) gyro bias, stored per piece: piece k holds [values] row k from
 * sample [starts] k on (starts[0] == 0), until the next piece. The working bias of a 30-minute
 * run is a few pieces where its (N, 3) array is 17 MB.
 */
internal class BiasSteps(val starts: IntArray, val values: Array<DoubleArray>) {
    /** The (N, 3) array, [n] rows. */
    fun toMat(n: Int): Mat {
        val out = Mat(n, 3)
        forEachRow(n) { i, b -> out.data[3 * i] = b[0]; out.data[3 * i + 1] = b[1]; out.data[3 * i + 2] = b[2] }
        return out
    }

    /** Calls [f] with every row index of [0, n) and the bias in force there (not to be modified). */
    inline fun forEachRow(n: Int, f: (Int, DoubleArray) -> Unit) {
        for (k in starts.indices) {
            val until = if (k + 1 < starts.size) min(starts[k + 1], n) else n
            val b = values[k]
            for (i in starts[k] until until) f(i, b)
        }
    }
}

/** [workingBias] as [BiasSteps]. */
internal fun workingBiasSteps(
    imu: ImuData, bias0: DoubleArray, static: BooleanArray, start: Int = 0,
    minSeconds: Double = 1.0, maxStd: Double = 0.01, maxJump: Double = 0.03,
): BiasSteps {
    val n = imu.t.size
    val need = max(1, ceil(minSeconds * imu.fs - 1e-9).toInt())
    val g = imu.gyro.data
    val good = BooleanArray(n) { imu.valid[it] && isFinite3(g, 3 * it) }
    val starts = ArrayList<Int>()
    val values = ArrayList<DoubleArray>()
    var current = bias0.copyOf()
    var segStart = 0
    val mean = DoubleArray(3)
    val (runStarts, runStops) = runs(static)
    for (r in runStarts.indices) {
        val a = runStarts[r]
        val b = runStops[r]
        if (b - a < need || b <= start) continue
        var count = 0
        mean.fill(0.0)
        for (i in a until b) if (good[i]) { count++; for (c in 0 until 3) mean[c] += g[3 * i + c] }
        if (count == 0) continue
        for (c in 0 until 3) mean[c] /= count
        var tooNoisy = false
        for (c in 0 until 3) {
            var ss = 0.0
            for (i in a until b) if (good[i]) { val e = g[3 * i + c] - mean[c]; ss += e * e }
            if (sqrt(ss / count) >= maxStd) tooNoisy = true
        }
        if (tooNoisy) continue
        val dx = mean[0] - current[0]; val dy = mean[1] - current[1]; val dz = mean[2] - current[2]
        if (sqrt(dx * dx + dy * dy + dz * dz) >= maxJump) continue
        if (a > segStart) { starts.add(segStart); values.add(current) } // the piece [segStart, a)
        current = mean.copyOf()
        segStart = a
    }
    starts.add(segStart)
    values.add(current)
    return BiasSteps(starts.toIntArray(), values.toTypedArray())
}

/**
 * (restart, lo, hi) per gap that [estimateOrientation] cannot bridge (an interior run of invalid
 * samples longer than [gapInterpMaxS]): the samples [lo, hi) are integrated from the orientation
 * held across the gap, at sample `restart`, without static levelling (the rotation during the gap
 * is lost). After the calibration window start [s0]: restart = lo = the first valid sample after
 * the gap, hi = the first [static] sample from there (or the end); before it (integrated
 * backwards): restart = hi - 1 = the last valid sample before the gap, lo = one past the last
 * static sample before it (or 0).
 */
fun gapRegions(
    imu: ImuData, s0: Int, static: BooleanArray, gapInterpMaxS: Double = GAP_INTERP_MAX_S,
): List<Triple<Int, Int, Int>> {
    val n = imu.t.size
    val ok = BooleanArray(n) { imu.valid[it] && isFinite3(imu.gyro.data, 3 * it) }
    if (ok.all { it }) return emptyList() // no gap
    val bridged = ok.copyOf()
    val (s, e) = runs(BooleanArray(n) { !ok[it] })
    for (r in s.indices) if (bridgeable(s[r], e[r], n, imu.fs, gapInterpMaxS)) java.util.Arrays.fill(bridged, s[r], e[r], true)
    val out = ArrayList<Triple<Int, Int, Int>>()
    val (starts, stops) = runs(BooleanArray(n) { !bridged[it] })
    for (r in starts.indices) {
        val a = starts[r]
        val b = stops[r]
        if (a == 0 || b == n) continue
        if (a > s0) {
            var nxt = b
            while (nxt < n && !static[nxt]) nxt++
            out.add(Triple(b, b, nxt)) // nxt == n when no static sample follows
        } else if (b <= s0) {
            var prev = a - 1
            while (prev >= 0 && !static[prev]) prev--
            out.add(Triple(a - 1, prev + 1, a)) // prev + 1 == 0 when none precedes
        }
    }
    return out
}

/**
 * Steps [0, m) of the integration away from sample [s0] in direction [dir] (+1 forwards, -1
 * backwards; backwards steps use the conjugate of the step quaternion), written to [q] at the
 * sample each step lands on. Step j lands on sample s0 + dir * (1 + j) using the step quaternion
 * dq[s0 + j] (forwards) or conj(dq[s0 - 1 - j]) (backwards), dq[k] being [stepQuaternion] k of
 * [omega] and [ok]. From the running orientation, a step
 * right-multiplies the step quaternion, levels the tilt towards the measured gravity direction
 * where the landing sample is static, and normalises. `resetSteps` (sorted step indices) replace
 * the result of a step by the matching `resetValues` entry (normalised).
 *
 * The level step: the predicted gravity direction in the sensor frame, u = R(q)^T z, is rotated a
 * fraction [rate] of the way onto the measured direction f, by q <- q (x) conj(delta), delta being
 * the shortest arc u -> f scaled by [rate]. The axis u x f is perpendicular to u, so in the world
 * frame the update is horizontal.
 *
 * [jFrom]: the steps before it are taken as done (the running orientation starts from the one
 * [q] holds where step jFrom - 1 landed, s0 for jFrom 0): the steps from jFrom on are those of the
 * whole integration. A reset step jFrom does not read that orientation.
 */
private fun integrateSteps(
    q: Mat, s0: Int, dir: Int, m: Int, omega: Mat, ok: BooleanArray, dt: Double, static: BooleanArray, acc: Mat,
    rate: Double, resetSteps: IntArray, resetValues: Array<DoubleArray>, jFrom: Int = 0,
) {
    val out = q.data
    val o = omega.data
    val d = DoubleArray(4)
    val a = acc.data
    val r0 = 4 * (s0 + dir * jFrom) // the running orientation before step jFrom
    var w = out[r0]; var x = out[r0 + 1]; var y = out[r0 + 2]; var z = out[r0 + 3]
    var ri = 0
    val sign = dir.toDouble()
    for (j in jFrom until m) {
        val sample = s0 + dir * (1 + j)
        while (ri < resetSteps.size && resetSteps[ri] < j) ri++
        if (ri < resetSteps.size && resetSteps[ri] == j) {
            val r = resetValues[ri]
            val n = 1.0 / sqrt(r[0] * r[0] + r[1] * r[1] + r[2] * r[2] + r[3] * r[3])
            w = r[0] * n; x = r[1] * n; y = r[2] * n; z = r[3] * n
        } else {
            stepQuaternion(o, ok, if (dir > 0) s0 + j else s0 - 1 - j, dt, d)
            val dw = d[0]; val dx = sign * d[1]; val dy = sign * d[2]; val dz = sign * d[3]
            val nw = w * dw - x * dx - y * dy - z * dz
            val nx = w * dx + x * dw + y * dz - z * dy
            val ny = w * dy - x * dz + y * dw + z * dx
            val nz = w * dz + x * dy - y * dx + z * dw
            w = nw; x = nx; y = ny; z = nz
            if (static[sample]) {
                val fn = norm3(a, 3 * sample)
                val fx = a[3 * sample] / fn; val fy = a[3 * sample + 1] / fn; val fz = a[3 * sample + 2] / fn
                val ux = 2.0 * (x * z - w * y)
                val uy = 2.0 * (y * z + w * x)
                val uz = 1.0 - 2.0 * (x * x + y * y)
                val ax = uy * fz - uz * fy
                val ay = uz * fx - ux * fz
                val az = ux * fy - uy * fx
                val s = sqrt(ax * ax + ay * ay + az * az)
                if (s > EPS) {
                    val half = 0.5 * rate * atan2(s, ux * fx + uy * fy + uz * fz)
                    val c = cos(half)
                    val kk = -sin(half) / s
                    val ex = kk * ax; val ey = kk * ay; val ez = kk * az
                    val lw = w * c - x * ex - y * ey - z * ez
                    val lx = w * ex + x * c + y * ez - z * ey
                    val ly = w * ey - x * ez + y * c + z * ex
                    val lz = w * ez + x * ey - y * ex + z * c
                    w = lw; x = lx; y = ly; z = lz
                }
            }
            val n = 1.0 / sqrt(w * w + x * x + y * y + z * z)
            w *= n; x *= n; y *= n; z *= n
        }
        out[4 * sample] = w; out[4 * sample + 1] = x; out[4 * sample + 2] = y; out[4 * sample + 3] = z
    }
}

/** The sorted (step, orientation) pairs of [resets] whose sample [index] maps (via [toStep]) to a step in [0, m). */
private fun stepResets(
    resets: Map<Int, DoubleArray>, m: Int, include: (Int) -> Boolean, toStep: (Int) -> Int,
): Pair<IntArray, Array<DoubleArray>> {
    val picked = resets.entries.filter { include(it.key) && toStep(it.key) in 0 until m }
        .sortedBy { toStep(it.key) }
    return IntArray(picked.size) { toStep(picked[it].key) } to Array(picked.size) { picked[it].value }
}

/**
 * The (N, 4) world <- sensor orientation, scalar-first, and the (N, 3) working gyro bias that was
 * subtracted at each sample.
 *
 * The gyro bias starts at `calib.gyroBias` and is re-estimated offline (non-causally): a static
 * window lasting at least [biasUpdateMinS] seconds, with per-axis raw-gyro std below
 * [biasMaxStd] and a mean within [biasMaxJump] (rad/s) of the bias in force, replaces it by that
 * window mean, applied from the window's start (the true rate of a still bell is zero). This
 * absorbs bias drift between sets; windows failing the std/jump checks (slow genuine rotation)
 * are ignored.
 *
 * Starts from `calib.q0` at the start of the calibration window and integrates the bias-corrected
 * gyro forwards from it and, over the samples before it (a recording that starts moving, or a
 * reconnect), backwards to the first sample, with the bias in force at the window. Where
 * [staticMask] is set, the tilt is corrected towards the measured gravity direction at rate
 * [gain] (rad/s, per rad of tilt error; a step is capped at the full error), in both directions.
 *
 * Gaps: for integration only, the bias-corrected gyro is interpolated (cubic Hermite,
 * [bridgeGapsInPlace]) across a run of invalid or missing samples between the valid samples on either
 * side, when those two samples lie at most [gapInterpMaxS] apart (a short BLE gap in mid-swing
 * would otherwise leave a tilt error that lasts until the next static window). Across longer
 * gaps, and at the start or end of the data, steps touching an invalid sample do not rotate, so
 * those samples hold the last orientation. The samples stay invalid for every other purpose.
 *
 * [resets] maps a sample index to an orientation that replaces the integrated one there
 * (integration goes on from it, away from the calibration window): the tilt corrected after a gap
 * that could not be bridged ([gapRegions], the pipeline's motion stages).
 */
fun estimateOrientation(
    imu: ImuData, calib: Calibration, gain: Double = 2.0, biasUpdateMinS: Double = 1.0,
    biasMaxStd: Double = 0.01, biasMaxJump: Double = 0.03, gapInterpMaxS: Double = GAP_INTERP_MAX_S,
    resets: Map<Int, DoubleArray>? = null,
): OrientationResult {
    val o = estimateOrientationSteps(
        imu, calib, staticMask(imu), resets, gain, biasUpdateMinS, biasMaxStd, biasMaxJump, gapInterpMaxS,
    )
    return OrientationResult(o.first, o.second.toMat(imu.t.size))
}

/**
 * [estimateOrientation] with the working bias as [BiasSteps] and the static mask given ([static]
 * = `staticMask(imu)`, which the motion stages compute once for every stage).
 */
internal fun estimateOrientationSteps(
    imu: ImuData, calib: Calibration, static: BooleanArray, resets: Map<Int, DoubleArray>? = null, gain: Double = 2.0,
    biasUpdateMinS: Double = 1.0, biasMaxStd: Double = 0.01, biasMaxJump: Double = 0.03,
    gapInterpMaxS: Double = GAP_INTERP_MAX_S,
): Pair<Mat, BiasSteps> =
    OrientationPrep(imu, calib, static, gain, biasUpdateMinS, biasMaxStd, biasMaxJump, gapInterpMaxS).integrate(resets)

/**
 * What [estimateOrientationSteps] computes before the integration, which the orientation resets do
 * not change: the working bias, the bias-corrected gyro with its short gaps bridged and the mask of
 * the samples it holds. [integrate] then gives the orientation for any resets (the gap tilt
 * correction's iterations integrate again on the same data).
 */
internal class OrientationPrep(
    private val imu: ImuData, private val calib: Calibration, private val static: BooleanArray, gain: Double = 2.0,
    biasUpdateMinS: Double = 1.0, biasMaxStd: Double = 0.01, biasMaxJump: Double = 0.03,
    gapInterpMaxS: Double = GAP_INTERP_MAX_S,
) {
    private val n = imu.t.size
    private val dt = 1.0 / imu.fs
    private val s0 = if (n == 0) 0 else min(max(calib.still.first, 0), n - 1)
    private val bias: BiasSteps
    private val omega: Mat
    private val ok: BooleanArray
    private val rate = min(gain * dt, 1.0)

    init {
        if (n <= 1) {
            bias = BiasSteps(intArrayOf(0), arrayOf(calib.gyroBias.copyOf()))
            omega = Mat(0, 3)
            ok = BooleanArray(0)
        } else {
            bias = workingBiasSteps(imu, calib.gyroBias, static, s0, biasUpdateMinS, biasMaxStd, biasMaxJump)
            omega = Mat(n, 3)
            val ok0 = BooleanArray(n)
            val g = imu.gyro.data
            bias.forEachRow(n) { i, b ->
                for (c in 0 until 3) omega.data[3 * i + c] = g[3 * i + c] - b[c]
                ok0[i] = imu.valid[i] && isFinite3(omega.data, 3 * i)
            }
            ok = bridgeGapsInPlace(omega, ok0, imu.fs, gapInterpMaxS)
        }
    }

    /**
     * The (N, 4) orientation with [resets] and the working bias (shared by every call), written
     * into [into] (every row) when given.
     */
    fun integrate(resets: Map<Int, DoubleArray>?, into: Mat? = null): Pair<Mat, BiasSteps> {
        if (n == 0) return Mat(0, 4) to bias
        val q = into ?: Mat(n, 4)
        q.setRow(s0, Quat.normalize(calib.q0))
        if (n == 1) return q to bias
        val reset = resets ?: emptyMap()
        // forwards: step j lands on sample s0 + 1 + j; backwards: step j lands on s0 - 1 - j
        val (fSteps, fValues) = stepResets(reset, n - 1 - s0, { it > s0 }, { it - s0 - 1 })
        integrateSteps(q, s0, 1, n - 1 - s0, omega, ok, dt, static, imu.acc, rate, fSteps, fValues)
        if (s0 > 0) {
            val (bSteps, bValues) = stepResets(reset, s0, { it < s0 }, { s0 - 1 - it })
            integrateSteps(q, s0, -1, s0, omega, ok, dt, static, imu.acc, rate, bSteps, bValues)
        }
        return q to bias
    }

    /**
     * Rows [from, to] (inclusive) of the orientation with [resets], written into [q] (the other
     * rows are not touched): the values [integrate] gives there. The integration is a recurrence
     * from sample s0 outwards in which a reset replaces the running orientation, so each side of
     * s0 is integrated from the nearest reset at or beyond the rows' near end (towards s0), or from
     * s0, to their far end.
     */
    fun integrateRows(q: Mat, resets: Map<Int, DoubleArray>, from: Int, to: Int) {
        if (n == 0) return
        q.setRow(s0, Quat.normalize(calib.q0))
        if (n == 1) return
        val lo = max(from, s0 + 1) // forwards: rows [lo, to]
        if (lo <= to) {
            val rho = resets.keys.filter { it in (s0 + 1)..lo }.maxOrNull() ?: s0
            val (fSteps, fValues) = stepResets(resets, n - 1 - s0, { it > s0 }, { it - s0 - 1 })
            val jFrom = if (rho == s0) 0 else rho - s0 - 1 // the step landing on rho
            integrateSteps(q, s0, 1, to - s0, omega, ok, dt, static, imu.acc, rate, fSteps, fValues, jFrom)
        }
        val hi = min(to, s0 - 1) // backwards: rows [from, hi]
        if (from <= hi) {
            val rho = resets.keys.filter { it in hi until s0 }.minOrNull() ?: s0
            val (bSteps, bValues) = stepResets(resets, s0, { it < s0 }, { s0 - 1 - it })
            val jFrom = if (rho == s0) 0 else s0 - 1 - rho // the step landing on rho
            integrateSteps(q, s0, -1, s0 - from, omega, ok, dt, static, imu.acc, rate, bSteps, bValues, jFrom)
        }
    }
}
