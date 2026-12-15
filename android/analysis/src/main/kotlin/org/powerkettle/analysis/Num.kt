package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * The numpy pieces the analysis uses, as plain loops over primitive arrays. Each follows numpy's
 * semantics (NaN propagation, summation order where it matters) and is checked against numpy in
 * NumTest.
 */

/** Least-squares line `y = slope * x + intercept` (`np.polyfit(x, y, 1)`), as (slope, intercept). */
fun polyfitLine(x: DoubleArray, y: DoubleArray): Pair<Double, Double> {
    require(x.size == y.size && x.size >= 2) { "polyfitLine needs at least two points" }
    val n = x.size
    var mx = 0.0
    var my = 0.0
    for (i in 0 until n) { mx += x[i]; my += y[i] }
    mx /= n
    my /= n
    var sxx = 0.0
    var sxy = 0.0
    for (i in 0 until n) {
        val dx = x[i] - mx
        sxx += dx * dx
        sxy += dx * (y[i] - my)
    }
    val slope = sxy / sxx
    return Pair(slope, my - slope * mx)
}

/** `np.hanning(n)`: `0.5 - 0.5 cos(2 pi i / (n - 1))`. */
fun hanning(n: Int): DoubleArray {
    if (n < 1) return DoubleArray(0)
    if (n == 1) return doubleArrayOf(1.0)
    return DoubleArray(n) { 0.5 - 0.5 * cos(2.0 * PI * it / (n - 1)) }
}

/**
 * Sum of `|rfft(resid)[k]|^2` over the bins `k` whose frequency `k / (n / fs)` lies in
 * `[lo, hi]`, above 0 and below `fs / 2` (the selection of `anchors.tremor_rms`). Only those bins
 * are computed, by a direct DFT. [resid] is the signal as given to `rfft` (already tapered).
 */
fun bandPower(resid: DoubleArray, fs: Double, lo: Double, hi: Double): Double {
    val n = resid.size
    if (n == 0) return 0.0
    val d = 1.0 / fs
    val inv = 1.0 / (n * d) // np.fft.rfftfreq: val = 1.0 / (n * d); freq = k * val
    var total = 0.0
    for (k in 0..n / 2) {
        val f = k * inv
        if (!(f >= lo && f <= hi && f > 0 && f < fs / 2)) continue
        var re = 0.0
        var im = 0.0
        for (i in 0 until n) {
            // k*i mod n keeps the angle in [0, 2 pi), so sin/cos stay accurate for long windows
            val ang = 2.0 * PI * ((k.toLong() * i) % n) / n
            re += resid[i] * cos(ang)
            im -= resid[i] * sin(ang)
        }
        total += re * re + im * im
    }
    return total
}

/**
 * Eigen-decomposition of the symmetric matrix `[[a, b], [b, d]]`: ascending eigenvalues and unit
 * eigenvectors as the columns of the returned 2x2 (`vecs[row][col]`; column j belongs to value j).
 * The sign of each vector is arbitrary, as with `np.linalg.eigh`.
 */
fun eigh2(a: Double, b: Double, d: Double): Pair<DoubleArray, Array<DoubleArray>> {
    if (b == 0.0) {
        return if (a <= d) {
            Pair(doubleArrayOf(a, d), arrayOf(doubleArrayOf(1.0, 0.0), doubleArrayOf(0.0, 1.0)))
        } else {
            Pair(doubleArrayOf(d, a), arrayOf(doubleArrayOf(0.0, 1.0), doubleArrayOf(1.0, 0.0)))
        }
    }
    val mean = 0.5 * (a + d)
    val h = 0.5 * (a - d)
    val r = Math.hypot(h, b)
    val l0 = mean - r
    val l1 = mean + r
    // eigenvector of l1: (b, l1 - a) or (l1 - d, b); take the better conditioned one
    var x = l1 - d
    var y = b
    if (abs(l1 - a) + abs(b) > abs(x) + abs(y)) { x = b; y = l1 - a }
    val norm = sqrt(x * x + y * y)
    x /= norm
    y /= norm
    // the other eigenvector is orthogonal: (-y, x)
    return Pair(doubleArrayOf(l0, l1), arrayOf(doubleArrayOf(-y, x), doubleArrayOf(x, y)))
}

/**
 * Row 1 of `np.linalg.pinv(np.vander(m, order + 1, increasing=True))`: the weights `w` with
 * `d/dm` of the least-squares polynomial fit at 0 equal to `sum w[k] x[k]`
 * (`kinematics._derivative_coeffs`). Solves the normal equations for the full-rank case.
 */
