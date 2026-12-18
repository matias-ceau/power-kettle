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
 * The reference client: how the app talks to the box, following the client rules of
 * `docs/hardware/ble-protocol.md`. It records IMU packets and statuses as a `.pkraw` log would,
 * remembers the run it records and the next sample index it needs, and after a drop asks the
 * box to `resume` that run (or starts a new one when the run is gone).
 *
 * It learns everything from notifications and reads, as a real client must: a control write
 * gives nothing back. An answer that starts later than asked is asked for once more before the
 * samples between are taken as gone: its first packet may have been lost on the way. With
 * [healGaps] it also repairs a gap while connected: it asks for the missing samples, keeps
 * aside what arrives until the box goes back to them, and gives the gap up when the box does
 * not.
 */
class TestPhone(private val box: SimBox, private val healGaps: Boolean = false) : SimBox.Listener {
    /** What would be written to the file: accepted IMU packets and statuses, never a replayed duplicate. */
    val records: MutableList<RawRecord> = ArrayList()
    val buffers: MutableList<BufferState> = ArrayList()
    var lastStatus: Status? = null
        private set
    var nextIndex = 0L
    var runId = 0L
        private set

    /** Sample ranges `[from, to)` the box could not send again: gone for good, never asked for again. */
    val goneForGood: MutableList<Pair<Long, Long>> = ArrayList()

    /** `resume` commands written so far. */
    var resumesWritten = 0
        private set

    /** The `seq` of every IMU packet that arrived, recorded or not. */
    val arrivedSeqs: MutableList<Int> = ArrayList()

    private enum class Waiting {
        /** Following the stream. */
        NOTHING,

        /** `start` written: for a buffer value with another run id. */
        NEW_RUN,

        /** `resume` written on a new connection: the first IMU packet is the replay. */
        REPLAY_AFTER_RECONNECT,

        /** `resume` written on a live connection: the replay is the first packet that goes back. */
        REPLAY_WHILE_CONNECTED,
    }

    private var waiting = Waiting.NOTHING
    private var runIdBeforeStart = 0L
    private var askedAtMs = 0L
    private var asked = 0

    /** IMU packets that arrived while waiting for a replay on a live connection, in order. */
    private val aside: MutableList<RawRecord> = ArrayList()

    /** End (first index + count) of the last of them. */
    private var lastEnd = 0L

    /** A `resume` was written twice: the box may then send the same samples twice. */
    private var duplicatesExpected = false

    /** An answer started later than asked, and the same `resume` was written once more. */
    private var askedOnceMore = false

    fun connect(mtu: Int = 247) {
        if (!box.connected) box.connect(this, mtu)
    }

    /** Reconnect: carry on with the run being recorded if the box still has it, else a new run. */
    fun sync(mtu: Int = 247) {
        connect(mtu)
        val status = decodeStatus(box.readStatus())
        val buffer = decodeBufferState(box.readBuffer())
        if (status.flags and 1 != 0 && runId != 0L && buffer.runId == runId) {
            writeResume()
            waiting = Waiting.REPLAY_AFTER_RECONNECT
        } else {
            startNewRun()
        }
    }

    /**
     * Writes `start`. The new run is known by its run id: the first buffer value that differs
     * from the one read before the write. Until then IMU packets belong to the old run.
     */
    fun startNewRun() {
        connect()
        runIdBeforeStart = decodeBufferState(box.readBuffer()).runId
        runId = 0
        nextIndex = 0
        waiting = Waiting.NEW_RUN
        askedOnceMore = false
        aside.clear()
        send(Command.Start)
    }

    fun recording(): Recording = toRecording(RawLog(JsonObject(emptyMap()), records))

    private fun send(c: Command) = box.writeControl(encodeCommand(c))

    private fun writeResume() {
        send(Command.Resume(nextIndex))
        resumesWritten++
        askedAtMs = box.timeMs
    }

    private fun accept(packet: ByteArray, firstIndex: Long, n: Int) {
        records.add(RawRecord(REC_IMU, box.timeMs.toDouble(), packet))
        nextIndex = firstIndex + n
    }

