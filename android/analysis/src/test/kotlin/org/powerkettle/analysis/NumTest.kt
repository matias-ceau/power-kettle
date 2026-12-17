package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NumTest {
    private fun assertArr(exp: DoubleArray, act: DoubleArray, tol: Double = 1e-12) {
        assertEquals(exp.size, act.size)
        for (i in exp.indices) assertTrue(abs(exp[i] - act[i]) <= tol, "[$i] expected ${exp[i]}, got ${act[i]}")
    }

    @Test
    fun polyfitLineOnKnownLine() {
        val x = DoubleArray(10) { it.toDouble() }
        val (slope, icpt) = polyfitLine(x, DoubleArray(10) { 3.0 * it - 2.0 })
        assertEquals(3.0, slope, 1e-12)
        assertEquals(-2.0, icpt, 1e-12)
    }

    @Test
    fun polyfitLineMatchesNumpy() {
        // np.polyfit(np.arange(6.), [1,4,2,8,5,9.], 1) -> [1.4, 1.3333333333333333]
        val (s, c) = polyfitLine(DoubleArray(6) { it.toDouble() }, doubleArrayOf(1.0, 4.0, 2.0, 8.0, 5.0, 9.0))
        assertEquals(1.4, s, 1e-13)
        assertEquals(4.0 / 3.0, c, 1e-13)
    }

    @Test
    fun hanningMatchesNumpy() {
        assertArr(doubleArrayOf(0.0, 0.5, 1.0, 0.5, 0.0), hanning(5))
        // np.hanning(8)
        assertArr(doubleArrayOf(0.0, 0.1882550990706332, 0.6112604669781572, 0.9504844339512095,
            0.9504844339512095, 0.6112604669781572, 0.1882550990706332, 0.0), hanning(8))
        assertContentEquals(doubleArrayOf(1.0), hanning(1))
        assertEquals(0, hanning(0).size)
    }

    @Test
    fun bandPowerMatchesNumpyRfft() {
        val n = 1000
        val fs = 400.0
        val y = DoubleArray(n) { i ->
            val k = i.toDouble()
            sin(2 * PI * 50 * k / fs) + 0.5 * sin(2 * PI * 47.3 * k / fs) + 0.3 * sin(0.001 * k * k)
        }
        // k=np.arange(1000.); y=np.sin(2*np.pi*50*k/400)+0.5*np.sin(2*np.pi*47.3*k/400)+0.3*np.sin(0.001*k*k)
        // sp=np.fft.rfft(y); fr=np.fft.rfftfreq(1000,1/400); sel=(fr>=40)&(fr<=60)&(fr>0)&(fr<200)
        // np.sum(np.abs(sp[sel])**2) -> 304741.7073496498
        val p = bandPower(y, fs, 40.0, 60.0)
        assertTrue(abs(p - 304741.7073496498) <= 1e-9 * 304741.7073496498, "got $p")
    }

    @Test
    fun bandPowerSelectsTheSameBinsAsRfftfreq() {
        // Band edges where k / (n * d) and numpy's k * (1 / (n * d)) differ in the last bit.
        // y = np.sin(0.37*i) + np.cos(0.011*i**1.5); sp = np.fft.rfft(y); fr = np.fft.rfftfreq(n, 1/fs)
        // sel = (fr>=lo)&(fr<=hi)&(fr>0)&(fr<fs/2); np.sum(np.abs(sp[sel])**2)
        val cases = listOf(
            doubleArrayOf(737.0, 402.0, 4.0, 12.0, 23102.208630980578),
            doubleArrayOf(1273.0, 402.0, 4.0, 12.0, 37956.52848718346),
            doubleArrayOf(2320.0, 400.0, 5.0, 15.0, 114935.23116659519),
            doubleArrayOf(2450.0, 400.0, 8.0, 12.0, 44311.589435265545),
        )
        for (c in cases) {
            val n = c[0].toInt()
            val y = DoubleArray(n) { sin(0.37 * it) + kotlin.math.cos(0.011 * Math.pow(it.toDouble(), 1.5)) }
            val p = bandPower(y, c[1], c[2], c[3])
            assertTrue(abs(p - c[4]) <= 1e-9 * c[4], "n=$n fs=${c[1]}: expected ${c[4]}, got $p")
        }
    }

    @Test
    fun bandPowerChirpMatchesNumpyAndTheDirectDft() {
        // the chirp-z path (used for long windows) on the numpy cases above
        val y0 = DoubleArray(1000) { i ->
            val k = i.toDouble()
            sin(2 * PI * 50 * k / 400.0) + 0.5 * sin(2 * PI * 47.3 * k / 400.0) + 0.3 * sin(0.001 * k * k)
        }
        val p0 = bandPowerChirp(y0, 400.0, 40.0, 60.0)
        assertTrue(abs(p0 - 304741.7073496498) <= 1e-9 * 304741.7073496498, "got $p0")
        for (c in listOf(doubleArrayOf(737.0, 402.0, 4.0, 12.0, 23102.208630980578),
            doubleArrayOf(2450.0, 400.0, 8.0, 12.0, 44311.589435265545))) {
            val n = c[0].toInt()
            val y = DoubleArray(n) { sin(0.37 * it) + kotlin.math.cos(0.011 * Math.pow(it.toDouble(), 1.5)) }
            val p = bandPowerChirp(y, c[1], c[2], c[3])
            assertTrue(abs(p - c[4]) <= 1e-9 * c[4], "n=$n: expected ${c[4]}, got $p")
        }
        // a long window (bandPower takes the chirp path) against the direct DFT
        val n = 30011
        val y = DoubleArray(n) { 0.02 * sin(2 * PI * 7.3 * it / 400.0) + 0.001 * sin(0.0007 * it.toDouble() * it) }
        val direct = bandPowerDirect(y, 400.0, 4.0, 12.0)
        val p = bandPower(y, 400.0, 4.0, 12.0)
        assertTrue(abs(p - direct) <= 1e-9 * direct, "direct $direct, chirp $p")
        assertEquals(0.0, bandPowerChirp(DoubleArray(16) { 1.0 }, 400.0, 0.0, 200.0), 1e-12)
    }

    @Test
    fun bandPowerExcludesDcAndNyquist() {
        // all power at DC and at Nyquist (alternating): neither bin is part of any band.
        val dc = DoubleArray(16) { 1.0 }
        assertEquals(0.0, bandPower(dc, 400.0, 0.0, 200.0), 1e-12)
        val nyq = DoubleArray(16) { if (it % 2 == 0) 1.0 else -1.0 }
        assertEquals(0.0, bandPower(nyq, 400.0, 0.0, 200.0), 1e-12)
        assertEquals(0.0, bandPower(DoubleArray(0), 400.0, 1.0, 2.0))
    }

    @Test
    fun eigh2Symmetric() {
        val (vals, vecs) = eigh2(2.0, 1.0, 2.0)
        assertArr(doubleArrayOf(1.0, 3.0), vals)
        // np.linalg.eigh([[2,1],[1,2]]) -> columns (-.7071, .7071) and (.7071, .7071), up to sign
        val c0 = doubleArrayOf(vecs[0][0], vecs[1][0])
        val c1 = doubleArrayOf(vecs[0][1], vecs[1][1])
        val r = 1 / Math.sqrt(2.0)
        assertEquals(1.0, abs(c0[0] * -r + c0[1] * r), 1e-12)
        assertEquals(1.0, abs(c1[0] * r + c1[1] * r), 1e-12)
    }

    @Test
    fun eigh2GeneralAndDegenerate() {
        // np.linalg.eigh([[1,.5],[.5,3]]) -> [0.8819660112501051, 3.118033988749895]
        val (vals, vecs) = eigh2(1.0, 0.5, 3.0)
        assertArr(doubleArrayOf(0.8819660112501051, 3.118033988749895), vals)
        for (j in 0..1) {
            val v0 = vecs[0][j]
            val v1 = vecs[1][j]
            assertEquals(1.0, v0 * v0 + v1 * v1, 1e-12)
            assertEquals(vals[j] * v0, 1.0 * v0 + 0.5 * v1, 1e-12)
            assertEquals(vals[j] * v1, 0.5 * v0 + 3.0 * v1, 1e-12)
        }
        val (dv, dvec) = eigh2(2.0, 0.0, 2.0)
        assertArr(doubleArrayOf(2.0, 2.0), dv)
        assertEquals(1.0, dvec[0][0] * dvec[0][0] + dvec[1][0] * dvec[1][0], 1e-12)
        val (sv, svec) = eigh2(5.0, 0.0, 1.0)
        assertArr(doubleArrayOf(1.0, 5.0), sv)
        assertEquals(1.0, abs(svec[1][0]), 1e-12)
        assertEquals(1.0, abs(svec[0][1]), 1e-12)
    }

    @Test
    fun savitzkyGolayRowMatchesNumpy() {
        // m=np.arange(-5,6.); np.linalg.pinv(np.vander(m,4,increasing=True))[1]  (half 5, order 3)
        val exp = doubleArrayOf(5.8275058275058182e-02, -5.7109557109556945e-02, -1.0334110334110322e-01,
            -9.7707847707847573e-02, -5.7498057498057399e-02, 0.0, 5.7498057498057420e-02,
            9.7707847707847559e-02, 1.0334110334110320e-01, 5.7109557109557028e-02, -5.8275058275058238e-02)
        val m = DoubleArray(11) { it - 5.0 }
        assertArr(exp, pinvRow1Vandermonde(m, 3), 1e-14)
        // half 2, order 2: np.linalg.pinv(np.vander(np.arange(-2,3.),3,increasing=True))[1]
        assertArr(doubleArrayOf(-0.2, -0.1, 0.0, 0.1, 0.2), pinvRow1Vandermonde(DoubleArray(5) { it - 2.0 }, 2), 1e-14)
    }

    @Test
    fun movingMeanMatchesCumsumDifference() {
        // c=np.concatenate([[0.],np.cumsum(a)]); (c[3:]-c[:-3])/3
        val a = doubleArrayOf(3.0, 1.0, 4.0, 1.0, 5.0, 9.0, 2.0, 6.0)
        assertArr(doubleArrayOf(8.0 / 3, 2.0, 10.0 / 3, 5.0, 16.0 / 3, 17.0 / 3), movingMean(a, 3))
        val m = Mat(4, 2, doubleArrayOf(1.0, 10.0, 2.0, 20.0, 3.0, 30.0, 4.0, 40.0))
        val mm = movingMean(m, 2)
        assertEquals(3, mm.rows)
        assertArr(doubleArrayOf(1.5, 15.0, 2.5, 25.0, 3.5, 35.0), mm.data)
    }

    @Test
    fun slidingMaxMinAndNan() {
        val a = doubleArrayOf(3.0, 1.0, 4.0, 1.0, 5.0, 9.0, 2.0, 6.0)
        assertArr(doubleArrayOf(4.0, 4.0, 5.0, 9.0, 9.0, 9.0), slidingMax(a, 3))
        assertArr(doubleArrayOf(1.0, 1.0, 1.0, 1.0, 2.0, 2.0), slidingMin(a, 3))
        assertArr(a, slidingMax(a, 1))
        assertArr(doubleArrayOf(9.0), slidingMax(doubleArrayOf(1.0, 9.0, 3.0), 3))
        // np.maximum propagates NaN: windows holding the NaN are NaN.
        val r = slidingMax(doubleArrayOf(1.0, Double.NaN, 3.0, 4.0, 5.0), 2)
        assertTrue(r[0].isNaN() && r[1].isNaN() && r[2] == 4.0 && r[3] == 5.0)
    }

    @Test
    fun cumsumSearchsortedNanmean() {
        assertArr(doubleArrayOf(1.0, 3.0, 6.0), cumsum(doubleArrayOf(1.0, 2.0, 3.0)))
        val cm = cumsum(Mat(3, 2, doubleArrayOf(1.0, 1.0, 2.0, 2.0, 3.0, 3.0)))
        assertArr(doubleArrayOf(1.0, 1.0, 3.0, 3.0, 6.0, 6.0), cm.data)
        // np.searchsorted([1,2,2,3.], v, side='right')
        val s = doubleArrayOf(1.0, 2.0, 2.0, 3.0)
        assertEquals(3, searchsortedRight(s, 2.0))
        assertEquals(0, searchsortedRight(s, 0.5))
        assertEquals(4, searchsortedRight(s, 3.0))
        assertEquals(4, searchsortedRight(s, 9.0))
        // np.nanmean([[1,nan],[3,nan],[5,4.]], axis=0) -> [3., 4.]
        val nm = nanmean(Mat(3, 2, doubleArrayOf(1.0, Double.NaN, 3.0, Double.NaN, 5.0, 4.0)), 0, 3)
        assertArr(doubleArrayOf(3.0, 4.0), nm)
        assertArr(doubleArrayOf(5.0, 4.0), nanmean(Mat(3, 2, doubleArrayOf(1.0, Double.NaN, 3.0, Double.NaN, 5.0, 4.0)), 2, 3))
        assertTrue(nanmean(Mat(1, 1, doubleArrayOf(Double.NaN)), 0, 1)[0].isNaN())
        assertEquals(2.0, nanmean(doubleArrayOf(1.0, Double.NaN, 3.0)))
    }

    /** The FFT pruned to its first outputs gives those outputs bit for bit as the full transform. */
    @Test
    fun fftPrunedToItsFirstOutputsIsExact() {
        val rnd = java.util.Random(11)
        for (bits in 0..12) {
            val m = 1 shl bits
            val cosT = DoubleArray(m / 2) { cos(2.0 * PI * it / m) }
            val sinT = DoubleArray(m / 2) { sin(2.0 * PI * it / m) }
            for (outputs in setOf(1, 3, 17, m / 3 + 1, m / 2, m).filter { it in 1..m }) {
                for (inverse in listOf(false, true)) {
                    val re = DoubleArray(m) { rnd.nextGaussian() * 1e2 }
                    val im = DoubleArray(m) { if (it % 3 == 0) 0.0 else rnd.nextGaussian() }
                    val fullRe = re.copyOf()
                    val fullIm = im.copyOf()
                    fft(fullRe, fullIm, cosT, sinT, inverse)
                    fft(re, im, cosT, sinT, inverse, outputs)
                    for (k in 0 until outputs) {
                        assertEquals(fullRe[k].toRawBits(), re[k].toRawBits(), "re[$k], m $m, outputs $outputs")
                        assertEquals(fullIm[k].toRawBits(), im[k].toRawBits(), "im[$k], m $m, outputs $outputs")
                    }
                }
            }
        }
    }
}
