package org.powerkettle.cli

import java.io.File
import java.io.IOException
import java.io.PrintStream
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import org.powerkettle.analysis.BellProfile
import org.powerkettle.analysis.RawLog
import org.powerkettle.analysis.Recording
import org.powerkettle.analysis.Run
import org.powerkettle.analysis.SessionAnalysis
import org.powerkettle.analysis.analyseSession
import org.powerkettle.analysis.mapMarkers
import org.powerkettle.analysis.pyFixed
import org.powerkettle.analysis.pyG
import org.powerkettle.analysis.readRawLog
import org.powerkettle.analysis.toRecording

// Desktop command line on the Kotlin analysis (port of powerkettle/__main__.py):
//
//     powerkettle info FILE.pkraw
//     powerkettle analyse FILE.pkraw [--bell bell.json] [--json OUT.json]
//
// `info` prints the same text as `python -m powerkettle info`. `analyse` analyses every run of the
// recording (`analyseSession`: a Bluetooth reconnect starts a new run, later runs carry the previous
// run's calibration) and prints one line per set and a rep table, sets numbered across the runs.
// Each set line shows the nearest marker at or before the set's start, so a set with no new marker
// since the previous one repeats it. A file whose last record was cut short (the app crashed while
// writing it) is read up to that record, with a warning line. Exit codes: 0 ok, 1 error or nothing analysed, 2 usage.

private const val USAGE = """usage: powerkettle info FILE.pkraw
       powerkettle analyse FILE.pkraw [--bell bell.json] [--json OUT.json]"""

private class UsageError(message: String) : Exception(message)

fun main(args: Array<String>) {
    // UTF-8 whatever the platform's default: the report has "°/s" and "m/s²"
    val out = PrintStream(System.out, true, "UTF-8")
    val err = PrintStream(System.err, true, "UTF-8")
    exitProcess(run(args.toList(), out, err))
}

fun run(args: List<String>, out: PrintStream, err: PrintStream): Int {
    try {
        when (args.firstOrNull()) {
            "info" -> {
                if (args.size != 2) throw UsageError("info takes one file")
                out.println(info(args[1]))
                return 0
            }
            "analyse" -> {
                var file: String? = null
                var bell: String? = null
                var json: String? = null
                var i = 1
                while (i < args.size) {
                    when (val a = args[i]) {
                        "--bell", "--json" -> {
                            if (i + 1 >= args.size) throw UsageError("$a needs a value")
                            if (a == "--bell") bell = args[i + 1] else json = args[i + 1]
                            i++
                        }
                        else -> {
                            if (a.startsWith("--") || file != null) throw UsageError("unexpected argument: $a")
                            file = a
                        }
                    }
                    i++
                }
                return analyse(file ?: throw UsageError("analyse takes a file"), bell, json, out)
            }
            null -> throw UsageError("a command is required")
            else -> throw UsageError("unknown command: ${args[0]}")
        }
    } catch (e: UsageError) {
        err.println("powerkettle: error: ${e.message}")
        err.println(USAGE)
        return 2
    } catch (e: IOException) {
        err.println("error: ${e.message}")
        return 1
    } catch (e: IllegalArgumentException) { // bad file, bad bell profile, malformed JSON
        err.println("error: ${e.message}")
        return 1
    }
}

/** [pyFixed], "-" for null / NaN / infinite (Python's `_f`). */
private fun f(x: Double?, digits: Int): String = if (x == null || !x.isFinite()) "-" else pyFixed(x, digits)

/**
 * (accelerometer noise in mg, gyro noise in deg/s, |acc| in g) over the quietest 1 s window of
 * [run]; noise is the largest per-axis standard deviation in that window. Null when the run is
 * shorter than 1 s. Same arithmetic order as numpy's (sequential sums over a non-last axis).
 */
internal fun stillNoise(run: Run): Triple<Double, Double, Double>? {
    val w = maxOf(1, Math.rint(run.rateHz).toInt())
    val k = run.n / w
    if (k == 0) return null
    val accLsbMg = run.accRangeG * 1000.0 / 32768.0
    val gyroLsbDps = run.gyroRangeDps / 32768.0
    val accMg = DoubleArray(k)
    val gyroDps = DoubleArray(k)
    val sd = DoubleArray(6)
    val x = DoubleArray(w)
    for (j in 0 until k) {
        for (a in 0 until 6) {
            var sum = 0.0
            for (i in 0 until w) {
                x[i] = run.raw[(j * w + i) * 6 + a].toDouble()
                sum += x[i]
            }
            val mean = sum / w
            var ss = 0.0
            for (i in 0 until w) {
                val d = x[i] - mean
                ss += d * d
            }
            sd[a] = Math.sqrt(ss / w)
        }
        accMg[j] = maxOf(sd[0], sd[1], sd[2]) * accLsbMg
        gyroDps[j] = maxOf(sd[3], sd[4], sd[5]) * gyroLsbDps
    }
    var best = 0
    for (j in 1 until k) if (accMg[j] + 10.0 * gyroDps[j] < accMg[best] + 10.0 * gyroDps[best]) best = j
    val mean = DoubleArray(3)
    for (a in 0 until 3) {
        var sum = 0.0
        for (i in 0 until w) sum += run.raw[(best * w + i) * 6 + a].toDouble()
        mean[a] = sum / w
    }
    val g = Math.sqrt(mean[0] * mean[0] + mean[1] * mean[1] + mean[2] * mean[2]) * accLsbMg / 1000.0
    return Triple(accMg[best], gyroDps[best], g)
}

