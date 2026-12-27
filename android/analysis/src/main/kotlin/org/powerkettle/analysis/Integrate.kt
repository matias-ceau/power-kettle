package org.powerkettle.analysis

/*
 * Drift-free velocity, relative position and power of the bell's centre of mass, port of
 * `integrate.py` (spec 5.6).
 *
 * Velocity: anchors are zero-velocity points (low, top_swing) or windows (rest, top_lockout);
 * v = 0 on them, except at the edges of a rest. Between two consecutive anchors (a segment, from
 * the zero-velocity end of one to that of the next) a_com is integrated with the trapezoid rule
 * from v = 0, then the linear ramp in time that brings the end value back to zero is subtracted:
 *
 *   v(t) = int a dt - (t - t0) / (t1 - t0) * int_{t0}^{t1} a dt
 *
 * so any constant acceleration error (tilt error leaking gravity, accelerometer bias) is removed
 * exactly. Any NaN in a_com over a segment makes the whole segment NaN, including the rest edges
 * it would have integrated (rest cores and lockout windows stay 0). Samples before the first
 * anchor and after the last have no zero-velocity end: NaN.
 *
 * Rest edges: the static mask accepts |a| up to 0.05 g, so a detected rest window also covers the
 * first and last ~0.1 s of a slow lift or set-down. The zero-velocity point of a rest is its core
 * ([restCore]): the window less REST_EDGE_S at each end; the edges are integrated with the
 * segment. A rest edge that borders no segment stays at 0.
 *
 * Position: the trapezoid integral of v, restarting at 0 at every low anchor and at the end of the
 * core of every rest window. NaN velocity propagates until the next restart; there is no origin
 * (NaN) before the first restart.
 *
 * Power: P = m (a_com + g z) . v, with the constant that the detrend takes from a segment's velocity
 * taken from its a_com too (algorithm 5, [segmentPower]), so that force and velocity describe the
 * same motion. Rep power = concentric work / concentric duration.
 *
 * Pipeline: detectAnchors cannot tell a quiet overhead hold from a floor rest; callers run
 * segmentVelocity and segmentPosition, then refineRests (which needs the height), then both once
 * more on the refined anchors before power.
 */

const val REST_EDGE_S = 0.2 // integrated (not forced to zero) at each segment-facing end of a rest window

/**
 * (c0, c1) inclusive: the zero-velocity part of an anchor. For a rest, the window less
 * REST_EDGE_S at each end, never past its middle sample; the whole window otherwise.
 */
fun restCore(a: Anchor, fs: Double): Pair<Int, Int> {
    if (a.kind != AnchorKind.REST) return a.i0 to a.i1
    val m = Math.rint(REST_EDGE_S * fs).toInt()
    val mid = (a.i0 + a.i1) / 2
    return minOf(a.i0 + m, mid) to maxOf(a.i1 - m, mid)
}

private fun sampleRate(t: DoubleArray): Double =
    if (t.size > 1 && t[t.size - 1] > t[0]) (t.size - 1) / (t[t.size - 1] - t[0]) else 1.0

private fun coreStart(a: Anchor, m: Int): Int =
    if (a.kind != AnchorKind.REST) a.i0 else minOf(a.i0 + m, (a.i0 + a.i1) / 2)

private fun coreEnd(a: Anchor, m: Int): Int =
    if (a.kind != AnchorKind.REST) a.i1 else maxOf(a.i1 - m, (a.i0 + a.i1) / 2)

private fun edgeSamples(fs: Double) = Math.rint(REST_EDGE_S * fs).toInt()

/**
 * (N, 3) COM velocity, m/s: zero on every anchor (points and windows; rest edges facing a segment
 * are integrated), integrated and linearly detrended between consecutive anchors; NaN over a
 * segment (its rest edges included) that holds any NaN acceleration, and before the first / after
 * the last anchor.
 */
fun segmentVelocity(aCom: Mat, t: DoubleArray, anchors: List<Anchor>): Mat = segmentVelocityFrom(aCom, t, anchors, 0)

