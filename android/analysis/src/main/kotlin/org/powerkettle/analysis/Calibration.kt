package org.powerkettle.analysis

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Session calibration from a still window (bell standing on the floor), port of `calibration.py`.
 *
 * From the first still window of a recording: gyro bias, bell-up and outward axes in the sensor
 * frame, the COM -> sensor lever arm in the sensor frame, and the initial orientation
 * (world <- sensor, world z up, athlete forward = world +x).
 *
 * The magnitude of the mean specific force at rest, `gMeasured`, should be g; beyond
 * `gTolerance` a warning is issued, and the pipeline divides it out ([correctAccScale]) before
 * every later stage.
 */

const val SMOOTH_SECONDS = 0.1 // averaging length of the per-sample stillness test (suppresses noise)
const val G_ERROR_MAX = 0.10 // fraction of g; beyond this |f| at rest is a scale/range error, not a warning
const val MIN_OUT_PERP = 0.1 // |out - (out.up) up| below this: outward axis is (anti)parallel to up
const val SEED_SECONDS = 0.5 // q0 of a run without a still window: gravity averaged over this much

class CalibrationError(message: String) : IllegalArgumentException(message)

data class CalibrationConfig(
    val stillSeconds: Double = 2.0,
    val gyroStillTol: Double = 0.05, // rad/s, around the window's own mean (the sensor's offset)
    val gyroOffsetMax: Double = 0.2, // rad/s, largest |mean gyro| taken as an offset (11 deg/s)
    val accStillTol: Double = 0.03, // fraction of g
    val gTolerance: Double = 0.02, // fraction of g, beyond which a warning is issued
    val normalAxis: Int = 2, // sensor axis normal to the box base (= bell outward)
    val normalSign: Int = 1,
)

class Calibration(
    /** (3,) rad/s, sensor frame. */
    val gyroBias: DoubleArray,
    /** (3,) unit, bell-up in the sensor frame. */
    val upS: DoubleArray,
    /** (3,) unit, bell outward in the sensor frame. */
    val outS: DoubleArray,
    /** (3,) m, COM -> sensor, sensor frame. */
    val leverArmS: DoubleArray,
    /** (4,) world <- sensor; forward (world +x) = -horizontal(out). */
    val q0: DoubleArray,
    /** The still window; Python's `slice(start, stop)` is `start..stop-1`. */
    val still: IntRange,
    /** m/s^2. */
    val gMeasured: Double,
    val warnings: List<String> = emptyList(),
) {
    fun copy(
        gyroBias: DoubleArray = this.gyroBias,
        upS: DoubleArray = this.upS,
        outS: DoubleArray = this.outS,
        leverArmS: DoubleArray = this.leverArmS,
        q0: DoubleArray = this.q0,
        still: IntRange = this.still,
        gMeasured: Double = this.gMeasured,
        warnings: List<String> = this.warnings,
    ) = Calibration(gyroBias, upS, outS, leverArmS, q0, still, gMeasured, warnings)
}

/** `np.nan_to_num`: NaN to 0, +-inf to the largest finite double. */
private fun nanToNum(v: Double): Double = when {
    v.isNaN() -> 0.0
    v == Double.POSITIVE_INFINITY -> Double.MAX_VALUE
    v == Double.NEGATIVE_INFINITY -> -Double.MAX_VALUE
    else -> v
}

private fun rowNorms(m: Mat): DoubleArray = DoubleArray(m.rows) { i ->
    var s = 0.0
    for (j in 0 until m.cols) s += m[i, j] * m[i, j]
    sqrt(s)
}

private fun finiteRow(m: Mat, i: Int): Boolean = m[i, 0].isFinite() && m[i, 1].isFinite() && m[i, 2].isFinite()

/**
 * First run of `stillSeconds` where every sample is valid and the (0.1 s averaged) readings are
 * steady around the window's own means: each gyro axis within `gyroStillTol`, |acc| and each
 * acceleration axis within `accStillTol` of the mean |acc|. Steadiness, not closeness to 0 or g: a
 * gyro at rest reads its offset (the BMI160's is commonly around 3 deg/s, more than the 0.05 rad/s
 * that algorithm 3 and the Python allow in all), and a mis-scaled accelerometer is reported by
 * [calibrate]. A slow steady turn also reads as a constant rate; it is told from an offset by
 * gravity, which moves over the acceleration axes, and by `gyroOffsetMax`.
 * Returns a range of exactly `stillSeconds`; throws [CalibrationError] when there is none (and on
 * a run too short to hold one).
 */
