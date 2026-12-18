package org.powerkettle.box

import org.powerkettle.analysis.Command
import org.powerkettle.analysis.Run
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.random.Random

data class SimBoxConfig(
    val ramSamples: Int = 8000, val segments: Int = 16, val flashSectors: Int = 672,
    val sectorSamples: Int = 340, val historySamples: Int = 4000,
    val odrHz: Int = 400, val statusPeriodMs: Long = 1000, val abandonMs: Long = 30 * 60_000L,
)

/** Max samples per IMU notification for a negotiated ATT MTU (3-byte ATT header), as the firmware. */
fun maxSamplesForMtu(mtu: Int): Int {
    if (mtu < 23) return 0
    return minOf((mtu - 3 - IMU_HEADER) / SAMPLE_BYTES, MAX_PACKET_SAMPLES)
}

/**
 * The control bytes as the firmware parses them (`parse_command`); null for anything invalid:
 * an unknown opcode, a wrong length or a configuration value the sensor does not have.
 */
fun parseControl(b: ByteArray): Command? {
    if (b.isEmpty()) return null
    val buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
    return when (b[0].toInt()) {
        1 -> if (b.size == 1) Command.Start else null
        2 -> if (b.size == 1) Command.Stop else null
        4 -> if (b.size == 1) Command.Ping else null
        5 -> if (b.size == 5) Command.Resume(buf.getInt(1).toLong() and 0xFFFFFFFFL) else null
        3 -> {
            if (b.size != 6) return null
            val odr = buf.getShort(1).toInt() and 0xFFFF
            val acc = b[3].toInt() and 0xFF
            val gyro = buf.getShort(4).toInt() and 0xFFFF
            val ok = odr in listOf(100, 200, 400, 800) && acc in listOf(2, 4, 8, 16) &&
                gyro in listOf(125, 250, 500, 1000, 2000)
            if (ok) Command.SetConfig(odr, acc, gyro) else null
        }
        else -> null
    }
}

/**
 * A box that measures [source]'s rows; time passes only through [advance]. It runs the
 * firmware's [BoxCore] and [SampleStore] in 5 ms ticks like the firmware loop: the sensor
 * delivers the rows due, the store is serviced, packets go out as the link allows, and the
 * status and buffer are notified once a second and after every command.
 */
class SimBox(private val source: Run, val config: SimBoxConfig = SimBoxConfig(), seed: Long = 1) {
    interface Listener {
        fun onImu(packet: ByteArray)
        fun onStatus(status: ByteArray)
        fun onBuffer(buffer: ByteArray)
        fun onDisconnected()
    }

    private val random = Random(seed)
    private var core = newCore()
    private var listener: Listener? = null
    private var maxSamples = 0

    /** Virtual time since the box was made, milliseconds. */
    var timeMs = 0L
        private set
    private var carryMs = 0L

    /** Source rows start moving at the first `start` and never stop (a restart loses what passed). */
    private var firstStartMs = -1L
    private var nextRow = 0L
    private var pendingLoss = 0

    /** Source row of the current run's sample 0. */
    var runStartRow = 0L
        private set
    private var runStartUs = 0L

    private var budget = 0.0
    private var lastSendMs = 0L
    private var lastStatusMs = 0L
    private var waitingSinceMs = 0L

    /** Link throughput, packets a second. */
    var packetsPerSecond = 120

    /** That many next IMU packets are sent but never arrive. */
    var dropNotifications = 0

    private var erasesBefore = 0
    private var writesBefore = 0
    val flashErases: Int get() = erasesBefore + core.store.flashErases
    val flashWrites: Int get() = writesBefore + core.store.flashWrites

    val connected: Boolean get() = listener != null

    private fun newCore() = BoxCore(
        SampleStore(
            config.ramSamples, config.segments, config.flashSectors, config.sectorSamples,
            config.historySamples,
        ),
    )

    fun connect(listener: Listener, mtu: Int = 247) {
        check(this.listener == null) { "already connected" }
        this.listener = listener
        maxSamples = maxSamplesForMtu(mtu)
        budget = 0.0
    }