internal fun info(path: String): String {
    val log = readLog(path)
    val rec = toRecording(log)
    val times = log.records.map { it.phoneMs }
    val durationS = if (times.isEmpty()) 0.0 else (times.max() - times.min()) / 1000.0 // wall-clock span of the log
    val lines = ArrayList<String>()
    lines += "file: $path"
    truncationWarning(log)?.let { lines += it }
    lines += "duration: ${pyFixed(durationS, 3)} s"
    lines += "runs: ${rec.runs.size}"
    lines += "samples: ${rec.runs.sumOf { it.n }}"
    for ((i, r) in rec.runs.withIndex()) {
        val dropped = r.gaps.sumOf { it.second - it.first - 1 }
        val rateNote = if (r.rateEstimated) "" else " (nominal: no status data)"
        lines += "  run $i: ${r.n} samples, rate ${pyFixed(r.rateHz, 2)} Hz$rateNote, " +
            "${r.accRangeG} g / ${r.gyroRangeDps} dps, gaps ${r.gaps.size} ($dropped samples dropped)"
        stillNoise(r)?.let { (acc, gyro, g) ->
            lines += "    quietest 1 s: acc noise ${pyFixed(acc, 1)} mg, gyro noise ${pyFixed(gyro, 2)} °/s, |acc| ${pyFixed(g, 3)} g"
        }
    }
    val totalGaps = rec.runs.sumOf { it.gaps.size }
    val totalDropped = rec.runs.sumOf { r -> r.gaps.sumOf { it.second - it.first - 1 } }
    lines += "gaps: $totalGaps ($totalDropped samples dropped)"
    lines += "markers: ${rec.markers.size}"
    for ((ms, text) in rec.markers) lines += "  ${pyFixed(ms, 1)} ms  $text"
    val timeline = timeline(rec)
    if (timeline.isNotEmpty()) {
        lines += "timeline (seconds from the first record):"
        val first = times.min()
        for ((ms, text) in timeline) lines += "  ${pyFixed((ms - first) / 1000.0, 1).padStart(8)}  $text"
    }
    return lines.joinToString("\n")
}

/**
 * Everything with a phone time, in order: page events, run starts, gaps and markers. A gap is
 * placed at the arrival of the first packet after it.
 */
private fun timeline(rec: Recording): List<Pair<Double, String>> {
    val items = ArrayList<Pair<Double, String>>()
    for ((ms, ev) in rec.events) {
        val e = ev["e"]
        items += ms to (if (e is JsonPrimitive) e.content else (e ?: ev).toString())
    }
    for ((ms, text) in rec.markers) items += ms to "marker: $text"
    for ((i, r) in rec.runs.withIndex()) {
        items += r.packetTimes[0][0] to "run $i begins"
        for ((a, b) in r.gaps) {
            val after = r.packetTimes.firstOrNull { it[1].toLong() == b } ?: continue
            items += after[0] to "gap in run $i: ${b - a - 1} samples missing"
        }
    }
    return items.sortedBy { it.first } // stable
}

private fun readFile(path: String): ByteArray = File(path).readBytes()

/**
 * The log at [path], read as the app's recordings may end: a crash or a full disk can cut the
 * last record short, and what came before it is kept ([truncationWarning] says so).
 */
private fun readLog(path: String): RawLog = readRawLog(readFile(path), allowTruncatedTail = true)

/**
 * (the recording at [path], [truncationWarning] of its log). The log's records are not kept: a
 * 30-minute file's are ~10 MB, and the analysis needs the heap.
 */
private fun readRecording(path: String): Pair<Recording, String?> {
    val log = readLog(path)
    return toRecording(log) to truncationWarning(log)
}

/** The warning line for a log whose last record was cut short, null if it is complete. */
internal fun truncationWarning(log: RawLog): String? =
    if (log.truncatedTailBytes == 0) null
    else "warning: last record cut short (${log.truncatedTailBytes} bytes ignored)"

