package org.powerkettle.analysis

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

private val IMU_GOLDEN = hex("3412e80300000201010002000300040005000600fffffefffdfffcfffbfffaff")
private val STATUS_GOLDEN = hex("0101930f90011000d00700fe0700000040e20100ea16b04c02000000")

private fun le(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

private fun makeLog(packets: List<ByteArray>, statuses: List<ByteArray> = emptyList(), markers: List<String> = emptyList()): RawLog {
    val recs = ArrayList<RawRecord>()
    packets.forEachIndexed { i, p -> recs.add(RawRecord(1, i.toDouble(), p)) }
    statuses.forEach { recs.add(RawRecord(2, 0.0, it)) }
    markers.forEach { recs.add(RawRecord(3, 1.0, it.toByteArray())) }
    return RawLog(buildJsonObject { put("app", "test") }, recs.sortedBy { it.phoneMs })
}

private fun pkt(seq: Int, first: Int, n: Int, flags: Int = 0): ByteArray {
    val b = le(8 + 12 * n)
    b.putShort((seq and 0xFFFF).toShort()).putInt(first).put(n.toByte()).put(flags.toByte())
    for (i in 0 until n * 6) b.putShort(i.toShort())
    return b.array()
}

private fun statusBytes(acc: Int = 16, gyro: Int = 2000, odr: Int = 400, sampleIndex: Long = 0, timeUs: Long = 0, flags: Int = 1): ByteArray =
    le(28).put(1).put(flags.toByte()).putShort(4000).putShort(odr.toShort()).put(acc.toByte()).put(0)
        .putShort(gyro.toShort()).putShort(0).putInt(0).putInt(sampleIndex.toInt()).putLong(timeUs).array()

private fun streamRecords(seconds: Int, rate: Int = 402, t0Ms: Double = 0.0, ahead: Int = 0): Pair<MutableList<RawRecord>, Int> {
    val recs = ArrayList<RawRecord>()
    var idx = 0
    for (sec in 0 until seconds) {
        val target = (sec + 1) * rate
        while (idx < target) {
            val n = minOf(19, target - idx)
            recs.add(RawRecord(1, t0Ms + sec * 1000.0, pkt(idx / 19, idx, n)))
            idx += n
        }
        recs.add(RawRecord(2, t0Ms + sec * 1000.0 + 500, statusBytes(sampleIndex = (idx + ahead).toLong(), timeUs = (sec + 1) * 1_000_000L)))
    }
    return Pair(recs, idx)
}

private fun st(sampleIndex: Long, timeUs: Long) = Status(1, 1, 4000, 400, 16, 2000, 0, 0, sampleIndex, timeUs)

private fun assertNear(expected: Double, actual: Double, rel: Double = 1e-6) =
    assertTrue(kotlin.math.abs(expected - actual) <= rel * kotlin.math.abs(expected), "expected $expected, got $actual")

class RawLogTest {
    private val empty = JsonObject(emptyMap())

    @Test
    fun roundtripBytes() {
        val log = makeLog(listOf(pkt(0, 0, 19)), markers = listOf("snatch L"))
        assertEquals(log, readRawLog(writeRawLog(log.meta, log.records)))
    }

    /** Appending (spec 6.2): the header, then each record as it arrives, gives writeRawLog's bytes. */
    @Test
    fun headerThenRecordsIsTheWholeFile() {
        val meta = buildJsonObject { put("app", "test"); put("bell", "32 kg Ø") }
        val records = listOf(
            RawRecord(1, 0.5, pkt(0, 0, 19)), RawRecord(2, 1.0, statusBytes(sampleIndex = 19)),
            RawRecord(3, 2.0, "snatch L".toByteArray()), RawRecord(4, 3.0, "{\"e\":\"x\"}".toByteArray()),
            RawRecord(9, 4.0, ByteArray(0)),
        )
        var appended = encodeRawLogHeader(meta)
        for (r in records) appended += encodeRawRecord(r)
        assertContentEquals(writeRawLog(meta, records), appended)
        assertEquals(RawLog(meta, records), readRawLog(appended))
        assertContentEquals(writeRawLog(meta, emptyList()), encodeRawLogHeader(meta))
        assertFailsWith<IllegalArgumentException> { encodeRawRecord(RawRecord(1, 0.0, ByteArray(0x10000))) }
        assertFailsWith<IllegalArgumentException> { encodeRawRecord(RawRecord(256, 0.0, ByteArray(0))) }
    }

    @Test
    fun writtenLayout() {
        val bytes = writeRawLog(buildJsonObject { put("a", 1) }, listOf(RawRecord(3, 2.0, "hi".toByteArray())))
        val expected = "PKRAW1\n".toByteArray() + le(4).putInt(7).array() + "{\"a\":1}".toByteArray() +
            le(11).put(3).putDouble(2.0).putShort(2).array() + "hi".toByteArray()
        assertContentEquals(expected, bytes)
    }

    @Test
    fun writtenMetaMatchesPythonJsonDumps() {
        val meta = buildJsonObject {
            put("name", "café \"x\" \\ \n\u0001\u007f 😀")
            put("f", 1.5)
            put("ok", true)
        }
        val bytes = writeRawLog(meta, emptyList())
        val text = String(bytes, 11, bytes.size - 11, Charsets.US_ASCII)
        assertEquals(
            "{\"name\":\"caf\\u00e9 \\\"x\\\" \\\\ \\n\\u0001\\u007f \\ud83d\\ude00\",\"f\":1.5,\"ok\":true}",
            text,
        )
        assertEquals(meta, readRawLog(bytes).meta)
    }

    @Test
    fun badMagicRejected() {
        val e = assertFailsWith<IllegalArgumentException> { readRawLog("NOTPKRAW".toByteArray() + ByteArray(20)) }
        assertTrue("magic" in e.message!!)
    }

    @Test
    fun truncatedRejected() {
        val log = makeLog(listOf(pkt(0, 0, 19)))
        val data = writeRawLog(log.meta, log.records)
        for (cut in listOf(3, 9, 20, data.size - 1, data.size - 5)) {
            assertFailsWith<IllegalArgumentException>("cut $cut") { readRawLog(data.copyOf(cut)) }
        }
    }

    @Test
    fun contiguousRun() {
        val rec = toRecording(makeLog((0 until 10).map { pkt(it, it * 19, 19) }))
        assertEquals(1, rec.runs.size)
        assertEquals(190, rec.runs[0].n)
        assertEquals(190 * 6, rec.runs[0].raw.size)
        assertTrue(rec.runs[0].gaps.isEmpty())
        assertEquals((0L until 190L).toList(), rec.runs[0].sampleIndex.toList())
    }

    @Test
    fun gapDetected() {
        val rec = toRecording(makeLog(listOf(pkt(0, 0, 19), pkt(1, 50, 19))))
        assertEquals(listOf(Pair(18L, 50L)), rec.runs[0].gaps)
        assertEquals(listOf(18L, 50L), rec.runs[0].sampleIndex.slice(18..19))
    }

    @Test
    fun seqWrapIsNotAGap() {
        val pk = (0 until 4).map { pkt(65534 + it, it * 19, 19) } // seq 65534, 65535, 0, 1
        assertTrue(toRecording(makeLog(pk)).runs[0].gaps.isEmpty())
    }

    @Test
    fun indexResetStartsNewRun() {
        val rec = toRecording(makeLog(listOf(pkt(0, 0, 19), pkt(1, 19, 19), pkt(0, 0, 19))))
        assertEquals(listOf(38, 19), rec.runs.map { it.n })
    }

    @Test
    fun runsTakeRangesFromLatestStatusBeforeRun() {
        val log = RawLog(empty, listOf(
            RawRecord(2, 0.0, statusBytes(acc = 8, gyro = 1000)), RawRecord(1, 1.0, pkt(0, 0, 19)),
            RawRecord(1, 1.5, pkt(1, 19, 19)), RawRecord(2, 2.0, statusBytes(acc = 4, gyro = 500)),
            RawRecord(1, 3.0, pkt(0, 0, 19)),
        ))
        val rec = toRecording(log)
        assertEquals(listOf(Pair(8, 1000), Pair(4, 500)), rec.runs.map { Pair(it.accRangeG, it.gyroRangeDps) })
        assertEquals(listOf(1, 0), rec.runs.map { it.statuses.size }) // a status arriving mid-run belongs to that run
    }

    @Test
    fun defaultRangesWithoutStatus() {
        val run = toRecording(makeLog(listOf(pkt(0, 0, 19)))).runs[0]
        assertEquals(Pair(16, 2000), Pair(run.accRangeG, run.gyroRangeDps))
        assertEquals(400.0, run.rateHz)
        assertTrue(run.statuses.isEmpty())
        assertFalse(run.rateEstimated)
    }

    @Test
    fun packetTimesMapPhoneTimeToFirstIndex() {
        val log = RawLog(empty, listOf(
            RawRecord(1, 10.5, pkt(0, 0, 19)), RawRecord(3, 11.0, "m".toByteArray()),
            RawRecord(1, 12.25, pkt(1, 19, 19)), RawRecord(1, 20.0, pkt(2, 50, 7)),
            RawRecord(1, 30.0, pkt(0, 0, 19)),
        ))
        val runs = toRecording(log).runs
        assertEquals(listOf(listOf(10.5, 0.0), listOf(12.25, 19.0), listOf(20.0, 50.0)), runs[0].packetTimes.map { it.toList() })
        assertEquals(listOf(listOf(30.0, 0.0)), runs[1].packetTimes.map { it.toList() })
    }

    @Test
    fun runRateEstimatedFromItsStatuses() {
        val run = toRecording(RawLog(empty, streamRecords(10).first)).runs[0]
        assertNear(402.0, run.rateHz)
        assertEquals(10, run.statuses.size)
        assertTrue(run.rateEstimated)
    }

    @Test
    fun shortRunRateNotEstimated() {
        val run = toRecording(RawLog(empty, streamRecords(3).first)).runs[0] // statuses span 2 s < MIN_RATE_SPAN_S
        assertEquals(400.0, run.rateHz)
        assertFalse(run.rateEstimated)
    }

    @Test
    fun statusAheadOfReceivedPacketsStillGivesRate() {
        // real statuses are latched at the FIFO read, so sample_index leads the last packet received
        val run = toRecording(RawLog(empty, streamRecords(10, ahead = 25).first)).runs[0]
        assertNear(402.0, run.rateHz)
        assertEquals(10, run.statuses.size)
    }

    @Test
    fun statusFarBeyondRunExtentRejected() {
        val (recs, last) = streamRecords(10)
        recs.add(RawRecord(2, 30000.0, statusBytes(sampleIndex = last + 5000L, timeUs = 11_000_000)))
        assertEquals(10, toRecording(RawLog(empty, recs)).runs[0].statuses.size)
    }

    @Test
    fun idleTrailingStatusesDoNotAffectRate() {
        val (recs, last) = streamRecords(10)
        // device stopped: status keeps notifying at 1 Hz, streaming flag clear, constant sample_index
        for (i in 0 until 30) recs.add(RawRecord(2, 20000.0 + i * 1000.0, statusBytes(sampleIndex = last.toLong(), timeUs = (11 + i) * 1_000_000L, flags = 0)))
        val run = toRecording(RawLog(empty, recs)).runs[0]
        assertNear(402.0, run.rateHz)
        assertEquals(10, run.statuses.size)
    }

    @Test
    fun backwardsStatusNotAccepted() {
        val (recs, last) = streamRecords(10)
        recs.add(RawRecord(2, 30000.0, statusBytes(sampleIndex = last - 5L, timeUs = 11_000_000)))
        assertEquals(10, toRecording(RawLog(empty, recs)).runs[0].statuses.size)
    }

    @Test
    fun postResetStatusBeforeNewRunDoesNotJoinOldRun() {
        val (recs, _) = streamRecords(10)
        // device restarted: streaming status with sample_index back at 0 arrives before the first new packet
        recs.add(RawRecord(2, 30000.0, statusBytes(sampleIndex = 0, timeUs = 500_000)))
        recs.add(RawRecord(1, 30001.0, pkt(0, 0, 19)))
        val rec = toRecording(RawLog(empty, recs))
        assertEquals(2, rec.runs.size)
        assertEquals(10, rec.runs[0].statuses.size)
        assertNear(402.0, rec.runs[0].rateHz)
    }

    @Test
    fun markersEventsMeta() {
        val meta = buildJsonObject { put("app", "x") }
        val log = RawLog(meta, listOf(
            RawRecord(3, 5.0, "snatch L".toByteArray()), RawRecord(4, 6.0, "{\"e\":\"disconnect\"}".toByteArray()),
        ))
        val rec = toRecording(log)
        assertTrue(rec.runs.isEmpty())
        assertEquals(meta, rec.meta)
        assertEquals(listOf(Pair(5.0, "snatch L")), rec.markers)
        assertEquals(listOf(Pair(6.0, buildJsonObject { put("e", "disconnect") })), rec.events)
    }

    @Test
    fun unknownRecordTypeIgnored() {
        assertTrue(toRecording(RawLog(empty, listOf(RawRecord(99, 0.0, "?".toByteArray())))).runs.isEmpty())
    }

    @Test
    fun estimateRateFitsSlope() {
        val s = (0 until 30).map { st((it * 402.0).toLong(), it * 1_000_000L) }
        assertNear(402.0, estimateRate(s, 400.0))
        assertEquals(400.0, estimateRate(s.take(1), 400.0))
    }

    @Test
    fun estimateRateShortSpanReturnsNominal() {
        val s = (0 until 5).map { st(it * 402L, it * 1_000_000L) } // 4 s span
        assertEquals(400.0, estimateRate(s, 400.0))
    }

    private val goldenMeta = buildJsonObject { put("app", "golden"); put("v", 1) }
    private val goldenRecords = listOf(
        RawRecord(2, 1000.0, STATUS_GOLDEN),
        RawRecord(1, 1001.5, IMU_GOLDEN),
        RawRecord(3, 1002.0, "snatch L".toByteArray()),
        RawRecord(4, 1003.0, "{\"e\":\"disconnect\"}".toByteArray()),
    )
    private val goldenFile: File get() = File(Oracle.dir, "../../../../tests/fixtures/golden.pkraw").canonicalFile

    @Test
    fun goldenFileReads() {
        val log = readRawLog(goldenFile.readBytes())
        assertEquals(goldenMeta, log.meta)
        assertEquals(listOf(2, 1, 3, 4), log.records.map { it.type })
        assertEquals(goldenRecords, log.records)
    }

    @Test
    fun goldenFileMatchesWriter() {
        assertContentEquals(goldenFile.readBytes(), writeRawLog(goldenMeta, goldenRecords))
    }

    @Test
    fun goldenRecording() {
        val rec = toRecording(readRawLog(goldenFile.readBytes()))
        assertEquals(1, rec.runs.size)
        assertEquals(2, rec.runs[0].n)
        assertEquals(listOf(1000L, 1001L), rec.runs[0].sampleIndex.toList())
        assertEquals(listOf(Pair(1002.0, "snatch L")), rec.markers)
        assertEquals(listOf(Pair(1003.0, buildJsonObject { put("e", "disconnect") })), rec.events)
    }

    // --- Review focus ---

    @Test
    fun truncatedTailIsKeptWhenAllowed() {
        val log = makeLog(listOf(pkt(0, 0, 19), pkt(1, 19, 19)), markers = listOf("snatch L"))
        assertEquals(3, log.records.size)
        val full = writeRawLog(log.meta, log.records)
        val cut = full.copyOf(full.size - 5)
        val e = assertFailsWith<IllegalArgumentException> { readRawLog(cut) }
        assertTrue("record payload cut short" in e.message!!)
        val kept = readRawLog(cut, allowTruncatedTail = true)
        assertEquals(log.records.subList(0, 2), kept.records)
        assertEquals(11 + "snatch L".length - 5, kept.truncatedTailBytes)

        // cut inside a record header
        val prefix = writeRawLog(log.meta, log.records.subList(0, 2))
        val inHeader = full.copyOf(prefix.size + 4)
        assertFailsWith<IllegalArgumentException> { readRawLog(inHeader) }
        val kept2 = readRawLog(inHeader, allowTruncatedTail = true)
        assertEquals(2, kept2.records.size)
        assertEquals(4, kept2.truncatedTailBytes)

        // a complete file has no tail
        assertEquals(0, readRawLog(full, allowTruncatedTail = true).truncatedTailBytes)
    }

    @Test
    fun truncatedMetaIsRejectedEvenWhenTailAllowed() {
        val data = writeRawLog(buildJsonObject { put("a", 1) }, emptyList())
        assertFailsWith<IllegalArgumentException> { readRawLog(data.copyOf(data.size - 2), allowTruncatedTail = true) }
    }

    @Test
    fun statusesWithoutPacketsGiveNoRuns() {
        val log = RawLog(empty, listOf(RawRecord(2, 0.0, statusBytes()), RawRecord(2, 1.0, statusBytes(sampleIndex = 400, timeUs = 1_000_000))))
        val rec = toRecording(log)
        assertTrue(rec.runs.isEmpty())
        assertTrue(toRecording(RawLog(empty, emptyList())).runs.isEmpty())
    }

    @Test
    fun tinyRunsDoNotThrow() {
        for (n in listOf(0, 1, 10)) {
            val run = toRecording(makeLog(listOf(pkt(0, 0, n)))).runs[0]
            assertEquals(n, run.n)
            assertEquals(400.0, run.rateHz)
        }
    }

    @Test
    fun rawRecordEqualityComparesPayloadContents() {
        assertEquals(RawRecord(1, 2.0, byteArrayOf(1, 2)), RawRecord(1, 2.0, byteArrayOf(1, 2)))
        assertEquals(RawRecord(1, 2.0, byteArrayOf(1, 2)).hashCode(), RawRecord(1, 2.0, byteArrayOf(1, 2)).hashCode())
        assertFalse(RawRecord(1, 2.0, byteArrayOf(1, 2)) == RawRecord(1, 2.0, byteArrayOf(1, 3)))
    }
}
