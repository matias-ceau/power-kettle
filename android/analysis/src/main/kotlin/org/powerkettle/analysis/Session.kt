package org.powerkettle.analysis

import kotlinx.serialization.json.JsonObject

/*
 * One result for a session of several runs (spec 5.1 / 7.5). A box restart starts a new run
 * (its sample indices restart at 0); the runs are analysed in order, each carrying the previous
 * analysed run's calibration as `priorCalib` (as the Python CLI's `analyse` does), and their sets
 * are numbered across the session (from 1) for the session metrics (best efforts, density).
 * Empty runs are skipped; a run that cannot be calibrated and has no prior is reported with its
 * error and the later runs are still analysed.
 *
 * Numbering and clocks: set numbers count from 1 across the session here ([SessionSet.number],
 * the summary's `sets[].number` and `reps[].set`), where [SessionResult.summary] numbers a run's
 * sets from 0 (`reps[].set` is the set's position in that run) and the live events
 * ([SetStart], [RepEvent], [SetEnd]) number from 0 per run too. Times `t_*` (`t_start`, `t_end`,
 * `t_low`) are seconds from the first sample of their own run; the summary's `runs[].start_phone_ms`
 * (phone clock, ms, of the run's first packet; null if unknown) places each run on the session clock.
 */

/**
 * The analysis of the run at [index] of the recording: [result], or [error] (the CalibrationError
 * message). [startMs]: phone time (ms) of the run's first packet, null if the run has no packet
 * times.
 */
class RunAnalysis(val index: Int, val result: SessionResult?, val error: String?, val startMs: Double? = null)

/**
 * A set of the session: [number] counts from 1 across the runs (the set's own times and sample
 * indices are those of its run); [run] is the recording's run index.
 */
class SessionSet(val number: Int, val run: Int, val set: SetResult, val metrics: SetMetrics)

class SessionAnalysis(
    val runs: List<RunAnalysis>,
    val sets: List<SessionSet>,
    val metrics: SessionMetrics,
    val durationS: Double,
    val warnings: List<String>,
    val algorithmVersion: String,
) {
    /**
     * JSON summary: session metrics, sets (numbered from 1 across the runs) and reps (`set` is that
     * number), and one entry per run with its start on the phone clock (`start_phone_ms`). `t_*`
     * are seconds from the first sample of the set's or rep's run.
     */
    fun summary(): JsonObject = sessionSummaryOf(this)
}

/** Phone time (ms) of a run's first packet, null for a run without packet times. */
private fun runStartMs(run: Run): Double? = run.packetTimes.firstOrNull()?.get(0)

/**
 * The labels that apply to run [k] of [runs]: one without a phoneMs applies to every run; one with
 * a phoneMs only to the run whose time span holds it (from its first packet to the next run's, the
 * last run open-ended; before the first run's start: the first run).
 */
private fun runLabels(runs: List<Run>, k: Int, labels: Map<Long, RepLabel>): Map<Long, RepLabel> {
    if (labels.values.none { it.phoneMs != null }) return labels
    val starts = runs.map { runStartMs(it) }
    val mine = starts[k] ?: return labels.filterValues { it.phoneMs == null }
    val next = (k + 1 until runs.size).firstNotNullOfOrNull { starts[it] }
    val first = starts.indexOfFirst { it != null } == k
    return labels.filterValues {
        val ms = it.phoneMs
        ms == null || ((first || ms >= mine) && (next == null || ms < next))
    }
}

fun analyseSession(
    recording: Recording, bell: BellProfile = BellProfile(), cfg: AnalysisConfig = AnalysisConfig(),
    labels: Map<Long, RepLabel> = emptyMap(),
): SessionAnalysis {
    val runs = ArrayList<RunAnalysis>()
    val sets = ArrayList<SessionSet>()
    val warnings = ArrayList<String>()
    var duration = 0.0
    var prior: Calibration? = null
    for ((k, run) in recording.runs.withIndex()) {
        if (run.n == 0) continue
        try {
            val res = analyseRun(run, bell, cfg, runLabels(recording.runs, k, labels), prior)
            prior = res.calib
            runs.add(RunAnalysis(k, res, null, runStartMs(run)))
            duration += res.durationS
            for ((j, s) in res.sets.withIndex()) sets.add(SessionSet(sets.size + 1, k, s, res.setMetrics[j]))
            res.warnings.mapTo(warnings) { "run $k: $it" }
        } catch (e: CalibrationError) {
            val msg = e.message ?: ""
            runs.add(RunAnalysis(k, null, msg, runStartMs(run)))
            warnings.add("run $k: not analysed: $msg")
        }
    }
    val metrics = sessionMetrics(sets.map { it.set }, duration, cfg.powerFloorW)
    return SessionAnalysis(runs, sets, metrics, duration, warnings, ALGORITHM_VERSION)
}

internal fun sessionSummaryOf(a: SessionAnalysis): JsonObject {
    val sets = ArrayList<Map<String, Any?>>()
    val reps = ArrayList<Map<String, Any?>>()
    val tByRun = a.runs.associate { it.index to it.result?.t }
    for (s in a.sets) {
        sets.add(linkedMapOf<String, Any?>("number" to s.number, "run" to s.run).also { it.putAll(setFields(s.set, s.metrics)) })
        val t = tByRun.getValue(s.run)!!
        for (r in s.set.reps) {
            val d = repEntry(reps.size, s.number, t[r.iLow], r)
            reps.add(linkedMapOf<String, Any?>("index" to d["index"], "set" to d["set"], "run" to s.run).also {
                d.remove("index"); d.remove("set"); it.putAll(d)
            })
        }
    }
    val runs = a.runs.map {
        val r = it.result
        linkedMapOf(
            "index" to it.index, "start_phone_ms" to it.startMs, "error" to it.error,
            "calibration" to r?.let { x -> calibrationFields(x.calib) },
            "duration_s" to r?.durationS, "warnings" to r?.warnings?.toList(),
        )
    }
    return jsonable(linkedMapOf(
        "algorithm_version" to a.algorithmVersion,
        "duration_s" to a.durationS,
        "warnings" to a.warnings.toList(),
        "metrics" to a.metrics,
        "sets" to sets,
        "runs" to runs,
        "reps" to reps,
    )) as JsonObject
}