private fun readBell(path: String): BellProfile {
    val obj = Json.parseToJsonElement(File(path).readText(Charsets.UTF_8)) as? JsonObject
        ?: throw IllegalArgumentException("bell profile: not a JSON object")
    return BellProfile.fromMap(obj.mapValues { (k, v) ->
        (v as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull
            ?: throw IllegalArgumentException("bell profile: $k must be a number")
    })
}

/** The nearest marker at or before [sampleIndex]: the later of equal indices loses, as Python's `max`. */
private fun markerBefore(markers: List<Pair<Long, String>>, sampleIndex: Long): String? =
    markers.filter { it.first <= sampleIndex }.maxByOrNull { it.first }?.second

private fun analyse(path: String, bellPath: String?, jsonPath: String?, out: PrintStream): Int {
    val (rec, truncated) = readRecording(path)
    val bell = if (bellPath != null) readBell(bellPath) else BellProfile()
    val result = analyseSession(rec, bell)
    out.println("file: $path")
    truncated?.let { out.println(it) }
    out.println("bell: ${pyG(bell.massKg)} kg")
    out.println(report(rec, result).joinToString("\n"))
    if (jsonPath != null) {
        File(jsonPath).writeText(result.summary().toString(), Charsets.UTF_8)
        out.println("saved: $jsonPath")
    }
    return if (result.runs.any { it.result != null }) 0 else 1
}

/** Python's `_report` for a session: a header per run, then its sets (numbered across the runs) and reps. */
private fun report(rec: Recording, a: SessionAnalysis): List<String> {
    val lines = ArrayList<String>()
    var repIndex = 0
    for (ra in a.runs) {
        val res = ra.result
        if (res == null) {
            lines += "run ${ra.index}: not analysed: ${ra.error}"
            continue
        }
        val run = rec.runs[ra.index]
        val markers = mapMarkers(run, rec.markers)
        val first = run.sampleIndex[0]
        lines += "run ${ra.index}: ${pyFixed(res.durationS, 1)} s at ${pyFixed(run.rateHz, 2)} Hz, " +
            "${res.sets.sumOf { it.reps.size }} reps in ${res.sets.size} sets, |g| ${pyFixed(res.calib.gMeasured, 3)} m/s²"
        res.warnings.mapTo(lines) { "  warning: $it" }
        for (ss in a.sets.filter { it.run == ra.index }) {
            val s = ss.set
            val sm = ss.metrics
            val counts = sm.repsByKindHand.toSortedMap().entries.joinToString(", ") { "${it.key} ${it.value}" }
            val power = sm.byKind.toSortedMap().entries.joinToString("; ") { (kind, st) ->
                "$kind avg ${f(st.avg, 0)} W best ${f(st.best, 0)} W drop-off ${f(st.dropoff?.let { 100 * it }, 1)} %"
            }
            val marker = markerBefore(markers, first + s.iStart)
            lines += "set ${ss.number}: ${pyFixed(s.tStart, 1)}-${pyFixed(s.tEnd, 1)} s, rest before " +
                "${pyFixed(s.restBeforeS, 1)} s, ${s.reps.size} reps ($counts)" +
                (if (power.isNotEmpty()) ", $power" else "") +
                ", pace ${f(sm.paceRpm, 1)} /min, work ${pyFixed(sm.workJ / 1000, 2)} kJ" +
                (if (marker != null) ", marker \"$marker\"" else "")
            lines += "  ${"#".padStart(3)} ${"time_s".padStart(7)} ${"kind".padEnd(6)} ${"hand".padEnd(4)} " +
                "${"power_W".padStart(7)} ${"peak_W".padStart(7)} ${"peak_v".padStart(6)} ${"apex_m".padStart(6)} flags"
            for (r in s.reps) {
                lines += "  ${repIndex.toString().padStart(3)} ${pyFixed(res.t[r.iLow], 2).padStart(7)} " +
                    "${r.kind.padEnd(6)} ${r.hand.padEnd(4)} ${f(r.powerW, 0).padStart(7)} " +
                    "${f(r.peakPowerW, 0).padStart(7)} ${f(r.peakVelocityMs, 2).padStart(6)} " +
                    "${f(r.apexM, 2).padStart(6)} ${r.flags.sorted().joinToString(",").ifEmpty { "-" }}"
                repIndex++
            }
        }
    }
    val m = a.metrics
    for ((kind, st) in m.byKind.toSortedMap()) {
        lines += "session $kind: ${st.n} reps, avg ${f(st.avg, 0)} W, best ${f(st.best, 0)} W, top-3 ${f(st.top3, 0)} W"
    }
    lines += "session: work ${pyFixed(m.workJ / 1000, 2)} kJ, density ${f(m.densityW, 0)} W, " +
        "active ${pyFixed(m.activeS, 0)} s, rest ${pyFixed(m.restS, 0)} s"
    return lines
}
