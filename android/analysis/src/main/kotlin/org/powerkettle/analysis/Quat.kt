package org.powerkettle.analysis

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Quaternion utilities (port of `quat.py`). Scalar-first `[w, x, y, z]`: a single quaternion is
 * a `DoubleArray(4)`, a series a `Mat(n, 4)`; vectors are `DoubleArray(3)` / `Mat(n, 3)`. Where
 * Python broadcasts, the overloads cover the series x series, series x single and single x series
 * cases, each equal row by row to the single form.
 *
 * `rotate(q, v)` maps body -> world (v' = q v q*). `integrate` applies body-frame angular rates by
 * right-multiplication: q_next = q (x) exp(omega * dt / 2).
 */
object Quat {
    // ---- kernels on (array, offset) so the series forms allocate only their result ----
    private fun mulInto(a: DoubleArray, ao: Int, b: DoubleArray, bo: Int, out: DoubleArray, oo: Int) {
        val aw = a[ao]; val ax = a[ao + 1]; val ay = a[ao + 2]; val az = a[ao + 3]
        val bw = b[bo]; val bx = b[bo + 1]; val by = b[bo + 2]; val bz = b[bo + 3]
        out[oo] = aw * bw - ax * bx - ay * by - az * bz
        out[oo + 1] = aw * bx + ax * bw + ay * bz - az * by
        out[oo + 2] = aw * by - ax * bz + ay * bw + az * bx
        out[oo + 3] = aw * bz + ax * by - ay * bx + az * bw
    }

    private fun normalizeAt(q: DoubleArray, o: Int) {
        val n = sqrt(q[o] * q[o] + q[o + 1] * q[o + 1] + q[o + 2] * q[o + 2] + q[o + 3] * q[o + 3])
        q[o] /= n; q[o + 1] /= n; q[o + 2] /= n; q[o + 3] /= n
    }

    private fun rotateInto(q: DoubleArray, qo: Int, v: DoubleArray, vo: Int, out: DoubleArray, oo: Int) {
        val qx = q[qo + 1]; val qy = q[qo + 2]; val qz = q[qo + 3]
        val vx = v[vo]; val vy = v[vo + 1]; val vz = v[vo + 2]
        val tx = 2.0 * (qy * vz - qz * vy)
        val ty = 2.0 * (qz * vx - qx * vz)
        val tz = 2.0 * (qx * vy - qy * vx)
        val w = q[qo]
        out[oo] = vx + w * tx + (qy * tz - qz * ty)
        out[oo + 1] = vy + w * ty + (qz * tx - qx * tz)
        out[oo + 2] = vz + w * tz + (qx * ty - qy * tx)
    }

    private fun integrateInto(
        q: DoubleArray, qo: Int, om: DoubleArray, oo: Int, dt: Double, out: DoubleArray, outo: Int,
    ) {
        val tx = om[oo] * dt; val ty = om[oo + 1] * dt; val tz = om[oo + 2] * dt
        val theta = sqrt(tx * tx + ty * ty + tz * tz)
        val half = 0.5 * theta
        val k = if (theta < 1e-12) 0.5 else sin(half) / theta
        val w = cos(half)
        val ax = k * tx; val ay = k * ty; val az = k * tz
        val qw = q[qo]; val qx = q[qo + 1]; val qy = q[qo + 2]; val qz = q[qo + 3]
        out[outo] = qw * w - qx * ax - qy * ay - qz * az
        out[outo + 1] = qw * ax + qx * w + qy * az - qz * ay
        out[outo + 2] = qw * ay - qx * az + qy * w + qz * ax
        out[outo + 3] = qw * az + qx * ay - qy * ax + qz * w
        normalizeAt(out, outo)
    }

    private fun checkCols(m: Mat, c: Int, what: String) = require(m.cols == c) { "$what needs $c columns, got ${m.cols}" }

    // ---- mul ----
    /** Hamilton product a (x) b. */
    fun mul(a: DoubleArray, b: DoubleArray): DoubleArray = DoubleArray(4).also { mulInto(a, 0, b, 0, it, 0) }

    fun mul(a: Mat, b: Mat): Mat {
        checkCols(a, 4, "mul"); checkCols(b, 4, "mul")
        require(a.rows == b.rows) { "mul: ${a.rows} vs ${b.rows} rows" }
        val out = Mat(a.rows, 4)
        for (i in 0 until a.rows) mulInto(a.data, 4 * i, b.data, 4 * i, out.data, 4 * i)
        return out
    }

    fun mul(a: Mat, b: DoubleArray): Mat {
        checkCols(a, 4, "mul")
        val out = Mat(a.rows, 4)
        for (i in 0 until a.rows) mulInto(a.data, 4 * i, b, 0, out.data, 4 * i)
        return out
    }

    fun mul(a: DoubleArray, b: Mat): Mat {
        checkCols(b, 4, "mul")
        val out = Mat(b.rows, 4)
        for (i in 0 until b.rows) mulInto(a, 0, b.data, 4 * i, out.data, 4 * i)
        return out
    }

    // ---- conj ----
    fun conj(q: DoubleArray): DoubleArray = doubleArrayOf(q[0], -q[1], -q[2], -q[3])

    fun conj(q: Mat): Mat {
        checkCols(q, 4, "conj")
        val out = q.copy()
        for (i in 0 until q.rows) { out.data[4 * i + 1] = -out.data[4 * i + 1]; out.data[4 * i + 2] = -out.data[4 * i + 2]; out.data[4 * i + 3] = -out.data[4 * i + 3] }
        return out
    }

    // ---- normalize ----
    fun normalize(q: DoubleArray): DoubleArray = q.copyOf().also { normalizeAt(it, 0) }

    fun normalize(q: Mat): Mat {
        checkCols(q, 4, "normalize")
        val out = q.copy()
        for (i in 0 until q.rows) normalizeAt(out.data, 4 * i)
        return out
    }

    // ---- rotate ----
    /** Rotate vector v by quaternion q (body -> world). */
    fun rotate(q: DoubleArray, v: DoubleArray): DoubleArray = DoubleArray(3).also { rotateInto(q, 0, v, 0, it, 0) }

    fun rotate(q: Mat, v: Mat): Mat {
        checkCols(q, 4, "rotate"); checkCols(v, 3, "rotate")
        require(q.rows == v.rows) { "rotate: ${q.rows} vs ${v.rows} rows" }
        val out = Mat(q.rows, 3)
        for (i in 0 until q.rows) rotateInto(q.data, 4 * i, v.data, 3 * i, out.data, 3 * i)
        return out
    }

    /** Every quaternion of the series applied to one vector. */
    fun rotate(q: Mat, v: DoubleArray): Mat {
        checkCols(q, 4, "rotate")
        val out = Mat(q.rows, 3)
        for (i in 0 until q.rows) rotateInto(q.data, 4 * i, v, 0, out.data, 3 * i)
        return out
    }

    /** Rows [from, until) of the series applied to one vector (`rotate(q.slice(from, until), v)` without the slice). */
    fun rotate(q: Mat, v: DoubleArray, from: Int, until: Int): Mat {
        checkCols(q, 4, "rotate")
        require(from in 0..until && until <= q.rows) { "rotate: rows [$from, $until) of ${q.rows}" }
        val out = Mat(until - from, 3)
        for (i in from until until) rotateInto(q.data, 4 * i, v, 0, out.data, 3 * (i - from))
        return out
    }

    /** One quaternion applied to every vector of the series. */
    fun rotate(q: DoubleArray, v: Mat): Mat {
        checkCols(v, 3, "rotate")
        val out = Mat(v.rows, 3)
        for (i in 0 until v.rows) rotateInto(q, 0, v.data, 3 * i, out.data, 3 * i)
        return out
    }

    // ---- fromAxisAngle ----
    private fun axisAngleInto(ax: DoubleArray, ao: Int, angle: Double, out: DoubleArray, oo: Int) {
        val n = sqrt(ax[ao] * ax[ao] + ax[ao + 1] * ax[ao + 1] + ax[ao + 2] * ax[ao + 2])
        val half = 0.5 * angle
        val s = sin(half)
        out[oo] = cos(half)
        out[oo + 1] = s * (ax[ao] / n)
        out[oo + 2] = s * (ax[ao + 1] / n)
        out[oo + 3] = s * (ax[ao + 2] / n)
    }

    fun fromAxisAngle(axis: DoubleArray, angle: Double): DoubleArray =
        DoubleArray(4).also { axisAngleInto(axis, 0, angle, it, 0) }

    /** One axis, one angle per row. */
    fun fromAxisAngle(axis: DoubleArray, angle: DoubleArray): Mat {
        val out = Mat(angle.size, 4)
        for (i in angle.indices) axisAngleInto(axis, 0, angle[i], out.data, 4 * i)
        return out
    }

    /** An axis and an angle per row. */
    fun fromAxisAngle(axis: Mat, angle: DoubleArray): Mat {
        checkCols(axis, 3, "fromAxisAngle")
        require(axis.rows == angle.size) { "fromAxisAngle: ${axis.rows} axes, ${angle.size} angles" }
        val out = Mat(angle.size, 4)
        for (i in angle.indices) axisAngleInto(axis.data, 3 * i, angle[i], out.data, 4 * i)
        return out
    }

    // ---- fromTwoVectors ----
    private fun twoVectorsInto(a: DoubleArray, ao: Int, b: DoubleArray, bo: Int, out: DoubleArray, oo: Int) {
        val na = sqrt(a[ao] * a[ao] + a[ao + 1] * a[ao + 1] + a[ao + 2] * a[ao + 2])
        val nb = sqrt(b[bo] * b[bo] + b[bo + 1] * b[bo + 1] + b[bo + 2] * b[bo + 2])
        val ax = a[ao] / na; val ay = a[ao + 1] / na; val az = a[ao + 2] / na
        val bx = b[bo] / nb; val by = b[bo + 1] / nb; val bz = b[bo + 2] / nb
        val d = ax * bx + ay * by + az * bz
        if (d < -1.0 + 1e-12) {
            // Antiparallel: rotate pi about any axis perpendicular to a.
            val hx = if (kotlin.math.abs(ax) < 0.9) 1.0 else 0.0
            val hy = if (kotlin.math.abs(ax) < 0.9) 0.0 else 1.0
            val px = ay * 0.0 - az * hy
            val py = az * hx - ax * 0.0
            val pz = ax * hy - ay * hx
            val pn = sqrt(px * px + py * py + pz * pz)
            out[oo] = 0.0; out[oo + 1] = px / pn; out[oo + 2] = py / pn; out[oo + 3] = pz / pn
        } else {
            out[oo] = 1.0 + d
            out[oo + 1] = ay * bz - az * by
            out[oo + 2] = az * bx - ax * bz
            out[oo + 3] = ax * by - ay * bx
        }
        normalizeAt(out, oo)
    }

    /** Shortest-arc quaternion rotating direction a onto direction b. */
    fun fromTwoVectors(a: DoubleArray, b: DoubleArray): DoubleArray =
        DoubleArray(4).also { twoVectorsInto(a, 0, b, 0, it, 0) }

    fun fromTwoVectors(a: Mat, b: Mat): Mat {
        checkCols(a, 3, "fromTwoVectors"); checkCols(b, 3, "fromTwoVectors")
        require(a.rows == b.rows) { "fromTwoVectors: ${a.rows} vs ${b.rows} rows" }
        val out = Mat(a.rows, 4)
        for (i in 0 until a.rows) twoVectorsInto(a.data, 3 * i, b.data, 3 * i, out.data, 4 * i)
        return out
    }

    // ---- toMatrix ----
    private fun matrixInto(q: DoubleArray, o: Int, out: DoubleArray, oo: Int) {
        val n = sqrt(q[o] * q[o] + q[o + 1] * q[o + 1] + q[o + 2] * q[o + 2] + q[o + 3] * q[o + 3])
        val w = q[o] / n; val x = q[o + 1] / n; val y = q[o + 2] / n; val z = q[o + 3] / n
        out[oo] = 1 - 2 * (y * y + z * z); out[oo + 1] = 2 * (x * y - w * z); out[oo + 2] = 2 * (x * z + w * y)
        out[oo + 3] = 2 * (x * y + w * z); out[oo + 4] = 1 - 2 * (x * x + z * z); out[oo + 5] = 2 * (y * z - w * x)
        out[oo + 6] = 2 * (x * z - w * y); out[oo + 7] = 2 * (y * z + w * x); out[oo + 8] = 1 - 2 * (x * x + y * y)
    }

    /** Rotation matrix (body -> world), the 3x3 flattened row-major into a `DoubleArray(9)`. */
    fun toMatrix(q: DoubleArray): DoubleArray = DoubleArray(9).also { matrixInto(q, 0, it, 0) }

    /** One rotation matrix per row, each flattened row-major: `Mat(n, 9)`. */
    fun toMatrix(q: Mat): Mat {
        checkCols(q, 4, "toMatrix")
        val out = Mat(q.rows, 9)
        for (i in 0 until q.rows) matrixInto(q.data, 4 * i, out.data, 9 * i)
        return out
    }

    // ---- angleBetween ----
    /** Angle in rad between 3-vectors a and b (numerically stable atan2 form). */
    fun angleBetween(a: DoubleArray, b: DoubleArray): Double = angleAt3(a, 0, b, 0)

    private fun angleAt3(a: DoubleArray, ao: Int, b: DoubleArray, bo: Int): Double {
        val cx = a[ao + 1] * b[bo + 2] - a[ao + 2] * b[bo + 1]
        val cy = a[ao + 2] * b[bo] - a[ao] * b[bo + 2]
        val cz = a[ao] * b[bo + 1] - a[ao + 1] * b[bo]
        return atan2(sqrt(cx * cx + cy * cy + cz * cz), a[ao] * b[bo] + a[ao + 1] * b[bo + 1] + a[ao + 2] * b[bo + 2])
    }

    fun angleBetween(a: Mat, b: Mat): DoubleArray {
        checkCols(a, 3, "angleBetween"); checkCols(b, 3, "angleBetween")
        require(a.rows == b.rows) { "angleBetween: ${a.rows} vs ${b.rows} rows" }
        return DoubleArray(a.rows) { angleAt3(a.data, 3 * it, b.data, 3 * it) }
    }

    fun angleBetween(a: Mat, b: DoubleArray): DoubleArray {
        checkCols(a, 3, "angleBetween")
        return DoubleArray(a.rows) { angleAt3(a.data, 3 * it, b, 0) }
    }

    // ---- integrate ----
    /** One exact exponential-map step with body-frame rates (rad/s) over dt (s). */
    fun integrate(q: DoubleArray, omegaBody: DoubleArray, dt: Double): DoubleArray =
        DoubleArray(4).also { integrateInto(q, 0, omegaBody, 0, dt, it, 0) }

    /** A step per row with a common dt. */
    fun integrate(q: Mat, omegaBody: Mat, dt: Double): Mat {
        checkCols(q, 4, "integrate"); checkCols(omegaBody, 3, "integrate")
        require(q.rows == omegaBody.rows) { "integrate: ${q.rows} vs ${omegaBody.rows} rows" }
        val out = Mat(q.rows, 4)
        for (i in 0 until q.rows) integrateInto(q.data, 4 * i, omegaBody.data, 3 * i, dt, out.data, 4 * i)
        return out
    }

    /** A step per row with a dt per row. */
    fun integrate(q: Mat, omegaBody: Mat, dt: DoubleArray): Mat {
        checkCols(q, 4, "integrate"); checkCols(omegaBody, 3, "integrate")
        require(q.rows == omegaBody.rows && q.rows == dt.size) { "integrate: ${q.rows}, ${omegaBody.rows}, ${dt.size} rows" }
        val out = Mat(q.rows, 4)
        for (i in 0 until q.rows) integrateInto(q.data, 4 * i, omegaBody.data, 3 * i, dt[i], out.data, 4 * i)
        return out
    }
}
