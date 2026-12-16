package org.powerkettle.analysis

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Raw `.pkraw` log reader/writer and assembly of a log into a Recording.
// Port of powerkettle/rawlog.py.

val MAGIC: ByteArray = "PKRAW1\n".toByteArray(Charsets.US_ASCII)
const val REC_IMU = 1
const val REC_STATUS = 2
const val REC_MARKER = 3
const val REC_EVENT = 4

private const val META_LEN_BYTES = 4 // u32
private const val REC_HEADER_BYTES = 11 // type u8, phone_ms f64, payload len u16
private const val MAX_PAYLOAD = 0xFFFF

const val DEFAULT_ACC_RANGE_G = 16
const val DEFAULT_GYRO_RANGE_DPS = 2000
const val DEFAULT_ODR_HZ = 400
const val MIN_RATE_SPAN_S = 5.0

// Status sample_index is the sensor's next sample, ahead of what the phone has received by up to
// the firmware ring buffer (4 s at 400 Hz).
const val RING_TOLERANCE_SAMPLES = 1600

class RawRecord(val type: Int, val phoneMs: Double, val payload: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is RawRecord && type == other.type && phoneMs == other.phoneMs &&
            payload.contentEquals(other.payload)

    override fun hashCode(): Int = (type * 31 + phoneMs.hashCode()) * 31 + payload.contentHashCode()

    override fun toString(): String = "RawRecord(type=$type, phoneMs=$phoneMs, payload=${payload.size} bytes)"
}

/** [truncatedTailBytes] is the number of bytes after the last complete record (0 unless read with allowTruncatedTail). */
class RawLog(val meta: JsonObject, val records: List<RawRecord>, val truncatedTailBytes: Int = 0) {
    override fun equals(other: Any?): Boolean =
        other is RawLog && meta == other.meta && records == other.records &&
            truncatedTailBytes == other.truncatedTailBytes

    override fun hashCode(): Int = (meta.hashCode() * 31 + records.hashCode()) * 31 + truncatedTailBytes
}

class Run(
    val sampleIndex: LongArray,
    /** Row-major n x 6 raw int16. */
    val raw: ShortArray,
    /** (last index before gap, first index after). */
    val gaps: List<Pair<Long, Long>>,
    val statuses: List<Status>,
    /** Estimated true sample rate (nominal ODR when [rateEstimated] is false). */
    val rateHz: Double,
    val accRangeG: Int,
    val gyroRangeDps: Int,
    /** True only when [rateHz] was fitted from statuses. */
    val rateEstimated: Boolean = false,
    /** (phone_ms, first_index) per packet, for mapping phone-time markers to indices. */
    val packetTimes: Array<DoubleArray> = emptyArray(),
) {
    val n: Int get() = sampleIndex.size
}

class Recording(
    val runs: List<Run>,
    val markers: List<Pair<Double, String>>,
    val events: List<Pair<Double, JsonObject>>,
    val meta: JsonObject,
)

private fun utf8(b: ByteArray): String = try {
    Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(b)).toString()
} catch (e: CharacterCodingException) {
    throw IllegalArgumentException("invalid UTF-8 in .pkraw: ${e.message}")
}

fun readRawLog(bytes: ByteArray, allowTruncatedTail: Boolean = false): RawLog {
    require(bytes.size >= MAGIC.size && (MAGIC.indices).all { bytes[it] == MAGIC[it] }) {
        "bad magic: not a .pkraw file"
    }
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    var pos = MAGIC.size
    require(bytes.size >= pos + META_LEN_BYTES) { "truncated .pkraw: missing meta length" }
    val metaLen = buf.getInt(pos).toLong() and 0xFFFFFFFFL
    pos += META_LEN_BYTES
    require(bytes.size.toLong() >= pos + metaLen) { "truncated .pkraw: meta cut short" }
    val meta = try {
        Json.parseToJsonElement(utf8(bytes.copyOfRange(pos, pos + metaLen.toInt()))) as? JsonObject
            ?: throw IllegalArgumentException("meta is not a JSON object")
    } catch (e: IllegalArgumentException) {
        throw IllegalArgumentException("invalid .pkraw meta: ${e.message}")
    }
    pos += metaLen.toInt()

    val records = ArrayList<RawRecord>()
    var tail = 0
    while (pos < bytes.size) {
        if (bytes.size < pos + REC_HEADER_BYTES) {
            if (!allowTruncatedTail) throw IllegalArgumentException("truncated .pkraw: record header cut short")
            tail = bytes.size - pos
            break
        }
        val rtype = bytes[pos].toInt() and 0xFF
        val phoneMs = buf.getDouble(pos + 1)
        val n = buf.getShort(pos + 9).toInt() and 0xFFFF
        if (bytes.size < pos + REC_HEADER_BYTES + n) {
            if (!allowTruncatedTail) throw IllegalArgumentException("truncated .pkraw: record payload cut short")
            tail = bytes.size - pos
            break
        }
        records.add(RawRecord(rtype, phoneMs, bytes.copyOfRange(pos + REC_HEADER_BYTES, pos + REC_HEADER_BYTES + n)))
        pos += REC_HEADER_BYTES + n
    }
    return RawLog(meta, records, tail)
}

