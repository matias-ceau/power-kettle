package org.powerkettle.analysis

import kotlin.math.min
import kotlin.math.sqrt

/*
 * Centre-of-mass acceleration from IMU data, orientation and the COM -> sensor lever arm, port of
 * `kinematics.py`. The accelerometer sits off the bell's centre of mass, so it measures the
 * acceleration of the sensor point. With R = world <- sensor, f the specific force and
 * g_w = (0, 0, -g):
 *
 *   a_s   = R f + g_w                                   (sensor-point acceleration, world)
 *   a_com = a_s - alpha x r_w - omega x (omega x r_w)   (r_w = R lever_arm_s, COM -> sensor)
 *
 * Samples that are invalid or hold NaN propagate NaN (nothing is invented); because the angular
 * acceleration is a Savitzky-Golay derivative, NaN also spreads over the derivative window around
 * such a sample (+-window/2 samples).
 */

private const val G_W_Z = -G

class Kinematics(
    /** (N, 3) m/s^2, world, COM acceleration (not specific force). */
    val aCom: Mat,
    /** (N, 3) rad/s, world, bias-corrected angular velocity. */
    val omegaW: Mat,
    /** (N, 3) rad/s^2, world, angular acceleration. */
    val alphaW: Mat,
    /** (N,) m/s^2, specific-force magnitude |f| in the sensor frame. */
    val fNorm: DoubleArray,
)

/**
 * Weights w (2*half+1) with d/dm of the least-squares polynomial fit at m = 0 equal to
 * sum_k w[k] x[k] (unit sample spacing); the fit order is capped at 2*half.
 */
private fun derivativeCoeffs(half: Int, order: Int): DoubleArray {
    val p = min(order, 2 * half)
    if (p < 1) return DoubleArray(2 * half + 1)
    return pinvRow1Vandermonde(DoubleArray(2 * half + 1) { (it - half).toDouble() }, p)
}

/**
 * First derivative along the rows by a Savitzky-Golay local least-squares polynomial fit
 * ([window] odd samples, polynomial [order]), in units of x per second.
 *
 * Rows within window/2 of either end use a symmetric window shrunk to fit (a row `i` from the
 * edge uses half-width `i`; the fit order is capped at the window size - 1, so the outermost row,
 * a one-sample window, has derivative 0). NaN in a row's window gives NaN for that row. Inputs
 * shorter than 3 rows return zeros (NaN where the input is NaN).
 */
fun savgolDerivative(x: Mat, dt: Double, window: Int = 11, order: Int = 3): Mat {
    require(window >= 1 && window % 2 == 1) { "window must be a positive odd integer" }
    val n = x.rows
    val k = x.cols
    val out = Mat(n, k)
    val half = window / 2
    val coeffs = Array(half + 1) { derivativeCoeffs(it, order) }
    val src = x.data
    val dst = out.data
    fun fill(row: Int, h: Int) {
        val c = coeffs[h]
        for (j in 0 until k) {
            var s = 0.0
            for (m in c.indices) s += c[m] * src[(row - h + m) * k + j]
            dst[row * k + j] = s
        }
    }
    for (i in 0 until min(half, n)) {
        for (row in intArrayOf(i, n - 1 - i).distinct()) fill(row, min(min(row, n - 1 - row), half))
    }
    for (row in half until n - half) fill(row, half)
    for (i in dst.indices) dst[i] /= dt
    return out
}

/**
 * Lever-arm-corrected COM acceleration in the world frame.
 *
 * [quats] (N, 4) is world <- sensor ([estimateOrientation]). [gyroBias] is the sensor-frame bias
 * subtracted from the gyro: (N, 3), or one row for a constant; pass the *working* bias returned
 * by [estimateOrientation]. Default: `calib.gyroBias`. Samples with `imu.valid` false get NaN
 * omega and hence NaN alpha / aCom in the derivative window.
 */
