package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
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

/** Direct DFTs up to this many (samples x bins) operations; beyond, the chirp-z transform. */
private const val DIRECT_DFT_MAX_OPS = 1L shl 18

/**
 * The first and last bin `k` whose `np.fft.rfftfreq` frequency `k * (1 / (n * d))` lies in
 * `[lo, hi]`, above 0 and below `fs / 2` (contiguous: the frequency grows with k); null if none.
 */
private fun bandBins(n: Int, fs: Double, lo: Double, hi: Double): IntArray? {
    val d = 1.0 / fs
    val inv = 1.0 / (n * d) // np.fft.rfftfreq: val = 1.0 / (n * d); freq = k * val
    var k0 = -1
    var k1 = -1
    for (k in 0..n / 2) {
        val f = k * inv
        if (f >= lo && f <= hi && f > 0 && f < fs / 2) {
            if (k0 < 0) k0 = k
            k1 = k
        }
    }
    return if (k0 < 0) null else intArrayOf(k0, k1)
}

/**
 * Sum of `|rfft(resid)[k]|^2` over the bins `k` whose frequency `k * (1 / (n / fs))` lies in
 * `[lo, hi]`, above 0 and below `fs / 2` (the selection of `anchors.tremor_rms`). Only those bins
 * are computed: by a direct DFT for a short signal, else by the chirp-z transform (FFT-based, so a
 * window as long as a whole session costs O(n log n), not O(n^2)). [resid] is the signal as given
 * to `rfft` (already tapered).
 */
fun bandPower(resid: DoubleArray, fs: Double, lo: Double, hi: Double): Double =
    BandPowerPlan(resid.size, fs, lo, hi).power(resid)

/** [bandPower] by the chirp-z transform (Bluestein), whatever the length. */
internal fun bandPowerChirp(resid: DoubleArray, fs: Double, lo: Double, hi: Double): Double =
    BandPowerPlan(resid.size, fs, lo, hi, forceChirp = true).power(resid)

/** [bandPower] by a direct DFT of the selected bins (O(n x bins)). */
internal fun bandPowerDirect(resid: DoubleArray, fs: Double, lo: Double, hi: Double): Double =
    BandPowerPlan(resid.size, fs, lo, hi, forceDirect = true).power(resid)

/**
 * [bandPower] for any number of signals of length [n] at the same `fs` and band: the bins, and for
 * the chirp-z path the kernel's FFT, the twiddle tables and the work buffers, are made once
 * (`anchors.tremorRms` applies one plan to its three axes). Not thread-safe (shared buffers).
 *
 * Chirp-z: X[k0 + k] = e^{-i pi k^2 / n} sum_j a[j] c[k - j] with a[j] = x[j] e^{-i pi (j^2 + 2 j k0) / n}
 * and c[t] = e^{i pi t^2 / n}: a linear convolution, done circularly in m >= n + b - 1 points. The
 * outer chirp has modulus 1, so |X|^2 = |convolution|^2. Exponents are reduced mod 2n (exact in
 * Long) so the angles stay in [0, 2 pi).
 */