/** Python `json.dumps(x, separators=(",", ":"))` (ensure_ascii on, insertion order). */
private fun dumpJson(e: JsonElement, out: StringBuilder) {
    when (e) {
        is JsonNull -> out.append("null")
        is JsonPrimitive -> if (e.isString) dumpString(e.content, out) else out.append(e.content)
        is JsonArray -> {
            out.append('[')
            e.forEachIndexed { i, x -> if (i > 0) out.append(','); dumpJson(x, out) }
            out.append(']')
        }
        is JsonObject -> {
            out.append('{')
            var first = true
            for ((k, v) in e) {
                if (!first) out.append(',')
                first = false
                dumpString(k, out)
                out.append(':')
                dumpJson(v, out)
            }
            out.append('}')
        }
    }
}

private fun dumpString(s: String, out: StringBuilder) {
    out.append('"')
    for (c in s) {
        when {
            c == '"' -> out.append("\\\"")
            c == '\\' -> out.append("\\\\")
            c == '\n' -> out.append("\\n")
            c == '\r' -> out.append("\\r")
            c == '\t' -> out.append("\\t")
            c == '\b' -> out.append("\\b")
            c == '\u000c' -> out.append("\\f")
            c in ' '..'~' -> out.append(c)
            else -> out.append("\\u").append(c.code.toString(16).padStart(4, '0'))
        }
    }
    out.append('"')
}

/**
 * The start of a `.pkraw` file: MAGIC, the meta length (u32) and the meta JSON. A recording
 * appends to its file as data arrives (spec §6.2): write this once, then [encodeRawRecord] per
 * record; header and records concatenated are [writeRawLog]'s bytes.
 */
fun encodeRawLogHeader(meta: JsonObject): ByteArray {
    val metaBytes = StringBuilder().also { dumpJson(meta, it) }.toString().toByteArray(Charsets.UTF_8)
    val out = ByteArray(MAGIC.size + META_LEN_BYTES + metaBytes.size)
    MAGIC.copyInto(out, 0)
    ByteBuffer.wrap(out, MAGIC.size, META_LEN_BYTES).order(ByteOrder.LITTLE_ENDIAN).putInt(metaBytes.size)
    metaBytes.copyInto(out, MAGIC.size + META_LEN_BYTES)
    return out
}

/** One record as appended to a `.pkraw` file: type (u8), phone_ms (f64), payload length (u16), payload. */
fun encodeRawRecord(r: RawRecord): ByteArray {
    require(r.payload.size <= MAX_PAYLOAD) { "record payload too long: ${r.payload.size} bytes" }
    require(r.type in 0..255) { "record type out of range: ${r.type}" }
    val out = ByteArray(REC_HEADER_BYTES + r.payload.size)
    ByteBuffer.wrap(out, 0, REC_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        .put(r.type.toByte()).putDouble(r.phoneMs).putShort(r.payload.size.toShort())
    r.payload.copyInto(out, REC_HEADER_BYTES)
    return out
}

/** A whole `.pkraw` file: [encodeRawLogHeader], then [encodeRawRecord] per record. */
fun writeRawLog(meta: JsonObject, records: List<RawRecord>): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(encodeRawLogHeader(meta))
    for (r in records) out.write(encodeRawRecord(r))
    return out.toByteArray()
}

