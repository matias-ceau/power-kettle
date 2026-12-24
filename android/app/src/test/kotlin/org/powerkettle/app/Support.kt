package org.powerkettle.app

import org.powerkettle.analysis.Recording
import org.powerkettle.analysis.Run
import org.powerkettle.analysis.readRawLog
import org.powerkettle.analysis.toRecording
import org.powerkettle.box.SimBox
import org.powerkettle.box.SimBoxConfig
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import kotlin.test.assertEquals
import kotlin.test.fail

/** Rows whose values say where they come from: raw[r * 6 + k] = (r * 6 + k) % 30000. */
val source: Run = 400_000.let { rows ->
    Run(
        sampleIndex = LongArray(rows) { it.toLong() }, raw = ShortArray(rows * 6) { (it % 30000).toShort() },
        gaps = emptyList(), statuses = emptyList(), rateHz = 400.0, accRangeG = 16, gyroRangeDps = 2000,
    )
}

fun assertRowsMatch(run: Run, offset: Long = 0) {
    for (j in 0 until run.n) {
        val row = (offset + run.sampleIndex[j]).toInt()
        for (k in 0 until 6) if (run.raw[j * 6 + k] != source.raw[row * 6 + k]) fail("sample ${run.sampleIndex[j]} differs")
    }
}

fun gapTotal(run: Run): Long = run.gaps.sumOf { (last, next) -> next - last - 1 }

/** A disk with [free] bytes left for all files together: a write that does not fit goes in as far as it fits. */
class SmallDisk(var free: Long = Long.MAX_VALUE) {
    var failSync = false

    fun open(file: File): AppendFile = object : AppendFile {
        private val real = DiskFile(file)
        override fun append(bytes: ByteArray) {
            val fits = minOf(free, bytes.size.toLong()).toInt()
            real.append(bytes.copyOf(fits))
            free -= fits
            if (fits < bytes.size) throw IOException("No space left on device")
        }
        override fun sync() {
            if (failSync) {
                // What was not synced is lost, and the file looks whole all the same.
                RandomAccessFile(file, "rw").use {
                    it.seek(it.length() - 12)
                    it.write(ByteArray(12) { 0x55 })
                }
                throw IOException("I/O error")
            }
            real.sync()
        }
        override fun truncate(length: Long) {
            free += file.length() - length
            real.truncate(length)
        }
        override fun close() = real.close()
    }
}

/** A phone and a simulated box in virtual time. [kill] is what Android does to the app; the box does not notice. */
class World(val root: File, val disk: SmallDisk = SmallDisk(), config: SimBoxConfig = SimBoxConfig()) {
    val transport = SimTransport(SimBox(source, config))
    val box get() = transport.box
    private val epoch = 1_800_000_000_000.0
    val nowMs get() = epoch + box.timeMs

    lateinit var store: SessionStore
        private set
    lateinit var engine: RecorderEngine
        private set
    lateinit var state: RecorderState
        private set

    /** Every state shown so far. */
    val shown = ArrayList<RecorderState>()

    init {
        launch()
    }

    fun launch() {
        store = SessionStore(root, disk::open) { disk.free }
        engine = RecorderEngine(store, { nowMs }) {
            state = it
            shown.add(it)
        }
        engine.tick()
    }

    fun kill() {
        transport.close()
        launch()
    }

    fun advance(ms: Long) {
        var left = ms
        while (left > 0) {
            transport.advance(minOf(left, 100))
            engine.tick()
            left -= 100
        }
    }

    fun connect() {
        engine.connect(transport, simulated = true)
        advance(1000)
        assertEquals(Link.CONNECTED, state.link)
    }

    fun begin(): String {
        connect()
        engine.start()
        return state.session!!.id
    }

    fun continueSession(id: String) = engine.resume(id, transport, simulated = true)

    fun raw(id: String) = File(root, "$id/raw.pkraw")

    /** As the analysis reads it: strict, no truncated tail allowed. */
    fun recording(id: String): Recording = toRecording(readRawLog(raw(id).readBytes()))
    fun summary(id: String): SessionSummary = store.list().single { it.id == id }
}