    /** The link is lost; the listener's onDisconnected runs. Nothing happens when not connected. */
    fun disconnect() {
        val l = listener ?: return
        listener = null
        core.linkLost()
        waitingSinceMs = timeMs
        l.onDisconnected()
    }

    fun writeControl(bytes: ByteArray) {
        check(listener != null) { "not connected" }
        when (val c = parseControl(bytes)) {
            Command.Start -> start()
            Command.Stop -> core.stop()
            // A run must not mix configurations: the stream stops, as on the box.
            is Command.SetConfig -> core.stop()
            is Command.Resume -> core.resume(c.nextIndex)
            Command.Ping, null -> {}
        }
        notifyStatus()
    }

    fun readStatus(): ByteArray = encodeStatus(
        flags = if (core.streaming) 1 else 0,
        batteryMv = 3900,
        odrHz = config.odrHz,
        accRangeG = source.accRangeG,
        gyroRangeDps = source.gyroRangeDps,
        tempRaw = 0,
        dropped = core.dropped,
        sampleIndex = core.sampleIndex,
        timeUs = runStartUs + (core.sampleIndex * 1e6 / source.rateHz).toLong(),
    )

    fun readBuffer(): ByteArray = core.bufferState()

    fun advance(ms: Long) {
        require(ms >= 0) { "time does not go back" }
        var total = carryMs + ms
        while (total >= TICK_MS) {
            tick()
            total -= TICK_MS
        }
        carryMs = total
    }

    /** Power cycle: link lost, buffers, indices and run id gone. The source rows keep moving. */
    fun restart() {
        val l = listener
        listener = null
        erasesBefore = flashErases
        writesBefore = flashWrites
        core = newCore()
        runStartUs = 0
        pendingLoss = 0
        l?.onDisconnected()
    }

    /** The next [frames] frames are lost in the sensor. */
    fun sensorLoss(frames: Int) {
        require(frames >= 0)
        pendingLoss += frames
    }

    private fun start() {
        if (firstStartMs < 0) firstStartMs = timeMs
        core.start(random.nextLong(1, 0x1_0000_0000L))
        runStartRow = nextRow
        runStartUs = timeMs * 1000
        pendingLoss = 0
        lastSendMs = timeMs
    }

    private fun tick() {
        timeMs += TICK_MS
        // Connected or not: a stream nobody asks for again must stop.
        if (core.waiting && timeMs - waitingSinceMs >= config.abandonMs) core.stop()
        sample()
        core.service()
        send()
        if (timeMs - lastStatusMs >= config.statusPeriodMs) notifyStatus()
    }

    /** The rows due by now go to the core while streaming; otherwise they pass unseen. */
    private fun sample() {
        if (firstStartMs < 0) return
        val due = floor((timeMs - firstStartMs) * source.rateHz / 1000.0).toLong()
        if (!core.streaming) {
            nextRow = due
            return
        }
        while (nextRow < due) {
            if (pendingLoss > 0) {
                val n = minOf(pendingLoss.toLong(), due - nextRow).toInt()
                core.skip(n)
                pendingLoss -= n
                nextRow += n
                continue
            }
            core.add(source.raw, minOf(nextRow, source.n - 1L).toInt(), 1)
            nextRow++
        }
    }

    private fun send() {
        val l = listener ?: return
        budget = minOf(budget + packetsPerSecond * TICK_MS / 1000.0, MAX_BUDGET)
        while (budget >= 1 && listener === l) {
            val packet = core.nextPacket(maxSamples, timeMs - lastSendMs >= SEND_MAX_AGE_MS) ?: break
            budget -= 1
            if (dropNotifications > 0) dropNotifications-- else l.onImu(packet)
            core.packetSent()
            lastSendMs = timeMs
        }
    }

    private fun notifyStatus() {
        lastStatusMs = timeMs
        val l = listener ?: return
        l.onStatus(readStatus())
        l.onBuffer(readBuffer())
    }

    private companion object {
        const val TICK_MS = 5L
        const val MAX_BUDGET = 4.0
        const val SEND_MAX_AGE_MS = 50L
    }
}