/** Least-squares slope of sample_index vs time_us/1e6, or null if the statuses span too little. */
private fun fitRate(statuses: List<Status>): Double? {
    if (statuses.size < 2) return null
    val t = DoubleArray(statuses.size) { statuses[it].timeUs.toDouble() / 1e6 }
    val y = DoubleArray(statuses.size) { statuses[it].sampleIndex.toDouble() }
    if (t.max() - t.min() < MIN_RATE_SPAN_S) return null
    val tm = t.average()
    val ym = y.average()
    var sxy = 0.0
    var sxx = 0.0
    for (i in t.indices) {
        val dt = t[i] - tm
        sxy += dt * (y[i] - ym)
        sxx += dt * dt
    }
    return sxy / sxx
}

/** Samples per second fitted from statuses; [nominalHz] when they cannot support a fit. */
fun estimateRate(statuses: List<Status>, nominalHz: Double): Double = fitRate(statuses) ?: nominalHz

private class RunBuilder(val accRangeG: Int, val gyroRangeDps: Int, val nominalHz: Double) {
    val packets = ArrayList<ImuPacket>()
    val packetMs = ArrayList<Double>()
    val gaps = ArrayList<Pair<Long, Long>>()
    var statuses = ArrayList<Status>()
    var nextIndex = 0L

    fun add(p: ImuPacket, phoneMs: Double) {
        if (packets.isNotEmpty() && p.firstIndex != nextIndex) gaps.add(Pair(nextIndex - 1, p.firstIndex))
        packets.add(p)
        packetMs.add(phoneMs)
        nextIndex = p.firstIndex + p.n
    }

    /**
     * Arrival-time screen for a status seen during this run: streaming flag set and a
     * sample_index that does not go backwards since the previous candidate. The range check
     * happens in [build], against the run's final extent.
     */
    fun isCandidate(st: Status): Boolean {
        if (st.flags and 1 == 0) return false
        return statuses.isEmpty() || st.sampleIndex >= statuses.last().sampleIndex
    }

    fun build(): Run {
        val lo = packets[0].firstIndex
        val hi = nextIndex + RING_TOLERANCE_SAMPLES
        val kept = statuses.filter { it.sampleIndex in lo..hi }
        val total = packets.sumOf { it.n }
        val raw = ShortArray(total * 6)
        val sampleIndex = LongArray(total)
        var at = 0
        for (p in packets) {
            p.samples.copyInto(raw, at * 6)
            for (i in 0 until p.n) sampleIndex[at + i] = p.firstIndex + i
            at += p.n
        }
        val fitted = fitRate(kept)
        val packetTimes = Array(packets.size) { doubleArrayOf(packetMs[it], packets[it].firstIndex.toDouble()) }
        return Run(
            sampleIndex, raw, gaps, kept, fitted ?: nominalHz, accRangeG, gyroRangeDps,
            rateEstimated = fitted != null, packetTimes = packetTimes,
        )
    }
}

/**
 * Assembles records into runs (split where first_index goes backwards), markers and events.
 * Gaps are detected from first_index continuity, so the u16 `seq` (which wraps) is not needed.
 */
fun toRecording(log: RawLog): Recording {
    val builders = ArrayList<RunBuilder>()
    val markers = ArrayList<Pair<Double, String>>()
    val events = ArrayList<Pair<Double, JsonObject>>()
    var latest: Status? = null
    var current: RunBuilder? = null
    var prevFirst = -1L

    for (rec in log.records) {
        when (rec.type) {
            REC_IMU -> {
                val p = decodeImuPacket(rec.payload)
                var cur = current
                if (cur == null || p.firstIndex < prevFirst) {
                    val l = latest
                    cur = RunBuilder(
                        l?.accRangeG ?: DEFAULT_ACC_RANGE_G,
                        l?.gyroRangeDps ?: DEFAULT_GYRO_RANGE_DPS,
                        (l?.odrHz ?: DEFAULT_ODR_HZ).toDouble(),
                    )
                    builders.add(cur)
                    current = cur
                }
                cur.add(p, rec.phoneMs)
                prevFirst = p.firstIndex
            }
            REC_STATUS -> {
                val st = decodeStatus(rec.payload)
                latest = st
                val cur = current
                if (cur != null && cur.isCandidate(st)) cur.statuses.add(st)
            }
            REC_MARKER -> markers.add(Pair(rec.phoneMs, utf8(rec.payload)))
            REC_EVENT -> {
                val e = Json.parseToJsonElement(utf8(rec.payload)) as? JsonObject
                    ?: throw IllegalArgumentException("event payload is not a JSON object")
                events.add(Pair(rec.phoneMs, e))
            }
            // unknown record types are ignored (forward compatibility)
        }
    }
    return Recording(builders.map { it.build() }, markers, events, log.meta)
}
