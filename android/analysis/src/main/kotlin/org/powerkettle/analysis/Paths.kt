package org.powerkettle.analysis

import kotlin.math.max
import kotlin.math.sqrt

// Port of `paths.py`: per-rep paths of the bell's centre of mass in the athlete frame
// (x forward, y left, z up).

const val MIN_MOVING_SAMPLES = 50 // fewer finite moving samples in a set: the hint is used as is
const val MOVING_SPEED_MS = 0.1 // horizontal speed above which a sample counts as moving

private fun horizontalUnit(w: DoubleArray): DoubleArray {
    val n = sqrt(w[0] * w[0] + w[1] * w[1])
    require(n > 0.0) { "forward hint has no horizontal component" }
    return doubleArrayOf(w[0] / n, w[1] / n, 0.0)
}

/**
 * Unit horizontal forward (z = 0) of a set: first principal axis (uncentred, so a back and forth
 * swing is one axis) of the horizontal velocity (x, y) over the finite moving samples of
 * `v[set]`, signed to have a non-negative dot with [hintW]. With fewer than [MIN_MOVING_SAMPLES]
 * such samples, the horizontal part of [hintW].
 */
fun athleteForward(v: Mat, set: IntRange, hintW: DoubleArray): DoubleArray {
    val hint = horizontalUnit(hintW)
    var sxx = 0.0
    var sxy = 0.0
    var syy = 0.0
    var moving = 0
    for (i in max(0, set.first)..minOf(v.rows - 1, set.last)) {
        val x = v[i, 0]
        val y = v[i, 1]
        if (!(x.isFinite() && y.isFinite()) || !(sqrt(x * x + y * y) > MOVING_SPEED_MS)) continue
        sxx += x * x; sxy += x * y; syy += y * y
        moving++
    }
    if (moving < MIN_MOVING_SAMPLES) return hint
    val axis = eigh2(sxx, sxy, syy).second // ascending: the last column is the principal axis
    val fx = axis[0][1]
    val fy = axis[1][1]
    return if (fx * hint[0] + fy * hint[1] >= 0.0) doubleArrayOf(fx, fy, 0.0) else doubleArrayOf(-fx, -fy, 0.0)
}

/**
 * (k, 3) path (x, y, z) of the rep [seg] in the athlete frame: the position relative to its value
 * at `iLow`, over [iLow, iEnd], rotated so x = forward, y = left (z cross forward), z = up, and
 * decimated from [fs] to [decimateToHz] by stride `round(fs / decimateToHz)`. NaN rows stay NaN;
 * a NaN at `pos[iLow]` makes the whole path NaN.
 */
fun repPath(pos: Mat, seg: RepSegment, forwardW: DoubleArray, fs: Double = 400.0, decimateToHz: Double = 50.0): Mat {
    val fwd = horizontalUnit(forwardW)
    val lx = -fwd[1]
    val ly = fwd[0]
    val stride = max(1, Math.rint(fs / decimateToHz).toInt())
    val last = minOf(seg.iEnd, pos.rows - 1)
    val n = if (last < seg.iLow) 0 else (last - seg.iLow) / stride + 1
    val out = Mat(n, 3)
    val o0 = doubleArrayOf(pos[seg.iLow, 0], pos[seg.iLow, 1], pos[seg.iLow, 2])
    for (k in 0 until n) {
        val i = seg.iLow + k * stride
        val r0 = pos[i, 0] - o0[0]
        val r1 = pos[i, 1] - o0[1]
        val r2 = pos[i, 2] - o0[2]
        out[k, 0] = r0 * fwd[0] + r1 * fwd[1] + r2 * 0.0
        out[k, 1] = r0 * lx + r1 * ly + r2 * 0.0
        out[k, 2] = r0 * 0.0 + r1 * 0.0 + r2
    }
    return out
}