fun pinvRow1Vandermonde(m: DoubleArray, order: Int): DoubleArray {
    val p = order + 1
    require(order >= 1 && m.size >= p) { "need order >= 1 and at least ${order + 1} points" }
    val n = m.size
    // V[i][j] = m[i]^j; A = V^T V
    val v = Array(n) { i -> DoubleArray(p).also { r -> var pw = 1.0; for (j in 0 until p) { r[j] = pw; pw *= m[i] } } }
    val a = Array(p) { r -> DoubleArray(p) { c -> var s = 0.0; for (i in 0 until n) s += v[i][r] * v[i][c]; s } }
    // solve A y = e1 (Gaussian elimination, partial pivoting)
    val rhs = DoubleArray(p).also { it[1] = 1.0 }
    for (c in 0 until p) {
        var piv = c
        for (r in c + 1 until p) if (abs(a[r][c]) > abs(a[piv][c])) piv = r
        val tr = a[c]; a[c] = a[piv]; a[piv] = tr
        val tb = rhs[c]; rhs[c] = rhs[piv]; rhs[piv] = tb
        for (r in c + 1 until p) {
            val f = a[r][c] / a[c][c]
            for (k in c until p) a[r][k] -= f * a[c][k]
            rhs[r] -= f * rhs[c]
        }
    }
    val y = DoubleArray(p)
    for (r in p - 1 downTo 0) {
        var s = rhs[r]
        for (k in r + 1 until p) s -= a[r][k] * y[k]
        y[r] = s / a[r][r]
    }
    // row 1 of pinv = y^T V^T
    return DoubleArray(n) { i -> var s = 0.0; for (j in 0 until p) s += y[j] * v[i][j]; s }
}

/** `np.cumsum(x)`. */
fun cumsum(x: DoubleArray): DoubleArray {
    val out = DoubleArray(x.size)
    var s = 0.0
    for (i in x.indices) { s += x[i]; out[i] = s }
    return out
}

/** `np.cumsum(x, axis=0)`. */
fun cumsum(x: Mat): Mat {
    val out = Mat(x.rows, x.cols)
    for (j in 0 until x.cols) {
        var s = 0.0
        for (i in 0 until x.rows) { s += x[i, j]; out[i, j] = s }
    }
    return out
}

/** `calibration._moving_mean`: the mean over every [k] consecutive samples, via the cumsum difference. */
fun movingMean(x: DoubleArray, k: Int): DoubleArray {
    val n = x.size
    if (n < k) return DoubleArray(0)
    val c = DoubleArray(n + 1)
    for (i in 0 until n) c[i + 1] = c[i] + x[i]
    return DoubleArray(n - k + 1) { (c[it + k] - c[it]) / k }
}

/** [movingMean] down each column; row j covers rows j .. j+k-1. */
fun movingMean(x: Mat, k: Int): Mat {
    val out = Mat(maxOf(0, x.rows - k + 1), x.cols)
    for (j in 0 until x.cols) {
        val c = DoubleArray(x.rows + 1)
        for (i in 0 until x.rows) c[i + 1] = c[i] + x[i, j]
        for (i in 0 until out.rows) out[i, j] = (c[i + k] - c[i]) / k
    }
    return out
}

private fun nanMax(a: Double, b: Double) = if (a.isNaN() || b.isNaN()) Double.NaN else if (a >= b) a else b
private fun nanMin(a: Double, b: Double) = if (a.isNaN() || b.isNaN()) Double.NaN else if (a <= b) a else b

/** van Herk / Gil-Werman sliding reduction, as `calibration._sliding`; NaN propagates like np.maximum. */
private inline fun sliding(x: DoubleArray, w: Int, op: (Double, Double) -> Double): DoubleArray {
    val n = x.size
    require(w >= 1) { "window must be positive" }
    if (n < w) return DoubleArray(0)
    val blocks = (n + w - 1) / w
    val padded = DoubleArray(blocks * w) { if (it < n) x[it] else x[n - 1] }
    val prefix = DoubleArray(padded.size)
    val suffix = DoubleArray(padded.size)
    for (b in 0 until blocks) {
        val s = b * w
        prefix[s] = padded[s]
        for (i in 1 until w) prefix[s + i] = op(prefix[s + i - 1], padded[s + i])
        suffix[s + w - 1] = padded[s + w - 1]
        for (i in w - 2 downTo 0) suffix[s + i] = op(suffix[s + i + 1], padded[s + i])
    }
    return DoubleArray(n - w + 1) { op(suffix[it], prefix[it + w - 1]) }
}

/** Sliding maximum over every [w] consecutive samples: element j covers `x[j .. j+w-1]`. */
fun slidingMax(x: DoubleArray, w: Int): DoubleArray = sliding(x, w, ::nanMax)

/** Sliding minimum, see [slidingMax]. */
fun slidingMin(x: DoubleArray, w: Int): DoubleArray = sliding(x, w, ::nanMin)

/** `np.searchsorted(a, v, side="right")` for ascending [a]. */
fun searchsortedRight(a: DoubleArray, v: Double): Int {
    var lo = 0
    var hi = a.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (a[mid] <= v) lo = mid + 1 else hi = mid
    }
    return lo
}

/** `np.nanmean(x)`; NaN when there are no non-NaN values (all NaN or empty). */
fun nanmean(x: DoubleArray): Double {
    var s = 0.0
    var c = 0
    for (v in x) if (!v.isNaN()) { s += v; c++ }
    return if (c == 0) Double.NaN else s / c
}

/** `np.nanmean(x[from:until], axis=0)`: per-column mean ignoring NaN (NaN for an all-NaN column). */
fun nanmean(x: Mat, from: Int, until: Int): DoubleArray {
    val out = DoubleArray(x.cols)
    for (j in 0 until x.cols) {
        var s = 0.0
        var c = 0
        for (i in from until until) {
            val v = x[i, j]
            if (!v.isNaN()) { s += v; c++ }
        }
        out[j] = if (c == 0) Double.NaN else s / c
    }
    return out
}
