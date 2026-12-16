package org.powerkettle.cli

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.powerkettle.analysis.RawRecord
import org.powerkettle.analysis.Run
import org.powerkettle.analysis.analyseSession
import org.powerkettle.analysis.readRawLog
import org.powerkettle.analysis.toRecording
import org.powerkettle.analysis.writeRawLog

private class Result(val code: Int, val out: String, val err: String)

private fun cli(vararg args: String): Result {
    val out = ByteArrayOutputStream()
    val err = ByteArrayOutputStream()
    val code = run(args.toList(), PrintStream(out, true, "UTF-8"), PrintStream(err, true, "UTF-8"))
    return Result(code, out.toString("UTF-8"), err.toString("UTF-8"))
}

private val oracleDir: File by lazy {
    File(System.getProperty("oracle.dir") ?: error("system property oracle.dir is not set"))
}

private fun scenarios(): List<String> =
    oracleDir.listFiles { f -> f.isDirectory }!!.map { it.name }.sorted()

private fun le(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

private fun pkt(seq: Int, first: Int, n: Int): ByteArray {
    val b = le(8 + 12 * n)
    b.putShort((seq and 0xFFFF).toShort()).putInt(first).put(n.toByte()).put(0)
    for (i in 0 until n * 6) b.putShort(i.toShort())
    return b.array()
}

private fun statusBytes(sampleIndex: Long, timeUs: Long): ByteArray =
    le(28).put(1).put(1).putShort(4000).putShort(400).put(16).put(0).putShort(2000).putShort(0).putInt(0)
        .putInt(sampleIndex.toInt()).putLong(timeUs).array()

/** One second of 402 samples per status, as a streaming box would send. */
private fun stream(seconds: Int): List<RawRecord> {
    val recs = ArrayList<RawRecord>()
    var idx = 0
    for (sec in 0 until seconds) {
        while (idx < (sec + 1) * 402) {
            val n = minOf(19, (sec + 1) * 402 - idx)
            recs.add(RawRecord(1, sec * 1000.0, pkt(idx / 19, idx, n)))
            idx += n
        }
        recs.add(RawRecord(2, sec * 1000.0 + 500, statusBytes(idx.toLong(), (sec + 1) * 1_000_000L)))
    }
    return recs
}

private fun tmpFile(name: String, bytes: ByteArray): File =
    File.createTempFile("pkcli", name).also { it.deleteOnExit(); it.writeBytes(bytes) }

private fun infoOf(records: List<RawRecord>): List<String> {
    val f = tmpFile(".pkraw", writeRawLog(JsonObject(emptyMap()), records))
    val r = cli("info", f.path)
    assertEquals(0, r.code, r.err)
    return r.out.lines().drop(1) // the "file:" line holds the temp path
}

class MainTest {
    @Test
    fun infoPrintsPythonsTextForEveryScenario() {
        val names = scenarios()
        assertTrue(names.isNotEmpty())
        for (name in names) {
            val dir = File(oracleDir, name)
            val file = File(dir, "run.pkraw")
            val r = cli("info", file.path)
            assertEquals(0, r.code, "$name: ${r.err}")
            // the oracle's info.txt holds the file name only
            val expected = File(dir, "info.txt").readText().trimEnd('\n')
            val actual = r.out.trimEnd('\n').replaceFirst("file: ${file.path}", "file: run.pkraw")
            assertEquals(expected, actual, name)
        }
    }

    @Test
    fun goldenFileInfo() {
        val golden = File(oracleDir, "../../../../tests/fixtures/golden.pkraw").canonicalFile
        val out = cli("info", golden.path).out
        assertContains(out, "runs: 1")
        assertContains(out, "samples: 2")
        assertContains(out, "markers: 1")
        assertContains(out, "snatch L")
        assertContains(out, "rate 400.00 Hz (nominal: no status data)")
    }

    @Test
    fun infoEstimatedRateIsNotMarkedNominal() {
        val out = infoOf(stream(10)).joinToString("\n")
        assertContains(out, "rate 402.00 Hz,")
        assertTrue("nominal" !in out)
    }

    @Test
    fun infoTimelinePutsEventsRunsGapsAndMarkersInOrder() {
        val recs = listOf(
            RawRecord(4, 1000.0, """{"e":"start"}""".toByteArray()),
            RawRecord(1, 1100.0, pkt(0, 0, 19)),
            RawRecord(4, 2000.0, """{"e":"hidden"}""".toByteArray()),
            RawRecord(1, 5100.0, pkt(1, 419, 19)), // samples 19..418 never arrived
            RawRecord(4, 5200.0, """{"e":"visible"}""".toByteArray()),
            RawRecord(3, 6000.0, "swing 2H".toByteArray()),
            RawRecord(4, 9000.0, """{"e":"disconnect"}""".toByteArray()),
            RawRecord(4, 12000.0, """{"e":"reconnect"}""".toByteArray()),
            RawRecord(1, 12100.0, pkt(0, 0, 19)), // the box counts from 0 again: a new run
            RawRecord(4, 15000.0, """{"e":"stop"}""".toByteArray()),
        )
        val lines = infoOf(recs)
        val at = lines.indexOf("timeline (seconds from the first record):")
        assertTrue(at >= 0)
        assertEquals(
            listOf(
                "timeline (seconds from the first record):",
                "       0.0  start",
                "       0.1  run 0 begins",
                "       1.0  hidden",
                "       4.1  gap in run 0: 400 samples missing",
                "       4.2  visible",
                "       5.0  marker: swing 2H",
                "       8.0  disconnect",
                "      11.0  reconnect",
                "      11.1  run 1 begins",
                "      14.0  stop",
            ),
            lines.drop(at).filter { it.isNotEmpty() },
        )
    }

    @Test
    fun infoHasNoTimelineForAFileWithoutRecords() {
        val lines = infoOf(emptyList())
        assertContains(lines, "runs: 0")
        assertTrue(lines.none { it.startsWith("timeline") })
    }

    private fun stillRun(n: Int, rate: Double = 400.0): Run {
        val rng = java.util.Random(0)
        val raw = ShortArray(n * 6)
        for (i in 0 until n) for (a in 0 until 6) {
            val base = if (a == 2) 2048.0 else 0.0
            val sd = if (a < 3) 4.0 else 1.5
            raw[i * 6 + a] = Math.rint(base + rng.nextGaussian() * sd).toInt().toShort()
        }
        return Run(LongArray(n) { it.toLong() }, raw, emptyList(), emptyList(), rate, 16, 2000)
    }

    @Test
    fun stillNoisePicksTheQuietestSecond() {
        val run = stillRun(4000)
        for (i in 0 until 2000) for (a in 0 until 6) { // wobble: the first 5 s are not still
            run.raw[i * 6 + a] = (run.raw[i * 6 + a] + 300 - (if (i % 2 == 0) 600 else 0)).toShort()
        }
        val (acc, gyro, g) = assertNotNull(stillNoise(run))
        assertEquals(4.0 * 16000 / 32768, acc, 0.15 * 4.0 * 16000 / 32768)
        assertEquals(1.5 * 2000 / 32768, gyro, 0.15 * 1.5 * 2000 / 32768)
        assertEquals(1.0, g, 0.01)
    }

    @Test
    fun stillNoiseOfAShortRunIsNull() {
        assertNull(stillNoise(stillRun(100)))
    }

    @Test
    fun analysePrintsOneSetLinePerSetAndOneRowPerRep() {
        val file = File(oracleDir, "mixed_demo/run.pkraw")
        val expected = analyseSession(toRecording(readRawLog(file.readBytes())))
        val r = cli("analyse", file.path)
        assertEquals(0, r.code, r.err)
        val lines = r.out.lines()
        val setLines = lines.filter { it.startsWith("set ") }
        assertEquals(expected.sets.size, setLines.size)
        assertTrue(expected.sets.size >= 2)
        for ((i, s) in expected.sets.withIndex()) {
            assertContains(setLines[i], "set ${s.number}: ")
            assertContains(setLines[i], "${s.set.reps.size} reps")
        }
        val repRows = lines.filter { l -> l.trim().split(Regex("\\s+")).firstOrNull()?.all { it.isDigit() } == true && l.startsWith(" ") }
        val summary = expected.summary()
        val summaryReps = (summary["reps"] as kotlinx.serialization.json.JsonArray).size
        assertEquals(summaryReps, repRows.size)
        assertEquals(expected.sets.sumOf { it.set.reps.size }, repRows.size)
        assertContains(lines.joinToString("\n"), "    #  time_s kind")
        assertTrue(lines.any { it.startsWith("session: work ") })
        assertTrue(lines.any { it.startsWith("run 0: ") })
        assertContains(lines.first(), "file: ")
        assertEquals("bell: 32 kg", lines[1])
    }

    @Test
    fun analyseNumbersSetsAcrossRuns() {
        // the same recording twice: the sample indices go back to 0, so the second copy is a new run
        val log = readRawLog(File(oracleDir, "mixed_demo/run.pkraw").readBytes())
        val end = log.records.maxOf { it.phoneMs }
        val twice = log.records + log.records.map { RawRecord(it.type, it.phoneMs + end + 60_000.0, it.payload) }
        val f = tmpFile(".pkraw", writeRawLog(log.meta, twice))
        val r = cli("analyse", f.path)
        assertEquals(0, r.code, r.err)
        val lines = r.out.lines()
        assertEquals(listOf("run 0: ", "run 1: "), lines.filter { it.startsWith("run ") }.map { it.take(7) })
        assertEquals((1..6).map { "set $it: " }, lines.filter { it.startsWith("set ") }.map { it.take(7) })
        val ix = lines.filter { l -> l.startsWith(" ") && l.trim().split(Regex("\\s+")).first().all { it.isDigit() } }
            .map { it.trim().split(Regex("\\s+")).first().toInt() }
        assertEquals((0 until 52).toList(), ix)
    }

    @Test
    fun analyseShowsTheNearestMarkerBeforeEachSet() {
        val r = cli("analyse", File(oracleDir, "mixed_demo/run.pkraw").path)
        val sets = r.out.lines().filter { it.startsWith("set ") }
        assertContains(sets[0], "marker \"swing 2H\"")
        assertContains(sets[1], "marker \"snatch L\"")
    }

    @Test
    fun analyseJsonIsTheSessionSummary() {
        val file = File(oracleDir, "mixed_demo/run.pkraw")
        val out = File.createTempFile("pkcli", ".json").also { it.deleteOnExit() }
        val r = cli("analyse", file.path, "--json", out.path)
        assertEquals(0, r.code, r.err)
        val expected = analyseSession(toRecording(readRawLog(file.readBytes()))).summary()
        assertEquals(expected, Json.parseToJsonElement(out.readText()))
    }

    @Test
    fun analyseReadsABellFile() {
        val file = File(oracleDir, "mixed_demo/run.pkraw")
        val bell = tmpFile(".json", """{"mass_kg": 24.0}""".toByteArray())
        val r = cli("analyse", file.path, "--bell", bell.path)
        assertEquals(0, r.code, r.err)
        assertContains(r.out, "bell: 24 kg")
    }

    @Test
    fun aBellWithAnUnknownFieldIsAnError() {
        val file = File(oracleDir, "mixed_demo/run.pkraw")
        val bell = tmpFile(".json", """{"mass": 24.0}""".toByteArray())
        val r = cli("analyse", file.path, "--bell", bell.path)
        assertEquals(1, r.code)
        assertContains(r.err, "unknown field(s) mass")
    }

    @Test
    fun aRecordingWithoutAStillWindowIsNotAnalysedAndExitsOne() {
        val f = tmpFile(".pkraw", writeRawLog(JsonObject(emptyMap()), stream(3)))
        val r = cli("analyse", f.path)
        assertEquals(1, r.code)
        assertContains(r.out, "run 0: not analysed")
    }

    @Test
    fun aMissingFileIsAnError() {
        for (cmd in listOf("info", "analyse")) {
            val r = cli(cmd, "/no/such/file.pkraw")
            assertEquals(1, r.code, cmd)
            assertTrue(r.err.startsWith("error: "), r.err)
            assertEquals("", r.out)
        }
    }

    /** A file cut inside its last record (the app crashed while writing) is read up to it, with one warning line. */
    @Test
    fun aCrashTruncatedFileIsReadWithAWarning() {
        val whole = File(oracleDir, "mixed_demo/run.pkraw").readBytes()
        val cut = tmpFile(".pkraw", whole.copyOf(whole.size - 5)) // the last record loses 5 bytes
        val log = readRawLog(whole.copyOf(whole.size - 5), allowTruncatedTail = true)
        val ignored = log.truncatedTailBytes
        assertTrue(ignored > 0)
        val warning = "warning: last record cut short ($ignored bytes ignored)"
        for (cmd in listOf("info", "analyse")) {
            val r = cli(cmd, cut.path)
            assertEquals(0, r.code, "$cmd: ${r.err}")
            val lines = r.out.lines()
            assertEquals(warning, lines[1], cmd) // right after the "file:" line
            assertEquals(1, lines.count { it.startsWith("warning: last record") }, cmd)
        }
        // the analysis is that of the complete records before the cut one
        val kept = tmpFile(".pkraw", writeRawLog(log.meta, log.records))
        assertEquals(cli("analyse", kept.path).out.lines().drop(1), cli("analyse", cut.path).out.lines().drop(2))
        // a complete file has no warning
        assertTrue(cli("info", File(oracleDir, "mixed_demo/run.pkraw").path).out.lines().none { it.startsWith("warning: last") })
    }

    @Test
    fun aFileThatIsNotAPkrawIsAnError() {
        val f = tmpFile(".pkraw", "hello".toByteArray())
        val r = cli("info", f.path)
        assertEquals(1, r.code)
        assertContains(r.err, "error: bad magic")
    }

    @Test
    fun usageErrorsExitTwo() {
        assertEquals(2, cli().code)
        assertEquals(2, cli("frobnicate", "x").code)
        assertEquals(2, cli("info").code)
        assertEquals(2, cli("analyse", "a.pkraw", "--nope").code)
        assertEquals(2, cli("analyse", "a.pkraw", "--json").code)
    }
}
