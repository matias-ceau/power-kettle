package org.powerkettle.box

import org.powerkettle.analysis.BufferState
import org.powerkettle.analysis.Command
import org.powerkettle.analysis.REC_IMU
import org.powerkettle.analysis.REC_STATUS
import org.powerkettle.analysis.Status
import org.powerkettle.analysis.decodeBufferState
import org.powerkettle.analysis.decodeImuPacket
import org.powerkettle.analysis.decodeStatus
import org.powerkettle.analysis.encodeCommand

/**
 * The phone's side of the box protocol: the client rules of `docs/hardware/ble-protocol.md`,
 * and the only implementation of them. It remembers the run it records and the next sample
 * index it needs; after a drop it asks the box to `resume` that run, or starts a new one when
 * the run is gone.
 *
 * It learns everything from notifications and reads: a control write gives nothing back. An
 * answer that starts later than asked is asked for once more before the samples between are
 * taken as gone: its first packet may have been lost on the way. With [repairs] it also repairs
 * what goes wrong while connected: it asks for missing samples, keeps aside what arrives until
 * the box goes back to them, and gives the gap up when the box does not; and it starts a new run
 * when the box says the stream has ended.
 *
 * Not thread safe: every call comes from one thread. [nowMs] is a clock that never goes back.
 */
class BoxClient(private val host: Host, private val repairs: Boolean = true, private val nowMs: () -> Long) {
    interface Host {
        /** Writes to the control characteristic, with response. */
        fun writeControl(bytes: ByteArray)

        /**
         * Keeps one record (`REC_IMU` or `REC_STATUS`), in the order of the calls. If it throws,
         * the samples count as not received and the next `resume` asks for them again.
         */
        fun store(type: Int, payload: ByteArray)

        /** The box has begun a new run for this client; its packets follow, from index 0. */
        fun runBegins(runId: Long) {}

        /** Samples `[from, to)` cannot be had from the box; they are never asked for again. */
        fun goneForGood(from: Long, to: Long) {}

        /** The box sent something the protocol rules out. The packet is not stored. */
        fun unexpected(what: String) {}
    }

    private class Aside(val packet: ByteArray, val firstIndex: Long, val n: Int)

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

    /** One past the last sample stored. */
    var nextIndex = 0L

    /** The run being recorded; 0 when there is none yet. */
    var runId = 0L
        private set
    var lastStatus: Status? = null
        private set
    var lastBuffer: BufferState? = null
        private set

    /** `resume` commands written so far. */
    var resumesWritten = 0
        private set

    private var waiting = Waiting.NOTHING
    private var runIdBeforeStart = 0L
    private var askedAtMs = 0L
    private var asked = 0

    /** IMU packets that arrived while waiting for a replay on a live connection, in order. */
    private val aside = ArrayList<Aside>()

    /** End (first index + count) of the last of them. */
    private var lastEnd = 0L

    /** A `resume` was written twice: the box may then send the same samples twice. */
    private var duplicatesExpected = false

    /** An answer started later than asked, and the same `resume` was written once more. */
    private var askedOnceMore = false

    /** Carry on recording a run begun by an earlier process: call before [connected]. */
    fun restore(runId: Long, nextIndex: Long) {
        this.runId = runId
        this.nextIndex = nextIndex
    }

    /**
     * Connected and subscribed; [status] and [buffer] have just been read. Carries on with the
     * run being recorded if the box still has it, else starts a new one.
     */
    fun connected(status: ByteArray, buffer: ByteArray) {
        val s = decodeStatus(status)
        val b = decodeBufferState(buffer)
        lastStatus = s
        lastBuffer = b
        if (s.streaming && runId != 0L && b.runId == runId) {
            writeResume()
            waiting = Waiting.REPLAY_AFTER_RECONNECT
        } else {
            startNewRun(b)
        }
    }

    /**
     * Writes `start`. The new run is known by its run id: the first buffer value that differs
     * from [before], read before the write. Until then IMU packets belong to the old run.
     */
    fun startNewRun(before: BufferState) {
        runIdBeforeStart = before.runId
        runId = 0
        nextIndex = 0
        waiting = Waiting.NEW_RUN
        askedOnceMore = false
        aside.clear()
        writeStart()
    }

    /** What was kept aside is asked for again after the reconnect. */
    fun disconnected() {
        waiting = Waiting.NOTHING
        aside.clear()
        duplicatesExpected = false
        askedOnceMore = false
    }

    private fun send(c: Command) = host.writeControl(encodeCommand(c))

    private fun writeStart() {
        send(Command.Start)
        askedAtMs = nowMs()
    }

    private fun writeResume() {
        send(Command.Resume(nextIndex))
        resumesWritten++
        askedAtMs = nowMs()
    }

    private fun accept(packet: ByteArray, firstIndex: Long, n: Int) {
        host.store(REC_IMU, packet)
        nextIndex = firstIndex + n
    }

    private fun setAside(packet: ByteArray, firstIndex: Long, n: Int) {
        aside.add(Aside(packet, firstIndex, n))
        lastEnd = firstIndex + n
    }