fun findStillWindow(imu: ImuData, cfg: CalibrationConfig = CalibrationConfig()): IntRange {
    val n = imu.t.size
    // Searched in the first STILL_SEARCH_FIRST_ROWS rows, then (none there) in the whole run: every
    // window that fits in a prefix gets the same verdict there as in the whole run (the moving
    // means' cumulative sums and the sliding extrema's blocks of w rows run from row 0, so a
    // window's values read only rows up to its end), so the first window found in the prefix is
    // the first of the run. A run without a still window there (a late one, or none: a reconnect
    // seeded from the previous run's calibration) costs the prefix on top of the whole run.
    stillWindowIn(imu, cfg, min(n, STILL_SEARCH_FIRST_ROWS))?.let { return it }
    if (n > STILL_SEARCH_FIRST_ROWS) stillWindowIn(imu, cfg, n)?.let { return it }
    throw CalibrationError(
        "no still window of ${pyFixed(cfg.stillSeconds, 1)} s found (gyro steady within ${pyStr(cfg.gyroStillTol)} rad/s " +
            "and below ${pyStr(cfg.gyroOffsetMax)} rad/s, acc steady within ${pyFixed(100 * cfg.accStillTol, 0)} %): start the recording with the bell " +
            "standing still on the floor")
}

private const val STILL_SEARCH_FIRST_ROWS = 1 shl 14 // rows [findStillWindow] searches first (41 s at 400 Hz)

/** The first still window of [findStillWindow] that lies in rows [0, len) of [imu]; null if none. */
private fun stillWindowIn(imu: ImuData, cfg: CalibrationConfig, len: Int): IntRange? {
    val nNeed = ceil(cfg.stillSeconds * imu.fs - 1e-9).toInt()
    val n = len
    val k = max(1, Math.rint(SMOOTH_SECONDS * imu.fs).toInt())
    if (n >= nNeed && nNeed >= k) {
        val okSample = DoubleArray(n) { if (imu.valid[it] && finiteRow(imu.acc, it) && finiteRow(imu.gyro, it)) 1.0 else 0.0 }
        val allValid = movingMean(okSample, k)
        val acc = movingMean(Mat(n, 3, DoubleArray(n * 3) { nanToNum(imu.acc.data[it]) }), k)
        val gyro = movingMean(Mat(n, 3, DoubleArray(n * 3) { nanToNum(imu.gyro.data[it]) }), k)
        val mag = rowNorms(acc)
        val calm = DoubleArray(mag.size) { if (allValid[it] > 1.0 - 1e-9) 1.0 else 0.0 }
        val w = nNeed - k + 1 // consecutive smoothed flags that cover nNeed samples
        if (mag.size >= w) {
            val runCalm = movingMean(calm, w)
            val mean = movingMean(mag, w)
            val still = BooleanArray(mean.size) { runCalm[it] > 1.0 - 1e-9 }
            // One signal at a time, so that only one set of window arrays is held (a 30-minute run).
            keepSteady(still, mag, mean, w) { cfg.accStillTol * mean[it] }
            val offsetSq = DoubleArray(mean.size)
            for (j in 0 until 3) {
                val a = DoubleArray(acc.rows) { acc[it, j] }
                keepSteady(still, a, movingMean(a, w), w) { cfg.accStillTol * mean[it] }
                val g = DoubleArray(gyro.rows) { gyro[it, j] }
                val offset = movingMean(g, w)
                keepSteady(still, g, offset, w) { cfg.gyroStillTol }
                for (s in offsetSq.indices) offsetSq[s] += offset[s] * offset[s]
            }
            for (s in still.indices) {
                if (still[s] && sqrt(offsetSq[s]) < cfg.gyroOffsetMax) return s until s + nNeed
            }
        }
    }
    return null
}

/** Clears [still] at every window of [w] samples of [x] that strays from its [mean] by [tol] (of the window) or more. */
private inline fun keepSteady(still: BooleanArray, x: DoubleArray, mean: DoubleArray, w: Int, tol: (Int) -> Double) {
    val hi = slidingMax(x, w)
    val lo = slidingMin(x, w)
    for (s in still.indices) {
        val t = tol(s)
        if (!(hi[s] - mean[s] < t && mean[s] - lo[s] < t)) still[s] = false
    }
}

/**
 * [calib] (from its own still window) with the mounting of [prior] (a previous run of the session:
 * upS, outS, leverArmS, which do not change while the box stays on the bell); q0 is rebuilt from
 * the window's gravity direction (`calib.upS`) and prior's outS.
 */
fun withMounting(calib: Calibration, prior: Calibration): Calibration = calib.copy(
    upS = prior.upS.copyOf(), outS = prior.outS.copyOf(), leverArmS = prior.leverArmS.copyOf(),
    q0 = initialOrientation(calib.upS, prior.outS),
)

/**
 * A calibration for a run without a still window, from a previous run's [prior]: its mounting,
 * gyro bias and |g|; q0 levelled on the mean specific-force direction over the first run of
 * [static] samples (at most SEED_SECONDS of it; heading from prior's outS) and `still` = that run's
 * first sample, or, without static samples, prior's q0 at sample 0.
 */