/**
 * Columns [firstCol] to 2 of [segmentVelocity] ((N, 3 - firstCol)): each column is integrated on
 * its own (a segment is NaN when any of the three columns of [aCom] is not finite there), so
 * firstCol 2 gives the vertical velocity alone, as the full computation would.
 */
internal fun segmentVelocityFrom(aCom: Mat, t: DoubleArray, anchors: List<Anchor>, firstCol: Int): Mat {
    val n = aCom.rows
    val w = 3 - firstCol
    val v = Mat.nan(n, w)
    val m = edgeSamples(sampleRate(t))
    val sorted = anchors.sorted()
    for (a in sorted) java.util.Arrays.fill(v.data, w * a.i0, w * minOf(a.i1 + 1, n), 0.0)
    val acc = DoubleArray(3)
    for (k in 0 until sorted.size - 1) {
        val s = coreEnd(sorted[k], m)
        val e = coreStart(sorted[k + 1], m)
        if (e - s < 2) continue // adjacent zero-velocity samples: nothing between them
        var finite = true
        for (i in 3 * s until 3 * (e + 1)) if (!aCom.data[i].isFinite()) { finite = false; break }
        if (!finite) {
            java.util.Arrays.fill(v.data, w * (s + 1), w * e, Double.NaN) // its rest edges too
            continue
        }
        // raw[-1]: the whole-segment integral, summed in the same order as the cumulative one below
        acc.fill(0.0)
        for (i in s until e) {
            val dt = t[i + 1] - t[i]
            for (j in firstCol until 3) acc[j] += 0.5 * (aCom[i + 1, j] + aCom[i, j]) * dt
        }
        val total = acc.copyOf()
        val span = t[e] - t[s]
        acc.fill(0.0)
        for (i in s until e) {
            val dt = t[i + 1] - t[i]
            for (j in firstCol until 3) acc[j] += 0.5 * (aCom[i + 1, j] + aCom[i, j]) * dt
            if (i + 1 < e) {
                val ramp = (t[i + 1] - t[s]) / span
                for (j in firstCol until 3) v[i + 1, j - firstCol] = acc[j] - ramp * total[j]
            }
        }
    }
    return v
}

/**
 * (N, 3) relative COM position, m: trapezoid integral of [v], restarting at 0 at every low anchor
 * and at the end of every rest core. NaN before the first restart and from a NaN velocity to the
 * next restart. Each column is integrated on its own: a [v] of fewer columns (one: the vertical
 * velocity of [segmentVelocityFrom]) gives those columns of the position.
 */
fun segmentPosition(v: Mat, t: DoubleArray, anchors: List<Anchor>): Mat {
    val n = v.rows
    val m = edgeSamples(sampleRate(t))
    val restarts = java.util.TreeSet<Int>()
    for (a in anchors) {
        if (a.kind == AnchorKind.LOW) restarts.add(a.i0)
        else if (a.kind == AnchorKind.REST) restarts.add(coreEnd(a, m))
    }
    val w = v.cols
    val pos = Mat.nan(n, w)
    val list = restarts.toIntArray()
    for (k in list.indices) {
        val s = list[k]
        val e = if (k + 1 < list.size) list[k + 1] else n - 1
        for (j in 0 until w) pos[s, j] = 0.0
        for (i in s until e) {
            val dt = t[i + 1] - t[i]
            for (j in 0 until w) pos[i + 1, j] = pos[i, j] + 0.5 * (v[i + 1, j] + v[i, j]) * dt
        }
    }
    return pos
}

/**
 * (sum of integral a_com dt / sum of T, sum of T) over the segments between consecutive anchors
 * (from the zero-velocity end of one to that of the next, as [segmentVelocity]) that lie inside
 * samples [lo, hi] and hold finite a_com only; (NaN, 0) without one.
 *
 * A segment starts and ends at zero velocity, so its integral of a dt is 0: what remains is the
 * constant the detrend removes. After a constant orientation error E (world frame) the estimate
 * is a_com = E a + (I - E) g_w, so the mean is (I - E) g_w: the tilt error.
 */