internal class BandPowerPlan(
    private val n: Int, fs: Double, lo: Double, hi: Double, forceChirp: Boolean = false, forceDirect: Boolean = false,
    twiddles: FftTwiddles? = null,
) {
    private val k0: Int
    private val b: Int // number of bins; 0: none
    private val chirp: Boolean
    private var m = 1
    private var cr = DoubleArray(0)
    private var ci = DoubleArray(0)
    private var cosT = DoubleArray(0)
    private var sinT = DoubleArray(0)
    private var ar = DoubleArray(0)
    private var ai = DoubleArray(0)

    init {
        val bins = if (n == 0) null else bandBins(n, fs, lo, hi)
        k0 = bins?.get(0) ?: 0
        b = if (bins == null) 0 else bins[1] - bins[0] + 1
        chirp = b > 0 && !forceDirect && (forceChirp || n.toLong() * b > DIRECT_DFT_MAX_OPS)
        if (chirp) {
            while (m < n + b - 1) m = m shl 1
            val twoN = 2L * n
            cr = DoubleArray(m)
            ci = DoubleArray(m)
            for (t in -(n - 1) until b) {
                val ang = PI * ((t.toLong() * t) % twoN) / n
                val idx = if (t >= 0) t else m + t
                cr[idx] = cos(ang)
                ci[idx] = sin(ang)
            }
            val tw = (twiddles ?: FftTwiddles()).of(m)
            cosT = tw.first
            sinT = tw.second
            fft(cr, ci, cosT, sinT, false)
            ar = DoubleArray(m)
            ai = DoubleArray(m)
        }
    }

    fun power(resid: DoubleArray): Double {
        require(resid.size == n) { "plan for $n samples given ${resid.size}" }
        if (b == 0) return 0.0
        return if (chirp) chirpPower(resid) else directPower(resid)
    }

    /**
     * cos / sin of the angle `2 pi j / n` of every residue j = k i mod n of the direct DFT, made
     * once per plan (the plan's signals share them): each term reads the value its own cos / sin
     * call would return for that angle, so the sums are those of computing it per term.
     */
    private val dftCos: DoubleArray by lazy(LazyThreadSafetyMode.NONE) { DoubleArray(n) { cos(2.0 * PI * it.toLong() / n) } }
    private val dftSin: DoubleArray by lazy(LazyThreadSafetyMode.NONE) { DoubleArray(n) { sin(2.0 * PI * it.toLong() / n) } }

    private fun directPower(resid: DoubleArray): Double {
        val cs = dftCos
        val sn = dftSin
        var total = 0.0
        for (k in k0 until k0 + b) {
            var re = 0.0
            var im = 0.0
            var j = 0 // k*i mod n keeps the angle in [0, 2 pi), so sin/cos stay accurate for long windows
            for (i in 0 until n) {
                re += resid[i] * cs[j]
                im -= resid[i] * sn[j]
                j += k
                if (j >= n) j -= n // k < n (a bin below fs / 2), so one subtraction
            }
            total += re * re + im * im
        }
        return total
    }

    /** cos / sin of the input chirp's angle at every sample, made once per plan (its signals share them). */
    private val chirpCos: DoubleArray by lazy(LazyThreadSafetyMode.NONE) { DoubleArray(n) { cos(chirpAngle(it)) } }
    private val chirpSin: DoubleArray by lazy(LazyThreadSafetyMode.NONE) { DoubleArray(n) { sin(chirpAngle(it)) } }

    private fun chirpAngle(j: Int): Double = PI * ((j.toLong() * j + 2L * j * k0) % (2L * n)) / n

    private fun chirpPower(resid: DoubleArray): Double {
        val cs = chirpCos
        val sn = chirpSin
        for (j in 0 until n) {
            ar[j] = resid[j] * cs[j]
            ai[j] = -resid[j] * sn[j]
        }
        java.util.Arrays.fill(ar, n, m, 0.0)
        java.util.Arrays.fill(ai, n, m, 0.0)
        fft(ar, ai, cosT, sinT, false)
        for (k in 0 until m) {
            val re = ar[k] * cr[k] - ai[k] * ci[k]
            ai[k] = ar[k] * ci[k] + ai[k] * cr[k]
            ar[k] = re
        }
        fft(ar, ai, cosT, sinT, true, outputs = b) // only the b bins are read
        var total = 0.0
        for (k in 0 until b) total += ar[k] * ar[k] + ai[k] * ai[k]
        return total / (m.toDouble() * m) // the inverse FFT is unscaled
    }
}


/**
 * The FFT's twiddle tables (cos / sin of 2 pi j / m, j < m / 2) of the last length asked for, kept
 * for the next plan of that length: a static run growing tick after tick in a live window keeps
 * its FFT length (a power of two) for many ticks. The same expression as made anew, so the same
 * values. One owner at a time (not thread-safe): a [LiveAnalyser], or one [staticWindows] call.
 */