fun comAcceleration(imu: ImuData, quats: Mat, calib: Calibration, gyroBias: Mat? = null): Kinematics {
    val n = imu.t.size
    require(quats.rows == n && quats.cols == 4) { "quats must have shape ($n, 4), got (${quats.rows}, ${quats.cols})" }
    val bias = gyroBias ?: Mat(1, 3, calib.gyroBias.copyOf())
    require(bias.cols == 3 && (bias.rows == n || bias.rows == 1)) {
        "gyroBias must have shape ($n, 3) or (1, 3), got (${bias.rows}, ${bias.cols})"
    }
    val brow = if (bias.rows == 1) 0 else 1

    val r = DoubleArray(9)
    val omegaW = Mat(n, 3)
    val fNorm = DoubleArray(n)
    val acc = imu.acc.data
    val gyro = imu.gyro.data
    for (i in 0 until n) {
        fNorm[i] = sqrt(acc[3 * i] * acc[3 * i] + acc[3 * i + 1] * acc[3 * i + 1] + acc[3 * i + 2] * acc[3 * i + 2])
        rotationInto(quats.data, 4 * i, r)
        val bad = !imu.valid[i]
        val bo = 3 * i * brow
        val ox = if (bad) Double.NaN else gyro[3 * i] - bias.data[bo]
        val oy = if (bad) Double.NaN else gyro[3 * i + 1] - bias.data[bo + 1]
        val oz = if (bad) Double.NaN else gyro[3 * i + 2] - bias.data[bo + 2]
        omegaW.data[3 * i] = r[0] * ox + r[1] * oy + r[2] * oz
        omegaW.data[3 * i + 1] = r[3] * ox + r[4] * oy + r[5] * oz
        omegaW.data[3 * i + 2] = r[6] * ox + r[7] * oy + r[8] * oz
    }
    val alphaW = savgolDerivative(omegaW, 1.0 / imu.fs)

    val aCom = Mat(n, 3)
    val lx = calib.leverArmS[0]
    val ly = calib.leverArmS[1]
    val lz = calib.leverArmS[2]
    val w = omegaW.data
    val al = alphaW.data
    for (i in 0 until n) {
        rotationInto(quats.data, 4 * i, r)
        val bad = !imu.valid[i]
        val fx = if (bad) Double.NaN else acc[3 * i]
        val fy = if (bad) Double.NaN else acc[3 * i + 1]
        val fz = if (bad) Double.NaN else acc[3 * i + 2]
        val asx = r[0] * fx + r[1] * fy + r[2] * fz
        val asy = r[3] * fx + r[4] * fy + r[5] * fz
        val asz = r[6] * fx + r[7] * fy + r[8] * fz + G_W_Z
        val rx = r[0] * lx + r[1] * ly + r[2] * lz
        val ry = r[3] * lx + r[4] * ly + r[5] * lz
        val rz = r[6] * lx + r[7] * ly + r[8] * lz
        val wx = w[3 * i]; val wy = w[3 * i + 1]; val wz = w[3 * i + 2]
        val ax = al[3 * i]; val ay = al[3 * i + 1]; val az = al[3 * i + 2]
        // omega x r, then omega x (omega x r)
        val cx = wy * rz - wz * ry
        val cy = wz * rx - wx * rz
        val cz = wx * ry - wy * rx
        aCom.data[3 * i] = asx - (ay * rz - az * ry) - (wy * cz - wz * cy)
        aCom.data[3 * i + 1] = asy - (az * rx - ax * rz) - (wz * cx - wx * cz)
        aCom.data[3 * i + 2] = asz - (ax * ry - ay * rx) - (wx * cy - wy * cx)
    }
    return Kinematics(aCom, omegaW, alphaW, fNorm)
}

/** The rotation matrix of the quaternion at `q[o..o+3]` (normalised first), as [Quat.toMatrix]. */
private fun rotationInto(q: DoubleArray, o: Int, out: DoubleArray) {
    val n = sqrt(q[o] * q[o] + q[o + 1] * q[o + 1] + q[o + 2] * q[o + 2] + q[o + 3] * q[o + 3])
    val w = q[o] / n; val x = q[o + 1] / n; val y = q[o + 2] / n; val z = q[o + 3] / n
    out[0] = 1 - 2 * (y * y + z * z); out[1] = 2 * (x * y - w * z); out[2] = 2 * (x * z + w * y)
    out[3] = 2 * (x * y + w * z); out[4] = 1 - 2 * (x * x + z * z); out[5] = 2 * (y * z - w * x)
    out[6] = 2 * (x * z - w * y); out[7] = 2 * (y * z + w * x); out[8] = 1 - 2 * (x * x + y * y)
}