fun anchoredMeanAcceleration(aCom: Mat, t: DoubleArray, anchors: List<Anchor>, lo: Int, hi: Int): Pair<DoubleArray, Double> {
    val m = edgeSamples(sampleRate(t))
    val total = DoubleArray(3)
    var dur = 0.0
    val sorted = anchors.sorted()
    val acc = DoubleArray(3)
    for (k in 0 until sorted.size - 1) {
        val s = coreEnd(sorted[k], m)
        val e = coreStart(sorted[k + 1], m)
        if (s < lo || e > hi || e - s < 2) continue
        var finite = true
        for (i in 3 * s until 3 * (e + 1)) if (!aCom.data[i].isFinite()) { finite = false; break }
        if (!finite) continue
        acc.fill(0.0)
        for (i in s until e) {
            val dt = t[i + 1] - t[i]
            for (j in 0 until 3) acc[j] += 0.5 * (aCom[i + 1, j] + aCom[i, j]) * dt
        }
        for (j in 0 until 3) total[j] += acc[j]
        dur += t[e] - t[s]
    }
    return if (dur > 0) DoubleArray(3) { total[it] / dur } to dur else DoubleArray(3) { Double.NaN } to dur
}

/** (N,) power delivered to the bell, W: m (a_com + g z) . v. */
fun power(aCom: Mat, v: Mat, massKg: Double): DoubleArray = DoubleArray(aCom.rows) { i ->
    massKg * (aCom[i, 0] * v[i, 0] + aCom[i, 1] * v[i, 1] + (aCom[i, 2] + G) * v[i, 2])
}

/**
 * [power] with a_com less, over each segment between consecutive anchors, its mean there: the
 * constant error (accelerometer offset, tilt) that [segmentVelocity] removes from [v] by its ramp
 * (a segment starts and ends at zero velocity, so its true mean is 0). Without this, force
 * and velocity describe two different motions: single reps were up to 1.6 % off, and 5.3 % with
 * 40 mg of accelerometer offset (now 0.5 % and 3.7 %; an offset turns with the bell, so only a
 * part of it is constant over a segment). [v] is that of [segmentVelocity] on the same
 * [anchors].
 */
fun segmentPower(aCom: Mat, v: Mat, t: DoubleArray, anchors: List<Anchor>, massKg: Double): DoubleArray {
    val p = power(aCom, v, massKg)
    val m = edgeSamples(sampleRate(t))
    val sorted = anchors.sorted()
    val c = DoubleArray(3)
    for (k in 0 until sorted.size - 1) {
        val s = coreEnd(sorted[k], m)
        val e = coreStart(sorted[k + 1], m)
        if (e - s < 2) continue
        c.fill(0.0)
        for (i in s until e) {
            val dt = t[i + 1] - t[i]
            for (j in 0 until 3) c[j] += 0.5 * (aCom[i + 1, j] + aCom[i, j]) * dt
        }
        val span = t[e] - t[s]
        for (i in s + 1 until e) { // v is 0 at both ends; a segment with a NaN stays NaN
            p[i] -= massKg * (c[0] * v[i, 0] + c[1] * v[i, 1] + c[2] * v[i, 2]) / span
        }
    }
    return p
}

/**
 * Mean power over [iLow, iTop] (inclusive), W: trapezoid work / duration. A degenerate window
 * (iTop <= iLow, zero duration) gives NaN.
 */
fun concentricPower(P: DoubleArray, t: DoubleArray, iLow: Int, iTop: Int): Double {
    if (iTop <= iLow) return Double.NaN
    var work = 0.0
    for (i in iLow until iTop) work += 0.5 * (P[i + 1] + P[i]) * (t[i + 1] - t[i])
    return work / (t[iTop] - t[iLow])
}
