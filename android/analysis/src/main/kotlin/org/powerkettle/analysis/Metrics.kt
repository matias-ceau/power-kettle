package org.powerkettle.analysis

import kotlin.math.sqrt

/**
 * Port of `powerkettle/metrics.py`: rep-derived power statistics, set metrics and session
 * metrics. Every power metric derives from rep power, so rest never dilutes it; only
 * `densityW` and `workRestRatio` (session) involve rest. Maps keep Python's insertion order.
 */

val BEST_EFFORT_NS = listOf(1, 3, 5, 10, 20, 50)
val POWER_KINDS = listOf("snatch", "swing")

data class PowerStats(
    val n: Int,
    val avg: Double?,
    val best: Double?,
    val top3: Double?,
    val dropoff: Double?,
    val cv: Double?,
)

data class SetMetrics(
    val byKind: Map<String, PowerStats>,
    val repsByKindHand: Map<String, Int>, // e.g. "snatch:L"
    val qualifying: Int,
    val paceRpm: Double?,
    val workJ: Double,
)

data class SessionMetrics(
    val repsByKindHand: Map<String, Int>,
    val workJ: Double,
    val byKind: Map<String, PowerStats>,
    val bestEfforts: Map<String, Map<Int, Double>>,
    val densityW: Double?,
    val activeS: Double,
    val restS: Double,
    val workRestRatio: Double?,
    val qualifying: Int = 0,
)

/** Statistics of a sequence of rep powers in time order. */
fun powerStats(powers: List<Double>): PowerStats {
    val n = powers.size
    if (n == 0) return PowerStats(0, null, null, null, null, null)
    var sum = 0.0
    var best = Double.NEGATIVE_INFINITY
    for (x in powers) {
        sum += x
        if (x.isNaN() || best.isNaN()) best = Double.NaN else if (x > best) best = x
    }
    val avg = sum / n
    val sortedDesc = powers.sortedDescending()
    var t = 0.0
    val k3 = minOf(3, n)
    for (i in 0 until k3) t += sortedDesc[i]
    val top3 = t / k3
    var tail = 0.0
    for (i in n - k3 until n) tail += powers[i]
    val dropoff = if (best > 0) (best - tail / k3) / best else null
    val cv = if (n >= 2 && avg > 0) {
        var ss = 0.0
        for (x in powers) ss += (x - avg) * (x - avg)
        sqrt(ss / n) / avg
    } else {
        null
    }
    return PowerStats(n, avg, best, top3, dropoff, cv)
}

/** {n: max rolling mean of n consecutive reps}; windows longer than the sequence omitted. */
fun bestEfforts(powers: List<Double>, ns: List<Int> = BEST_EFFORT_NS): Map<Int, Double> {
    val len = powers.size
    val c = DoubleArray(len + 1)
    for (i in 0 until len) c[i + 1] = c[i] + powers[i]
    val out = LinkedHashMap<Int, Double>()
    for (n in ns) {
        if (n in 1..len) {
            var m = Double.NEGATIVE_INFINITY
            for (i in n..len) {
                val d = c[i] - c[i - n]
                if (d.isNaN() || m.isNaN()) m = Double.NaN else if (d > m) m = d
            }
            out[n] = m / n
        }
    }
    return out
}

private fun counts(reps: List<Rep>): Map<String, Int> {
    val out = LinkedHashMap<String, Int>()
    for (r in reps) {
        val key = "${r.kind}:${r.hand}"
        out[key] = (out[key] ?: 0) + 1
    }
    return out
}

private val UNMEASURED = listOf("gap", "implausible") // flags whose reps' power / work are not trusted

private fun unmeasured(r: Rep) = UNMEASURED.any { it in r.flags }

private fun usable(r: Rep) = !unmeasured(r) && r.powerW.isFinite()

private fun powersByKind(reps: List<Rep>): Map<String, List<Double>> {
    val out = LinkedHashMap<String, MutableList<Double>>()
    for (r in reps) {
        if (r.kind in POWER_KINDS && usable(r)) out.getOrPut(r.kind) { mutableListOf() }.add(r.powerW)
    }
    return out
}

private fun work(reps: List<Rep>): Double {
    var s = 0.0
    for (r in reps) if (!unmeasured(r) && r.workConJ.isFinite()) s += r.workConJ
    return s
}

private fun qualifying(reps: List<Rep>, powerFloorW: Double?): Int {
    val ok = reps.filter { it.kind in POWER_KINDS && "gap" !in it.flags }
    if (powerFloorW == null) return ok.size
    return ok.count { it.powerW.isFinite() && it.powerW >= powerFloorW }
}

/** Metrics of one set (spec §7.2). */
fun setMetrics(s: SetResult, powerFloorW: Double? = null): SetMetrics {
    val byKind = LinkedHashMap<String, PowerStats>()
    for ((k, v) in powersByKind(s.reps)) byKind[k] = powerStats(v)
    val duration = s.tEnd - s.tStart
    val pace = if (s.reps.isNotEmpty() && duration > 0) s.reps.size / (duration / 60.0) else null
    return SetMetrics(byKind, counts(s.reps), qualifying(s.reps, powerFloorW), pace, work(s.reps))
}

/** Metrics of a session of [sets] lasting [durationS] (spec §7.3). */
fun sessionMetrics(sets: List<SetResult>, durationS: Double, powerFloorW: Double? = null): SessionMetrics {
    val reps = sets.flatMap { it.reps }
    val powers = powersByKind(reps)
    val work = work(reps)
    var active = 0.0
    for (s in sets) active += s.tEnd - s.tStart
    val rest = durationS - active
    val byKind = LinkedHashMap<String, PowerStats>()
    val efforts = LinkedHashMap<String, Map<Int, Double>>()
    for ((k, v) in powers) {
        byKind[k] = powerStats(v)
        efforts[k] = bestEfforts(v)
    }
    return SessionMetrics(
        repsByKindHand = counts(reps),
        workJ = work,
        byKind = byKind,
        bestEfforts = efforts,
        densityW = if (durationS > 0) work / durationS else null,
        activeS = active,
        restS = rest,
        workRestRatio = if (rest > 0) active / rest else null,
        qualifying = qualifying(reps, powerFloorW),
    )
}
