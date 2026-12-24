package org.powerkettle.app

import org.junit.jupiter.api.io.TempDir
import org.powerkettle.analysis.REC_EVENT
import org.powerkettle.analysis.REC_IMU
import org.powerkettle.analysis.REC_STATUS
import org.powerkettle.analysis.RawRecord
import org.powerkettle.analysis.readRawLog
import org.powerkettle.analysis.writeRawLog
import org.powerkettle.box.encodeImuPacket
import org.powerkettle.box.encodeStatus
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.util.zip.ZipFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class SessionStoreTest {
    @TempDir
    lateinit var dir: File

    private val t0 = 1_800_000_000_000.0

    private fun packet(k: Int) = encodeImuPacket(k, k * 19L, 0, source.raw, k * 19, 19)
    private fun run(id: Long = 7) = SessionStore.event(Ev.RUN) { put(Ev.RUN_ID, id) }

    private fun records(): List<RawRecord> = buildList {
        add(RawRecord(REC_EVENT, t0 + 1, run()))
        for (k in 0 until 20) {
            add(RawRecord(REC_IMU, t0 + 50 * k + 2, packet(k)))
            if (k % 10 == 0) add(RawRecord(REC_STATUS, t0 + 50 * k + 3, encodeStatus(1, 3900, 400, 16, 2000, 0, 0, k * 19L + 19, 0)))
        }
    }

    private fun write(store: SessionStore, records: List<RawRecord>): String {
        val s = store.create(t0, simulated = false)
        s.writer.use { w ->
            records.forEach { w.append(it.type, it.phoneMs, it.payload) }
            w.sync()
        }
        return s.id
    }

    private fun raw(id: String) = File(dir, "$id/raw.pkraw")

    @Test
    fun theFileIsThePkrawFormat() {
        val store = SessionStore(dir)
        val id = write(store, records())
        val bytes = raw(id).readBytes()
        val log = readRawLog(bytes)
        assertEquals(records(), log.records)
        assertContentEquals(writeRawLog(log.meta, records()), bytes)
    }

    @Test
    fun aCutAtAnyByteKeepsEveryWholeRecord() {
        val store = SessionStore(dir)
        val id = write(store, records())
        val whole = raw(id).readBytes()
        val meta = readRawLog(whole).meta
        // End of every record, first the header's.
        val ends = records().indices.map { writeRawLog(meta, records().take(it)).size } + whole.size
        for (cut in ends[records().size - 4]..whole.size) {
            raw(id).writeBytes(whole.copyOf(cut))
            val s = store.reopen(id)
            val kept = ends.indexOfLast { it <= cut }
            s.writer.append(REC_EVENT, t0 + 5000, SessionStore.event("x"))
            s.writer.close()
            assertEquals((cut - ends[kept]).toLong(), s.tornBytes)
            val log = readRawLog(raw(id).readBytes()) // strict
            assertEquals(records().take(kept), log.records.dropLast(1), "cut at $cut")
        }
    }

    @Test
    fun zerosAndGarbageAtTheEndAreCutOffAndALongTailIsKeptBeside() {
        val store = SessionStore(dir)
        for ((n, tail) in listOf(ByteArray(4096), ByteArray(5000) { (it * 31 + 7).toByte() }).withIndex()) {
            val id = write(store, records())
            val good = raw(id).length()
            raw(id).appendBytes(tail)
            val s = store.reopen(id)
            s.writer.close()
            assertEquals(tail.size.toLong(), s.tornBytes, "case $n")
            assertEquals(good, raw(id).length())
            assertContentEquals(tail, File(dir, "$id/torn-$good.bin").readBytes())
            assertEquals(20 * 19L, s.writer.tally.samples)
        }
    }

    @Test
    fun reopeningKnowsTheRunAndTheNextIndex() {
        val store = SessionStore(dir)
        val id = write(store, records() + RawRecord(REC_EVENT, t0 + 2000, run(9)) + RawRecord(REC_IMU, t0 + 2001, packet(0)))
        val t = store.reopen(id).writer.tally
        assertEquals(9L, t.runId)
        assertEquals(19L, t.nextIndex)
        assertEquals(2, t.runs)
    }

    @Test
    fun aWriteThatFailsHalfwayLeavesOnlyWholeRecordsAfterReopening() {
        val disk = SmallDisk()
        val store = SessionStore(dir, disk::open)
        val s = store.create(t0, simulated = false)
        records().forEach { s.writer.append(it.type, it.phoneMs, it.payload) }
        disk.free = 100
        assertFailsWith<IOException> { s.writer.append(REC_IMU, t0 + 2000, packet(20)) }
        s.writer.close()
        disk.free = 10_000
        val again = store.reopen(s.id)
        assertEquals(100L, again.tornBytes)
        again.writer.append(REC_IMU, t0 + 2000, packet(20))
        again.writer.close()
        assertEquals(records() + RawRecord(REC_IMU, t0 + 2000, packet(20)), readRawLog(raw(s.id).readBytes()).records)
    }

    @Test
    fun aGapIsCounted() {
        val t = Tally()
        t.add(REC_EVENT, t0, run())
        t.add(REC_IMU, t0, packet(1)) // the first packet is missing
        t.add(REC_IMU, t0, packet(4))
        assertEquals(2, t.gaps)
        assertEquals(19 + 38L, t.missing)
        assertFailsWith<IllegalArgumentException> { t.add(REC_IMU, t0, packet(2)) }
        assertEquals(5 * 19L, t.nextIndex)
    }

    @Test
    fun aSessionWithoutAStopIsUnfinishedAndTheSummaryIsACache() {
        val store = SessionStore(dir)
        val id = write(store, records())
        assertFalse(store.list().single().finished)
        assertFailsWith<IOException> { store.also { it.finishAfterKill(id, t0 + 9000) }.reopen(id) }
        val s = store.list().single()
        assertTrue(s.finished && s.closedAfterKill)
        val file = File(dir, "$id/session.json")
        assertTrue(file.exists())
        for (bad in listOf("", "{", "{\"v\":1}", "[]")) {
            file.writeText(bad)
            assertEquals(s, store.list().single(), "with '$bad'")
        }
        file.delete()
        assertEquals(s, store.list().single())
        assertTrue(file.exists())
        // read from the cache, it says the same
        assertEquals(s, store.list().single())
    }

    @Test
    fun anUnreadableFileIsShownNotHidden() {
        val store = SessionStore(dir)
        val id = write(store, records())
        raw(id).writeBytes(ByteArray(300) { 5 })
        assertNotNull(store.list().single().problem)
        assertFailsWith<IOException> { store.reopen(id) }
        assertEquals(300, raw(id).length())
    }

    @Test
    fun twoSessionsInOneSecondHaveTheirOwnDirectories() {
        val store = SessionStore(dir)
        assertNotEquals(write(store, records()), write(store, emptyList()))
        assertEquals(2, store.list().size)
    }

    @Test
    fun freeSpaceIsKnownBeforeTheFirstSession() {
        assertTrue(SessionStore(File(dir, "not/there/yet")).usableBytes() > 0)
    }

    @Test
    fun aSessionThatCannotBeCreatedLeavesNothing() {
        val store = SessionStore(dir, { throw IOException("no") })
        assertFailsWith<IOException> { store.create(t0, simulated = false) }
        assertEquals(emptyList(), dir.list()!!.toList())
    }

    @Test
    fun theExportHoldsTheWholeSession() {
        val store = SessionStore(dir)
        val id = write(store, records())
        store.finishAfterKill(id, t0 + 9000)
        val zip = store.export(id, File(dir, "cache/out"))
        ZipFile(zip).use { z ->
            assertEquals(setOf("$id/raw.pkraw", "$id/session.json"), z.entries().asSequence().map { it.name }.toSet())
            assertContentEquals(raw(id).readBytes(), z.getInputStream(z.getEntry("$id/raw.pkraw")).readBytes())
        }
    }
}
