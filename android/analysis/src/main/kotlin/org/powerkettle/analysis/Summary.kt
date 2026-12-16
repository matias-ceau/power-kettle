package org.powerkettle.analysis

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/*
 * The JSON form of a [SessionResult], port of `SessionResult.summary` and `_jsonable` in
 * `pipeline.py`: the same keys, structure and key order as Python's. Plain JSON values only:
 * NaN / +-inf -> null, sets -> sorted lists, map keys -> strings, the metrics data classes ->
 * objects with the Python field names (snake_case) in the Python field order; no arrays (paths
 * are left out).
 */

/** Python's `_jsonable`: the plain JSON value of [x]. */
internal fun jsonable(x: Any?): JsonElement = when (x) {
    null -> JsonNull
    is Map<*, *> -> JsonObject(LinkedHashMap<String, JsonElement>().also { out -> for ((k, v) in x) out[k.toString()] = jsonable(v) })
    is Set<*> -> JsonArray(x.map { it as String }.sorted().map { jsonable(it) })
    is List<*> -> JsonArray(x.map { jsonable(it) })
    is DoubleArray -> JsonArray(x.map { jsonable(it) })
    is Boolean -> JsonPrimitive(x)
    is Int -> JsonPrimitive(x)
    is Long -> JsonPrimitive(x)
    is Double -> if (x.isFinite()) JsonPrimitive(x) else JsonNull
    is String -> JsonPrimitive(x)
    is PowerStats -> jsonable(linkedMapOf(
        "n" to x.n, "avg" to x.avg, "best" to x.best, "top3" to x.top3, "dropoff" to x.dropoff, "cv" to x.cv,
    ))
    is SetMetrics -> jsonable(linkedMapOf(
        "by_kind" to x.byKind, "reps_by_kind_hand" to x.repsByKindHand, "qualifying" to x.qualifying,
        "pace_rpm" to x.paceRpm, "work_j" to x.workJ,
    ))
    is SessionMetrics -> jsonable(linkedMapOf(
        "reps_by_kind_hand" to x.repsByKindHand, "work_j" to x.workJ, "by_kind" to x.byKind,
        "best_efforts" to x.bestEfforts, "density_w" to x.densityW, "active_s" to x.activeS, "rest_s" to x.restS,
        "work_rest_ratio" to x.workRestRatio, "qualifying" to x.qualifying,
    ))
    else -> throw IllegalArgumentException("no JSON form for ${x::class.qualifiedName}")
}

/** A rep's scalar fields (Python's `_REP_FIELDS`, in that order). */
private fun repFields(r: Rep): List<Pair<String, Any?>> = listOf(
    "i_low" to r.iLow, "i_top" to r.iTop, "i_top_end" to r.iTopEnd, "i_end" to r.iEnd, "kind" to r.kind,
    "hand" to r.hand, "confidence" to r.confidence, "power_w" to r.powerW, "peak_power_w" to r.peakPowerW,
    "peak_velocity_ms" to r.peakVelocityMs, "work_con_j" to r.workConJ, "work_ecc_j" to r.workEccJ,
    "apex_m" to r.apexM, "con_duration_s" to r.conDurationS, "cycle_s" to r.cycleS, "flags" to r.flags,
    "features" to r.features,
)

/** The scalar fields of a set and its metrics (the set entries of the summary). */
internal fun setFields(s: SetResult, metrics: SetMetrics?): LinkedHashMap<String, Any?> = linkedMapOf(
    "i_start" to s.iStart, "i_end" to s.iEnd, "t_start" to s.tStart, "t_end" to s.tEnd,
    "rest_before_s" to s.restBeforeS, "n_reps" to s.reps.size, "metrics" to metrics,
)

/** A rep entry of the summary: [index], its [set], the time of its low [tLow] and its scalar fields. */
internal fun repEntry(index: Int, set: Int, tLow: Double, r: Rep): LinkedHashMap<String, Any?> {
    val d = linkedMapOf<String, Any?>("index" to index, "set" to set, "t_low" to tLow)
    d.putAll(repFields(r))
    return d
}

/** The calibration entry of the summary. */
internal fun calibrationFields(c: Calibration): LinkedHashMap<String, Any?> =
    linkedMapOf("g_measured" to c.gMeasured, "gyro_bias" to c.gyroBias, "up_s" to c.upS, "out_s" to c.outS)

/** `SessionResult.summary()`: session metrics, per-set metrics and per-rep scalar fields. */
internal fun summaryOf(res: SessionResult): JsonObject {
    val reps = ArrayList<Map<String, Any?>>()
    val sets = ArrayList<Map<String, Any?>>()
    for ((k, s) in res.sets.withIndex()) {
        sets.add(setFields(s, res.setMetrics.getOrNull(k)))
        for (r in s.reps) reps.add(repEntry(reps.size, k, res.t[r.iLow], r))
    }
    return jsonable(linkedMapOf(
        "algorithm_version" to res.algorithmVersion,
        "duration_s" to res.durationS,
        "warnings" to res.warnings.toList(),
        "calibration" to calibrationFields(res.calib),
        "metrics" to res.metrics,
        "sets" to sets,
        "reps" to reps,
    )) as JsonObject
}
