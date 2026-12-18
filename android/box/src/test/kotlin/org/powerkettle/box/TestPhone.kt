package org.powerkettle.box

import kotlinx.serialization.json.JsonObject
import org.powerkettle.analysis.BufferState
import org.powerkettle.analysis.Command
import org.powerkettle.analysis.REC_IMU
import org.powerkettle.analysis.REC_STATUS
import org.powerkettle.analysis.RawLog
import org.powerkettle.analysis.RawRecord
import org.powerkettle.analysis.Recording
import org.powerkettle.analysis.Status
import org.powerkettle.analysis.decodeBufferState
import org.powerkettle.analysis.decodeImuPacket
import org.powerkettle.analysis.decodeStatus
import org.powerkettle.analysis.encodeCommand
import org.powerkettle.analysis.toRecording
import kotlin.test.fail

/**
 * The reference client: how the app talks to the box. It records IMU packets and statuses as a
 * `.pkraw` log would, remembers the run it records and the next sample index it needs, and after
 * a drop asks the box to `resume` that run (or starts a new one when the run is gone).
 */
class TestPhone(private val box: SimBox, private val healGaps: Boolean = false) : SimBox.Listener {
    val records: MutableList<RawRecord> = ArrayList()
    val buffers: MutableList<BufferState> = ArrayList()
    var lastStatus: Status? = null
        private set
    var nextIndex = 0L
    var runId = 0L
        private set

    private var awaitingRunId = false
    private var healAskedAt = -1L

    fun connect(mtu: Int = 247) {
        if (!box.connected) box.connect(this, mtu)
    }

    /** Reconnect: carry on with the run being recorded if the box still has it, else a new run. */
    fun sync(mtu: Int = 247) {
        connect(mtu)
        val status = decodeStatus(box.readStatus())
        val buffer = decodeBufferState(box.readBuffer())
        if (status.flags and 1 != 0 && runId != 0L && buffer.runId == runId) {
            send(Command.Resume(nextIndex))
        } else {
            startNewRun()
        }
    }

    fun startNewRun() {
        connect()
        nextIndex = 0
        awaitingRunId = true
        send(Command.Start)
        if (awaitingRunId) fail("no buffer notification after start")
    }

    fun recording(): Recording = toRecording(RawLog(JsonObject(emptyMap()), records))

    private fun send(c: Command) = box.writeControl(encodeCommand(c))

    override fun onImu(packet: ByteArray) {
        val p = decodeImuPacket(packet)
        if (p.firstIndex < nextIndex) fail("packet from ${p.firstIndex}, already have up to $nextIndex")
        if (healGaps && p.firstIndex > nextIndex) {
            // Samples went missing on the way: ask for them again, once per gap.
            if (healAskedAt != nextIndex) {
                healAskedAt = nextIndex
                send(Command.Resume(nextIndex))
            }
            return
        }
        records.add(RawRecord(REC_IMU, box.timeMs.toDouble(), packet))
        nextIndex = p.firstIndex + p.n
    }

    override fun onStatus(status: ByteArray) {
        lastStatus = decodeStatus(status)
        records.add(RawRecord(REC_STATUS, box.timeMs.toDouble(), status))
    }

    override fun onBuffer(buffer: ByteArray) {
        val b = decodeBufferState(buffer)
        buffers.add(b)
        if (awaitingRunId) {
            runId = b.runId
            awaitingRunId = false
        }
    }

    override fun onDisconnected() {}
}
