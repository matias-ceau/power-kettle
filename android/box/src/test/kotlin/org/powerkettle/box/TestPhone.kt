package org.powerkettle.box

import kotlinx.serialization.json.JsonObject
import org.powerkettle.analysis.BufferState
import org.powerkettle.analysis.RawLog
import org.powerkettle.analysis.RawRecord
import org.powerkettle.analysis.Recording
import org.powerkettle.analysis.Status
import org.powerkettle.analysis.decodeBufferState
import org.powerkettle.analysis.decodeImuPacket
import org.powerkettle.analysis.toRecording
import kotlin.test.fail

/**
 * The app's [BoxClient] on a [SimBox], keeping in memory what the app writes to its file. It
 * holds no protocol rule of its own; it fails the test when the box sends what the protocol
 * rules out. With [healGaps] the client repairs what goes wrong while connected.
 */
class TestPhone(private val box: SimBox, healGaps: Boolean = false) : SimBox.Listener, BoxClient.Host {
    private val client = BoxClient(this, repairs = healGaps) { box.timeMs }

    /** What would be written to the file: accepted IMU packets and statuses, never a replayed duplicate. */
    val records: MutableList<RawRecord> = ArrayList()
    val buffers: MutableList<BufferState> = ArrayList()
    var lastStatus: Status? = null
        private set
    var nextIndex: Long by client::nextIndex
    val runId: Long get() = client.runId

    /** Sample ranges `[from, to)` the box could not send again: gone for good, never asked for again. */
    val goneForGood: MutableList<Pair<Long, Long>> = ArrayList()

    /** `resume` commands written so far. */
    val resumesWritten: Int get() = client.resumesWritten

    /** The `seq` of every IMU packet that arrived, recorded or not. */
    val arrivedSeqs: MutableList<Int> = ArrayList()

    fun connect(mtu: Int = 247) {
        if (!box.connected) box.connect(this, mtu)
    }

    /** Reconnect: carry on with the run being recorded if the box still has it, else a new run. */
    fun sync(mtu: Int = 247) {
        connect(mtu)
        client.connected(box.readStatus(), box.readBuffer())
    }

    fun startNewRun() {
        connect()
        client.startNewRun(decodeBufferState(box.readBuffer()))
    }

    fun recording(): Recording = toRecording(RawLog(JsonObject(emptyMap()), records))

    override fun writeControl(bytes: ByteArray) = box.writeControl(bytes)

    override fun store(type: Int, payload: ByteArray) {
        records.add(RawRecord(type, box.timeMs.toDouble(), payload))
    }

    override fun goneForGood(from: Long, to: Long) {
        goneForGood.add(from to to)
    }

    override fun unexpected(what: String) = fail(what)

    override fun onImu(packet: ByteArray) {
        arrivedSeqs.add(decodeImuPacket(packet).seq)
        client.onImu(packet)
    }

    override fun onStatus(status: ByteArray) {
        client.onStatus(status)
        lastStatus = client.lastStatus
    }

    override fun onBuffer(buffer: ByteArray) {
        buffers.add(decodeBufferState(buffer))
        client.onBuffer(buffer)
    }

    override fun onDisconnected() = client.disconnected()
}