    /**
     * The replay starts with this packet. If it starts later than asked, the same `resume` is
     * written once more (the box may hold the samples: the first packet of its answer may have
     * been lost on the way), and nothing is stored until the second answer. What lies between
     * the index asked for and the second answer is gone.
     */
    private fun replayStarts(packet: ByteArray, firstIndex: Long, n: Int) {
        aside.clear() // the box sends those again
        if (firstIndex < nextIndex) {
            host.unexpected("replay from $firstIndex, asked from $nextIndex")
            lastEnd = firstIndex + n
            return
        }
        if (firstIndex > nextIndex && !askedOnceMore) {
            askedOnceMore = true
            // The connection is live and the box is sending: the second answer is the first
            // packet that goes back.
            waiting = Waiting.REPLAY_WHILE_CONNECTED
            setAside(packet, firstIndex, n)
            asked = 1
            writeResume()
            return
        }
        waiting = Waiting.NOTHING
        askedOnceMore = false
        val from = nextIndex
        accept(packet, firstIndex, n)
        if (firstIndex > from) host.goneForGood(from, firstIndex)
    }

    /** A packet arrives while waiting for the replay on a live connection. */
    private fun whileWaitingForReplay(packet: ByteArray, firstIndex: Long, n: Int) {
        if (firstIndex < lastEnd) {
            // The stream went back: the replay. Packets that were already on their way when
            // the resume was written only go forward.
            replayStarts(packet, firstIndex, n)
            return
        }
        setAside(packet, firstIndex, n)
        if (nowMs() - askedAtMs < REPLAY_TIMEOUT_MS) return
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
        val kept = aside.toList()
        aside.clear()
        val from = nextIndex
        for ((i, p) in kept.withIndex()) {
            accept(p.packet, p.firstIndex, p.n)
            if (i == 0) host.goneForGood(from, p.firstIndex)
        }
    }

    /** An IMU notification. Throws IllegalArgumentException, and changes nothing, if it is malformed. */
    fun onImu(packet: ByteArray) {
        val p = decodeImuPacket(packet)
        when (waiting) {
            // Still the old run.
            Waiting.NEW_RUN -> {}

            // The box sends nothing while it waits, so this packet answers the resume.
            Waiting.REPLAY_AFTER_RECONNECT -> replayStarts(packet, p.firstIndex, p.n)

            Waiting.REPLAY_WHILE_CONNECTED -> whileWaitingForReplay(packet, p.firstIndex, p.n)

            Waiting.NOTHING -> when {
                p.firstIndex == nextIndex -> accept(packet, p.firstIndex, p.n)

                // Samples the phone already has. Never stored: a reader of the file starts a
                // new run where the index goes back.
                p.firstIndex < nextIndex ->
                    if (!duplicatesExpected) host.unexpected("packet from ${p.firstIndex}, already have up to $nextIndex")

                repairs -> {
                    // Samples went missing on the way: ask for them again, and keep what
                    // arrives until the box answers.
                    waiting = Waiting.REPLAY_WHILE_CONNECTED
                    setAside(packet, p.firstIndex, p.n)
                    asked = 1
                    writeResume()
                }

                else -> accept(packet, p.firstIndex, p.n)
            }
        }
    }

    /** A status notification. Throws IllegalArgumentException, and changes nothing, if it is malformed. */
    fun onStatus(status: ByteArray) {
        val s = decodeStatus(status)
        host.store(REC_STATUS, status)
        lastStatus = s
    }

    /** A buffer notification. Throws IllegalArgumentException, and changes nothing, if it is malformed. */
    fun onBuffer(buffer: ByteArray) {
        val b = decodeBufferState(buffer)
        lastBuffer = b
        val stopped = lastStatus?.streaming == false
        when (waiting) {
            Waiting.NEW_RUN -> if (b.runId != runIdBeforeStart) {
                host.runBegins(b.runId)
                runId = b.runId
                waiting = Waiting.NOTHING
                duplicatesExpected = false
            } else if (nowMs() - askedAtMs >= START_TIMEOUT_MS) {
                // Still the run from before: the start was lost.
                writeStart()
            }

            Waiting.REPLAY_AFTER_RECONNECT -> when {
                // The run ended between the read and the resume: nothing to resume.
                stopped || b.runId != runId -> startNewRun(b)

                // The box still waits a second after the resume: the write was lost.
                b.waiting && nowMs() - askedAtMs >= RESUME_TIMEOUT_MS -> {
                    duplicatesExpected = true
                    writeResume()
                }
            }

            // The box ended the stream by itself: without a new run nothing more would come.
            else -> if (repairs && runId != 0L && stopped) startNewRun(b)
        }
    }

    private val Status.streaming: Boolean get() = flags and 1 != 0

    companion object {
        /** After `start`: no new run id this long after means the write was lost. */
        const val START_TIMEOUT_MS = 5000L

        /** On a new connection: still `waiting` this long after `resume` means it was lost. */
        const val RESUME_TIMEOUT_MS = 1000L

        /** On a live connection: no replay this long after `resume` means ask again. */
        const val REPLAY_TIMEOUT_MS = 2000L
        const val MAX_ASKS = 2
    }
}
