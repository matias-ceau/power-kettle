package org.powerkettle.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import org.powerkettle.analysis.DEFAULT_ODR_HZ
import org.powerkettle.analysis.REC_EVENT
import org.powerkettle.analysis.REC_IMU
import org.powerkettle.analysis.REC_MARKER
import org.powerkettle.analysis.REC_STATUS
import org.powerkettle.analysis.decodeImuPacket
import org.powerkettle.analysis.decodeStatus

/** The `e` values of the event records the app writes, and their fields. */
object Ev {
    const val RUN = "run"
    const val RUN_ID = "run_id"
    const val LOST_BEFORE = "lost_before"
    const val DISCONNECT = "disconnect"
    const val RECONNECT = "reconnect"
    const val STORAGE_ERROR = "storage_error"
    const val RECOVERED = "recovered"
    const val TORN_BYTES = "torn_bytes"
    const val STOP = "stop"
    const val LOST_AT_END = "lost_at_end"
}

/**
 * What a session holds and what it misses, from its records in order. The same code counts the
 * records as they are written and as they are read back, so the numbers on screen are the
 * file's.
 */
class Tally {
    var samples = 0L
        private set

    /** Runs that have samples. */
    var runs = 0
        private set

    /** Jumps of the sample index inside a run, and the samples they skip. */
    var gaps = 0
        private set
    var missing = 0L
        private set

    /** Estimated samples between the runs (the box was restarted, say). */
    var lostBetweenRuns = 0L
        private set

    /** Estimated samples taken before the stop and never received; null when not known. */
    var lostAtEnd: Long? = null
        private set

    /** The session was closed after its process had died: when it really ended is not known. */
    var closedAfterKill = false
        private set
    var ended = false
        private set

    /** The current run on the box (0: none yet) and the next sample index it needs. */
    var runId = 0L
        private set
    var nextIndex = 0L
        private set
    var firstMs = Double.NaN
        private set
    var lastMs = Double.NaN
        private set


    /** Time of the last record before the `stop`. */
    var lastBeforeStopMs = Double.NaN
        private set

    private var runHasSamples = false
    private var runBeganMs = 0.0
    private var statusMs = Double.NaN
    private var statusIndex = 0L
    private var odrHz = DEFAULT_ODR_HZ

    /** Throws IllegalArgumentException, and changes nothing, if the record cannot be one the app wrote. */
    fun add(type: Int, phoneMs: Double, payload: ByteArray) {
        require(phoneMs.isFinite() && phoneMs > 0) { "bad record time $phoneMs" }
        when (type) {
            REC_IMU -> imu(payload)
            REC_STATUS -> status(phoneMs, payload)
            REC_EVENT -> event(phoneMs, payload)
            REC_MARKER -> {}
            else -> throw IllegalArgumentException("unknown record type $type")
        }
        if (firstMs.isNaN()) firstMs = phoneMs
        lastMs = phoneMs
        if (!ended) lastBeforeStopMs = phoneMs
    }

    private fun imu(payload: ByteArray) {
        val p = decodeImuPacket(payload)
        require(p.firstIndex >= nextIndex) { "sample index goes back from $nextIndex to ${p.firstIndex}" }
        if (!runHasSamples) runs++
        runHasSamples = true
        if (p.firstIndex > nextIndex) {
            gaps++
            missing += p.firstIndex - nextIndex
        }
        samples += p.n
        nextIndex = p.firstIndex + p.n
    }

    private fun status(phoneMs: Double, payload: ByteArray) {
        val s = decodeStatus(payload)
        // A status below what is stored is not about this run: the box has just begun another.
        if (s.flags and 1 == 0 || runId == 0L || s.sampleIndex < nextIndex) return
        statusMs = phoneMs
        statusIndex = s.sampleIndex
        if (s.odrHz > 0) odrHz = s.odrHz
    }

    private fun event(phoneMs: Double, payload: ByteArray) {
        val ev = try {
            Json.parseToJsonElement(payload.toString(Charsets.UTF_8)) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        } ?: throw IllegalArgumentException("event is not a JSON object")
        fun long(key: String) = (ev[key] as? JsonPrimitive)?.longOrNull
        when ((ev["e"] as? JsonPrimitive)?.contentOrNull) {
            Ev.RUN -> {
                runId = long(Ev.RUN_ID) ?: throw IllegalArgumentException("run without an id")
                lostBetweenRuns += long(Ev.LOST_BEFORE) ?: 0
                nextIndex = 0
                runHasSamples = false
                runBeganMs = phoneMs
                statusMs = Double.NaN
            }
            Ev.STOP -> {
                ended = true
                lostAtEnd = long(Ev.LOST_AT_END)
                closedAfterKill = (ev[Ev.RECOVERED] as? JsonPrimitive)?.booleanOrNull == true
            }
        }
    }

    /**
     * Estimated index of the sample the box took at phone time [ms], from the last status of
     * this run (or its beginning): about 1 % off over the time since then, the sensor's clock.
     */
    fun indexAt(ms: Double): Long {
        if (runId == 0L) return 0
        val fromMs = if (statusMs.isNaN()) runBeganMs else statusMs
        val fromIndex = if (statusMs.isNaN()) 0L else statusIndex
        return maxOf(0L, fromIndex + ((ms - fromMs) * odrHz / 1000).toLong())
    }

    /** Estimated samples taken up to [ms] in this run that are not stored. */
    fun notReceivedAt(ms: Double): Long = maxOf(0L, indexAt(ms) - nextIndex)
}
