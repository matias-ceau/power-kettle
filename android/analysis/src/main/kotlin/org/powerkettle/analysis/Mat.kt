package org.powerkettle.analysis

/**
 * A row-major `rows x cols` matrix of doubles: the Kotlin counterpart of the `(N, k)` numpy
 * arrays of the Python analysis (samples are rows). Vectors are `DoubleArray(3)`, quaternions
 * `DoubleArray(4)` (w, x, y, z) and quaternion series `Mat(n, 4)`.
 */
class Mat(val rows: Int, val cols: Int, val data: DoubleArray = DoubleArray(rows * cols)) {
    init {
        require(rows >= 0 && cols >= 0 && data.size == rows * cols) {
            "Mat($rows, $cols) needs ${rows.toLong() * cols} values, got ${data.size}"
        }
    }

    operator fun get(i: Int, j: Int): Double = data[i * cols + j]

    operator fun set(i: Int, j: Int, v: Double) {
        data[i * cols + j] = v
    }

    /** A copy of row [i]. */
    fun row(i: Int): DoubleArray = data.copyOfRange(i * cols, (i + 1) * cols)

    fun setRow(i: Int, v: DoubleArray) {
        require(v.size == cols) { "row of ${v.size} values into $cols columns" }
        System.arraycopy(v, 0, data, i * cols, cols)
    }

    /** A copy of rows `[from, until)`, like numpy's `a[from:until]` but not a view. */
    fun slice(from: Int, until: Int): Mat {
        require(from in 0..until && until <= rows) { "slice [$from, $until) of $rows rows" }
        return Mat(until - from, cols, data.copyOfRange(from * cols, until * cols))
    }

    fun copy(): Mat = Mat(rows, cols, data.copyOf())

    companion object {
        fun nan(rows: Int, cols: Int): Mat = Mat(rows, cols, DoubleArray(rows * cols) { Double.NaN })
    }
}