fun seededFromPrior(imu: ImuData, prior: Calibration, static: BooleanArray): Calibration {
    val a = static.indexOfFirst { it }
    if (a < 0) return prior.copy(still = 0..0, warnings = emptyList())
    var stop = a
    while (stop < static.size && static[stop]) stop++
    val b = min(stop, a + max(1, Math.rint(SEED_SECONDS * imu.fs).toInt()))
    val f = nanmean(imu.acc, a, b)
    val nf = norm3(f)
    val q0 = initialOrientation(doubleArrayOf(f[0] / nf, f[1] / nf, f[2] / nf), prior.outS)
    return prior.copy(q0 = q0, still = a..a, warnings = emptyList())
}

/** [imu] with the accelerometer scaled by g / `calib.gMeasured` (|f| at rest becomes g); the input is not modified. */
fun correctAccScale(imu: ImuData, calib: Calibration): ImuData {
    val s = G / calib.gMeasured
    val acc = Mat(imu.acc.rows, imu.acc.cols, DoubleArray(imu.acc.data.size) { imu.acc.data[it] * s })
    return ImuData(imu.t, acc, imu.gyro, imu.valid, imu.saturated, imu.fs, imu.firstIndex)
}

/** World <- sensor with upS -> +z and outS -> -x (forward = -horizontal(out)). */
private fun initialOrientation(upS: DoubleArray, outS: DoubleArray): DoubleArray {
    val qUp = Quat.fromTwoVectors(upS, doubleArrayOf(0.0, 0.0, 1.0))
    val h = Quat.rotate(qUp, outS)
    val yaw = PI - atan2(h[1], h[0])
    return Quat.mul(Quat.fromAxisAngle(doubleArrayOf(0.0, 0.0, 1.0), yaw), qUp)
}

/**
 * Calibration of [imu] from [window] (default: [findStillWindow]); throws [CalibrationError] on
 * no window, no valid sample in it, an accelerometer more than G_ERROR_MAX off g, or a box normal
 * parallel to gravity.
 */
fun calibrate(
    imu: ImuData,
    bell: BellProfile,
    cfg: CalibrationConfig = CalibrationConfig(),
    window: IntRange? = null,
): Calibration {
    val win = window ?: findStillWindow(imu, cfg)
    val n = imu.t.size
    val lo = max(0, win.first)
    val hi = min(n, win.last + 1)
    val fMean = DoubleArray(3)
    val gyroBias = DoubleArray(3)
    var count = 0
    for (i in lo until hi) {
        if (imu.valid[i] && finiteRow(imu.acc, i) && finiteRow(imu.gyro, i)) {
            for (j in 0 until 3) {
                fMean[j] += imu.acc[i, j]
                gyroBias[j] += imu.gyro[i, j]
            }
            count++
        }
    }
    if (count == 0) throw CalibrationError("calibration window holds no valid samples")
    for (j in 0 until 3) {
        fMean[j] /= count
        gyroBias[j] /= count
    }

    val gMeasured = norm3(fMean)
    val off = abs(gMeasured - G) / G
    if (off > G_ERROR_MAX) {
        throw CalibrationError(
            "bell is still but |f| is ${pyFixed(100 * off, 1)} % off g - check accelerometer range/scale")
    }
    val upS = DoubleArray(3) { fMean[it] / gMeasured } // at floor rest specific force points along bell-up

    val normal = DoubleArray(3)
    normal[cfg.normalAxis] = cfg.normalSign.toDouble()
    val dot = normal[0] * upS[0] + normal[1] * upS[1] + normal[2] * upS[2]
    var outS = DoubleArray(3) { normal[it] - dot * upS[it] }
    val perp = norm3(outS)
    if (perp < MIN_OUT_PERP) {
        throw CalibrationError(
            "box normal axis is parallel to gravity at rest: the bell is not standing upright " +
                "or normal_axis is wrong")
    }
    outS = DoubleArray(3) { outS[it] / perp }

    val lateral = doubleArrayOf( // bell y = z x x
        upS[1] * outS[2] - upS[2] * outS[1],
        upS[2] * outS[0] - upS[0] * outS[2],
        upS[0] * outS[1] - upS[1] * outS[0],
    )
    val lb = bell.leverArmBellM() // columns of r_sb: bell axes in sensor coordinates
    val leverArmS = DoubleArray(3) { outS[it] * lb[0] + lateral[it] * lb[1] + upS[it] * lb[2] }

    val warnings = ArrayList<String>()
    if (off > cfg.gTolerance) warnings.add("accelerometer magnitude off by ${pyFixed(100 * off, 1)} %")

    return Calibration(gyroBias, upS, outS, leverArmS, initialOrientation(upS, outS), win, gMeasured, warnings)
}