internal class FftTwiddles {
    private var m = -1
    private var tables: Pair<DoubleArray, DoubleArray> = DoubleArray(0) to DoubleArray(0)

    /** (cos, sin) tables of length [m] / 2 (read only). */
    fun of(m: Int): Pair<DoubleArray, DoubleArray> {
        if (m != this.m) {
            tables = DoubleArray(m / 2) { cos(2.0 * PI * it / m) } to DoubleArray(m / 2) { sin(2.0 * PI * it / m) }
            this.m = m
        }
        return tables
    }
}

/**
 * In-place radix-2 complex FFT of a power-of-two length (`e^{-2 pi i jk/m}`; [inverse]: `e^{+...}`, unscaled).
 *
 * [outputs]: only elements [0, outputs) of the result are wanted (the others are left unspecified).
 * The butterfly at offset k of a stage of length L writes offsets k and k + L/2 of its block from
 * offset k of its two half-blocks, so the first `outputs` elements need, at every stage, only the
 * butterflies at offsets k < min(L/2, outputs) of every block: those are computed exactly as in
 * the full transform (same inputs, same operations), the others skipped.
 */
internal fun fft(
    re: DoubleArray, im: DoubleArray, cosT: DoubleArray, sinT: DoubleArray, inverse: Boolean, outputs: Int = re.size,
) {
    val m = re.size
    var j = 0
    for (i in 1 until m) { // bit-reversal permutation
        var bit = m shr 1
        while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
        j = j xor bit
        if (i < j) {
            var t = re[i]; re[i] = re[j]; re[j] = t
            t = im[i]; im[i] = im[j]; im[j] = t
        }
    }
    var len = 2
    while (len <= m) {
        val half = len shr 1
        val step = m / len
        val ks = min(half, outputs)
        for (s in 0 until m step len) {
            for (k in 0 until ks) {
                val wr = cosT[k * step]
                val wi = if (inverse) sinT[k * step] else -sinT[k * step]
                val p = s + k
                val q = p + half
                val xr = re[q] * wr - im[q] * wi
                val xi = re[q] * wi + im[q] * wr
                re[q] = re[p] - xr
                im[q] = im[p] - xi
                re[p] += xr
                im[p] += xi
            }
        }
        len = len shl 1
    }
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

/** |v| of the 3-vector at [o] of [d] (`np.linalg.norm` of a 3-vector, summed in order x, y, z). */
internal fun norm3(d: DoubleArray, o: Int = 0): Double = sqrt(d[o] * d[o] + d[o + 1] * d[o + 1] + d[o + 2] * d[o + 2])

/** Dot product of two 3-vectors (summed in order x, y, z). */
internal fun dot3(a: DoubleArray, b: DoubleArray): Double = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]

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

/** `np.min` over x[from, until): NaN if any element is NaN. */
internal fun npMin(x: DoubleArray, from: Int, until: Int): Double {
    var m = Double.POSITIVE_INFINITY
    for (j in from until until) {
        val v = x[j]
        if (v.isNaN()) return Double.NaN
        if (v < m) m = v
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

/** `np.sum` of a contiguous float64 array: numpy's pairwise summation, bit for bit. */
internal fun pairwiseSum(a: DoubleArray, from: Int = 0, until: Int = a.size): Double {
    val n = until - from
    if (n < 8) {
        var res = -0.0
        for (i in from until until) res += a[i]
        return res
    }
    if (n <= 128) {
        val r = DoubleArray(8) { a[from + it] }
        var i = 8
        while (i < n - n % 8) {
            for (j in 0 until 8) r[j] += a[from + i + j]
            i += 8
        }
        var res = ((r[0] + r[1]) + (r[2] + r[3])) + ((r[4] + r[5]) + (r[6] + r[7]))
        while (i < n) res += a[from + i++]
        return res
    }
    var n2 = n / 2
    n2 -= n2 % 8
    return pairwiseSum(a, from, from + n2) + pairwiseSum(a, from + n2, until)
}