    /**
     * The replay starts with this packet. If it starts later than asked, the same `resume` is
     * written once more (the box may hold the samples: the first packet of its answer may have
     * been lost on the way), and nothing is stored until the second answer. What lies between
     * the index asked for and the second answer is gone.
     */
    private fun replayStarts(packet: ByteArray, firstIndex: Long, n: Int) {
        aside.clear() // the box sends those again
        if (firstIndex < nextIndex) fail("replay from $firstIndex, asked from $nextIndex")
        if (firstIndex > nextIndex && !askedOnceMore) {
            askedOnceMore = true
            // The connection is live and the box is sending: the second answer is the first
            // packet that goes back.
            waiting = Waiting.REPLAY_WHILE_CONNECTED
            aside.add(RawRecord(REC_IMU, box.timeMs.toDouble(), packet))
            lastEnd = firstIndex + n
            asked = 1
            writeResume()
            return
        }
        waiting = Waiting.NOTHING
        askedOnceMore = false
        if (firstIndex > nextIndex) goneForGood.add(nextIndex to firstIndex)
        accept(packet, firstIndex, n)
    }

    /** A packet arrives while waiting for the replay on a live connection. */
    private fun whileWaitingForReplay(packet: ByteArray, firstIndex: Long, n: Int) {
        if (firstIndex < lastEnd) {
            // The stream went back: the replay. Packets that were already on their way when
            // the resume was written only go forward.
            replayStarts(packet, firstIndex, n)
            return
        }
        aside.add(RawRecord(REC_IMU, box.timeMs.toDouble(), packet))
        lastEnd = firstIndex + n
        if (box.timeMs - askedAtMs < REPLAY_TIMEOUT_MS) return
        if (asked < MAX_ASKS) {
            asked++
            duplicatesExpected = true
            writeResume()
            return
        }
        // Asked twice and the stream never went back: the box has nothing to send again, or
        // neither `resume` arrived. The gap stays; what arrived since is kept.
        waiting = Waiting.NOTHING
        askedOnceMore = false
        goneForGood.add(nextIndex to decodeImuPacket(aside.first().payload).firstIndex)
        records.addAll(aside)
        aside.clear()
        nextIndex = lastEnd
    }

    override fun onImu(packet: ByteArray) {
        val p = decodeImuPacket(packet)
        arrivedSeqs.add(p.seq)
        when (waiting) {
            // Still the old run.
            Waiting.NEW_RUN -> {}

            // The box sends nothing while it waits, so this packet answers the resume.
            Waiting.REPLAY_AFTER_RECONNECT -> replayStarts(packet, p.firstIndex, p.n)

            Waiting.REPLAY_WHILE_CONNECTED -> whileWaitingForReplay(packet, p.firstIndex, p.n)

            Waiting.NOTHING -> when {
                p.firstIndex == nextIndex -> accept(packet, p.firstIndex, p.n)

                p.firstIndex < nextIndex -> {
                    // Samples the phone already has. Never recorded: a reader of the file
                    // starts a new run where the index goes back.
                    if (!duplicatesExpected) {
                        fail("packet from ${p.firstIndex}, already have up to $nextIndex")
                    }
                }

                healGaps -> {
                    // Samples went missing on the way: ask for them again, and keep what
                    // arrives until the box answers.
                    waiting = Waiting.REPLAY_WHILE_CONNECTED
                    aside.add(RawRecord(REC_IMU, box.timeMs.toDouble(), packet))
                    lastEnd = p.firstIndex + p.n
                    asked = 1
                    writeResume()
                }

                else -> accept(packet, p.firstIndex, p.n)
            }
        }
    }

    override fun onStatus(status: ByteArray) {
        lastStatus = decodeStatus(status)
        records.add(RawRecord(REC_STATUS, box.timeMs.toDouble(), status))
    }

    override fun onBuffer(buffer: ByteArray) {
        val b = decodeBufferState(buffer)
        buffers.add(b)
        when (waiting) {
            Waiting.NEW_RUN -> if (b.runId != runIdBeforeStart) {
                runId = b.runId
                waiting = Waiting.NOTHING
                duplicatesExpected = false
            }

            Waiting.REPLAY_AFTER_RECONNECT -> when {
                // The run ended between the read and the resume: nothing to resume.
                lastStatus?.let { it.flags and 1 == 0 } == true || b.runId != runId -> startNewRun()

                // The box still waits a second after the resume: the write was lost.
                b.waiting && box.timeMs - askedAtMs >= RESUME_TIMEOUT_MS -> {
                    duplicatesExpected = true
                    writeResume()
                }
            }

            else -> {}
        }
    }

    override fun onDisconnected() {
        // What was kept aside is asked for again after the reconnect.
        waiting = Waiting.NOTHING
        aside.clear()
        duplicatesExpected = false
        askedOnceMore = false
    }

    private companion object {
        /** On a new connection: still `waiting` this long after `resume` means it was lost. */
        const val RESUME_TIMEOUT_MS = 1000L

        /** On a live connection: no replay this long after `resume` means ask again. */
        const val REPLAY_TIMEOUT_MS = 2000L
        const val MAX_ASKS = 2
    }
}
