package org.powerkettle.box

import kotlinx.serialization.json.JsonObject
import org.powerkettle.analysis.Command
import org.powerkettle.analysis.REC_IMU
import org.powerkettle.analysis.RawLog
import org.powerkettle.analysis.RawRecord
import org.powerkettle.analysis.Run
import org.powerkettle.analysis.decodeStatus
import org.powerkettle.analysis.encodeCommand
import org.powerkettle.analysis.toRecording
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** What the app needs from [BoxClient] beyond the drops of [SimBoxTest]: a killed process, a full disk, a lost start. */
class BoxClientTest {
    private val rows = 40_000
    private val source = Run(
        sampleIndex = LongArray(rows) { it.toLong() }, raw = ShortArray(rows * 6) { (it % 30000).toShort() },
        gaps = emptyList(), statuses = emptyList(), rateHz = 400.0, accRangeG = 16, gyroRangeDps = 2000,
    )

    private class Phone(val box: SimBox, val records: MutableList<RawRecord> = ArrayList()) : SimBox.Listener, BoxClient.Host {
        val client = BoxClient(this) { box.timeMs }
        val runs = ArrayList<Long>()
        var broken = false

        fun sync() {
            box.connect(this)
            client.connected(box.readStatus(), box.readBuffer())
        }

        override fun writeControl(bytes: ByteArray) = box.writeControl(bytes)
        override fun store(type: Int, payload: ByteArray) {
            if (broken) throw IOException("no space left on device")
            records.add(RawRecord(type, box.timeMs.toDouble(), payload))
        }
        override fun runBegins(runId: Long) { runs.add(runId) }
        override fun unexpected(what: String) = throw AssertionError(what)

        override fun onImu(packet: ByteArray) = guard { client.onImu(packet) }
        override fun onStatus(status: ByteArray) = guard { client.onStatus(status) }
        override fun onBuffer(buffer: ByteArray) = guard { client.onBuffer(buffer) }
        override fun onDisconnected() = client.disconnected()

        private fun guard(work: () -> Unit) {
            try {
                work()
            } catch (e: IOException) {
                if (box.connected) box.disconnect() // the app hangs up when it cannot write
            }
        }

        fun run(): Run = toRecording(RawLog(JsonObject(emptyMap()), records)).runs.single()
    }

    private fun assertClean(run: Run, atLeast: Int) {
        assertEquals(emptyList(), run.gaps)
        assertEquals(0L, run.sampleIndex[0])
        assertTrue(run.n >= atLeast, "samples ${run.n}")
        for (i in 0 until run.n * 6) assertEquals(source.raw[i], run.raw[i])
    }

    @Test
    fun aRestoredClientResumesTheRun() {
        val box = SimBox(source)
        val first = Phone(box)
        first.sync()
        box.advance(10_000)
        // The process dies: only what was stored is left.
        box.disconnect()
        box.advance(20_000)
        val second = Phone(box, first.records)
        second.client.restore(first.client.runId, first.client.nextIndex)
        second.sync()
        box.advance(20_000)
        assertEquals(emptyList(), second.runs, "a new run")
        assertEquals(first.client.runId, second.client.runId)
        assertClean(second.run(), 19_900)
    }

    @Test
    fun whatCouldNotBeStoredIsAskedForAgain() {
        val box = SimBox(source)
        val phone = Phone(box)
        phone.sync()
        box.advance(10_000)
        val had = phone.client.nextIndex
        phone.broken = true
        box.advance(30_000)
        assertEquals(had, phone.client.nextIndex)
        phone.broken = false
        phone.sync()
        box.advance(20_000)
        assertClean(phone.run(), 23_900)
    }

    @Test
    fun aRunThatCouldNotBeStoredIsNotBegun() {
        val box = SimBox(source)
        var full = true
        val runs = ArrayList<Long>()
        lateinit var client: BoxClient
        val host = object : BoxClient.Host {
            override fun writeControl(bytes: ByteArray) = box.writeControl(bytes)
            override fun store(type: Int, payload: ByteArray) {}
            override fun runBegins(runId: Long) {
                if (full) throw IOException("full")
                runs.add(runId)
            }
        }
        client = BoxClient(host) { box.timeMs }
        client.connected(box.also { it.connect(silent) }.readStatus(), box.readBuffer())
        box.advance(5)
        assertFailsWith<IOException> { client.onBuffer(box.readBuffer()) }
        assertEquals(0L, client.runId)
        client.disconnected()
        full = false
        client.connected(box.readStatus(), box.readBuffer())
        box.advance(5)
        client.onBuffer(box.readBuffer())
        assertEquals(listOf(client.runId), runs)
    }

    private val silent = object : SimBox.Listener {
        override fun onImu(packet: ByteArray) {}
        override fun onStatus(status: ByteArray) {}
        override fun onBuffer(buffer: ByteArray) {}
        override fun onDisconnected() {}
    }

    @Test
    fun aLostStartIsWrittenAgain() {
        val box = SimBox(source)
        val phone = Phone(box)
        box.dropControlWrites = 1
        phone.sync()
        box.advance(4500)
        assertEquals(0L, phone.client.runId)
        box.advance(6000)
        assertNotEquals(0L, phone.client.runId)
        assertClean(phone.run(), 1500)
    }

    @Test
    fun aStreamThatEndsByItselfIsStartedAgain() {
        val box = SimBox(source)
        val phone = Phone(box)
        phone.sync()
        box.advance(5000)
        box.writeControl(encodeCommand(Command.Stop)) // not from this client
        box.advance(5000)
        assertEquals(2, phone.runs.size)
        assertEquals(1, decodeStatus(box.readStatus()).flags and 1)
        assertTrue(phone.client.nextIndex > 1500)
    }

    @Test
    fun aMalformedPacketChangesNothing() {
        val box = SimBox(source)
        val phone = Phone(box)
        phone.sync()
        box.advance(2000)
        val next = phone.client.nextIndex
        val count = phone.records.size
        assertFailsWith<IllegalArgumentException> { phone.client.onImu(ByteArray(20) { 9 }) }
        assertFailsWith<IllegalArgumentException> { phone.client.onStatus(ByteArray(20)) }
        assertFailsWith<IllegalArgumentException> { phone.client.onBuffer(ByteArray(3)) }
        assertEquals(next, phone.client.nextIndex)
        assertEquals(count, phone.records.size)
        box.advance(2000)
        assertTrue(phone.records.count { it.type == REC_IMU } > 60)
        assertClean(phone.run(), 1500)
    }
}
