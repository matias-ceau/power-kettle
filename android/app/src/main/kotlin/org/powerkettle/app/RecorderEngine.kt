package org.powerkettle.app

import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.put
import org.powerkettle.analysis.Command
import org.powerkettle.analysis.REC_EVENT
import org.powerkettle.analysis.REC_MARKER
import org.powerkettle.analysis.Status
import org.powerkettle.analysis.decodeBufferState
import org.powerkettle.analysis.decodeStatus
import org.powerkettle.analysis.encodeCommand
import org.powerkettle.box.BoxClient
import java.io.IOException

/**
 * Records sessions: keeps the link to the box, feeds [BoxClient], writes what it accepts and
 * says what is missing. No Android in here. Everything runs on one thread; time passes only
 * through [nowMs] (milliseconds of the epoch that never go back) and [tick], to be called a few
 * times a second.
 *
 * A session goes on without a link. When the phone cannot write, the link is closed: the box
 * then buffers as in any drop, and the session goes on from its file, by the way it would after
 * a killed process, as soon as there is room again.
 */
class RecorderEngine(
    private val store: SessionStore,
    private val nowMs: () -> Double,
    private val publish: (RecorderState) -> Unit,
) {
    private class Session(val id: String, val startedMs: Double, val simulated: Boolean, var writer: SessionWriter?) {
        /** Null while nothing can be written. */
        var client: BoxClient? = null
        var progress: Progress? = null
        var lastSyncMs = 0.0
        var linkLostMs: Double? = null
        var stopTappedMs: Double? = null
        var lastMarker: Marker? = null

        /** One past the last sample taken before the stop was asked for (estimated). */
        var stopTarget = 0L

        /** When [writer] failed in a sync, only what was synced before is known to be there. */
        var trustedLength = Long.MAX_VALUE
        var storageRetryMs = 0.0
    }

    private var transport: BoxTransport? = null
    private var link = Link.OFF
    private var linkProblem: String? = null

    /** Callbacks of an earlier attempt or link carry an older number and are ignored. */
    private var generation = 0
    private var attempts = 0
    private var linkSinceMs = 0.0
    private var lastHeardMs = 0.0
    private var retryAtMs = 0.0
    private var status: ByteArray? = null
    private var buffer: ByteArray? = null
    private var lastStatus: Status? = null

    private var session: Session? = null
    private var simulated = false
    private var badPackets = 0
    private var storageProblem: String? = null
    private var message: String? = null
    private var sessionsVersion = 0

    /** A run whose session is finished: when the box still streams it, it is told to stop. */
    private var finishedRunId = 0L

    val activeSessionId: String? get() = session?.id

    // ---- commands ----

    /** Connects to the box behind [to] and keeps the link until [disconnect]. */
    fun connect(to: BoxTransport, simulated: Boolean) {
        if (link != Link.OFF || session != null) return
        message = null
        use(to, simulated)
        attempt()
        update()
    }

    /** Hangs up. Does nothing during a session: that ends with [stop]. */
    fun disconnect() {
        if (session != null) return
        closeLink(Link.OFF, null)
        update()
    }

    fun start() {
        if (session != null) return
        message = null
        val before = buffer
        if (link != Link.CONNECTED || before == null) {
            message = "Not connected to the box"
        } else if (store.usableBytes() < MIN_FREE_TO_START) {
            message = "Not enough free storage to record: free at least ${MIN_FREE_TO_START / 1_000_000} MB"
        } else {
            try {
                val open = store.create(nowMs(), simulated)
                val s = begin(open)
                sessionsVersion++
                s.client?.startNewRun(decodeBufferState(before))
            } catch (e: IOException) {
                message = "Cannot create the recording: ${e.message}"
            }
        }
        update()
    }

    /** Goes on with a session whose process died, on the box behind [to]. */
    fun resume(id: String, to: BoxTransport, simulated: Boolean) {
        if (session != null) return
        message = null
        try {
            val open = store.reopen(id)
            if (link != Link.OFF && transport !== to) closeLink(Link.OFF, null)
            val s = begin(open)
            s.linkLostMs = nowMs()
            sessionsVersion++
            guarded {
                event(Ev.RECOVERED) { put(Ev.TORN_BYTES, open.tornBytes) }
                val st = status
                val b = buffer
                if (link == Link.CONNECTED && st != null && b != null) {
                    s.linkLostMs = null
                    s.client?.connected(st, b)
                } else if (link == Link.OFF) {
                    use(to, simulated)
                    attempt()
                }
            }
        } catch (e: IOException) {
            message = "Cannot continue the recording: ${e.message}"
        }
        update()
    }

    /**
     * Ends the session. With a live link the samples taken before the call are waited for, for
     * a moment; with a backlog or no link the session ends now and says what it misses.
     */
    fun stop() {
        val s = session ?: return
        if (s.stopTappedMs != null) return
        val now = nowMs()
        s.stopTappedMs = now
        s.stopTarget = s.writer?.tally?.indexAt(now) ?: 0
        checkStop()
        update()
    }

    /** Labels this moment of the session with [text]; says so when it cannot be written. */
    fun marker(text: String) {
        val s = session ?: return
        val label = text.trim().take(MARKER_MAX_CHARS)
        if (label.isEmpty()) return
        val now = nowMs()
        guarded { s.writer?.append(REC_MARKER, now, label.toByteArray()) }
        if (s.writer != null) {
            s.lastMarker = Marker(label, now)
            message = null
        } else {
            message = "The marker \"$label\" was not saved: the phone cannot write"
        }
        update()
    }

    /** Closes the session [id] with what it has, unless it is being recorded. */
    fun finishAfterKill(id: String) {
        if (session?.id == id) return
        message = try {
            store.finishAfterKill(id, nowMs())
            null
        } catch (e: IOException) {
            "Cannot finish the recording: ${e.message}"
        }
        sessionsVersion++
        update()
    }

    /** The process is going: hang up and leave an unfinished session as it is. */
    fun release() {
        closeLink(Link.OFF, null)
        try {
            session?.writer?.sync()
        } catch (e: IOException) {
            // it is reopened from what is there
        }
        closeWriter()
        session = null
        update()
    }

    fun tick() {
        val now = nowMs()
        val s = session
        if (s != null && s.writer != null && now - s.lastSyncMs >= SYNC_MS) guarded { sync(s, now) }
        if (s != null && s.writer == null && s.stopTappedMs == null && now >= s.storageRetryMs) retryStorage(s, now)
        when (link) {
            Link.CONNECTED -> if (now - lastHeardMs > SILENCE_MS) linkLost("the box went silent")
            Link.CONNECTING -> if (now - linkSinceMs > ATTEMPT_MS) linkLost("no answer")
            Link.RETRY_WAIT -> if (now >= retryAtMs) attempt()
            Link.OFF -> {}
        }
        checkStop()
        update()
    }

    // ---- link ----

    private fun use(to: BoxTransport, simulated: Boolean) {
        transport = to
        this.simulated = simulated
        attempts = 0
        badPackets = 0
    }

    private fun attempt() {
        val t = transport ?: return
        val g = ++generation
        link = Link.CONNECTING
        linkSinceMs = nowMs()
        t.open(object : BoxTransport.Listener {
            override fun onReady(status: ByteArray, buffer: ByteArray) = ifLive(g) { ready(status, buffer) }
            override fun onImu(packet: ByteArray) = heard(g) { session?.client?.onImu(packet) }
            override fun onStatus(status: ByteArray) = heard(g) {
                showStatus(status)
                session?.client?.onStatus(status)
            }
            override fun onBuffer(buffer: ByteArray) = heard(g) {
                val b = decodeBufferState(buffer)
                this@RecorderEngine.buffer = buffer
                val client = session?.client
                if (client != null) client.onBuffer(buffer)
                else if (session == null && b.runId == finishedRunId && finishedRunId != 0L && lastStatus?.streaming == true) writeStop()
            }
            override fun onClosed(reason: String) = ifLive(g) { linkLost(reason) }
        })
    }

    private fun ifLive(g: Int, work: () -> Unit) {
        if (g == generation) work()
    }

    private fun heard(g: Int, work: () -> Unit) {
        if (g != generation || link != Link.CONNECTED) return
        lastHeardMs = nowMs()
        guarded {
            work()
            checkStop()
        }
    }

    private fun showStatus(bytes: ByteArray) {
        lastStatus = decodeStatus(bytes)
        status = bytes
    }

    private fun ready(st: ByteArray, b: ByteArray) {
        guarded {
            try {
                showStatus(st)
                decodeBufferState(b)
            } catch (e: IllegalArgumentException) {
                linkLost("not a PowerKettle this app understands (${e.message})")
                return@guarded
            }
            buffer = b
            link = Link.CONNECTED
            linkProblem = null
            attempts = 0
            lastHeardMs = nowMs()
            val s = session ?: return@guarded
            if (s.linkLostMs != null) {
                s.linkLostMs = null
                event(Ev.RECONNECT)
            }
            s.client?.connected(st, b)
        }
    }

    private fun linkLost(reason: String) {
        val wasConnected = link == Link.CONNECTED
        attempts++
        val giveUp = session == null && attempts >= IDLE_ATTEMPTS
        closeLink(if (giveUp) Link.OFF else Link.RETRY_WAIT, reason)
        if (wasConnected) guarded { event(Ev.DISCONNECT) }
        retryAtMs = nowMs() + RETRY_MS[minOf(attempts, RETRY_MS.size) - 1]
    }

    private fun closeLink(next: Link, reason: String?) {
        generation++
        transport?.close()
        link = next
        linkProblem = reason
        status = null
        buffer = null
        lastStatus = null
        session?.let {
            it.client?.disconnected()
            if (it.linkLostMs == null) it.linkLostMs = nowMs()
        }
    }

    private fun writeStop() {
        transport?.write(encodeCommand(Command.Stop))
    }

    // ---- session ----

    private fun begin(open: OpenSession): Session {
        val s = Session(open.id, open.startedMs, open.simulated, open.writer)
        session = s
        store.setActive(s.id)
        adopt(s, open)
        return s
    }

    /** Takes the file just opened: the client goes on from what is in it. */
    private fun adopt(s: Session, open: OpenSession) {
        s.writer = open.writer
        s.lastSyncMs = nowMs()
        s.trustedLength = Long.MAX_VALUE
        val tally = open.writer.tally
        s.client = BoxClient(ClientHost(s)) { nowMs().toLong() }.also { it.restore(tally.runId, tally.nextIndex) }
    }

    private inner class ClientHost(private val s: Session) : BoxClient.Host {
        override fun writeControl(bytes: ByteArray) {
            transport?.write(bytes)
        }

        override fun store(type: Int, payload: ByteArray) {
            writer(s).append(type, nowMs(), payload)
        }

        override fun runBegins(runId: Long) {
            val lost = writer(s).tally.notReceivedAt(nowMs())
            event(Ev.RUN) {
                put(Ev.RUN_ID, runId)
                put(Ev.LOST_BEFORE, lost)
            }
        }

        override fun unexpected(what: String) {
            badPackets++
        }
    }

    private fun writer(s: Session): SessionWriter = s.writer ?: throw IOException("the recording is not open")

    private fun event(name: String, fields: JsonObjectBuilder.() -> Unit = {}) {
        session?.writer?.append(REC_EVENT, nowMs(), SessionStore.event(name, fields))
    }

    private fun sync(s: Session, now: Double) {
        val w = s.writer ?: return
        s.lastSyncMs = now
        try {
            w.sync()
        } catch (e: IOException) {
            // What was written since the last sync may be gone although the file still shows it.
            s.trustedLength = w.syncedLength
            throw e
        }
    }

    /** Runs what may write to the file; a failure to write stops the writing, not the session. */
    private fun guarded(work: () -> Unit) {
        try {
            work()
        } catch (e: IOException) {
            storageFailed(e)
        } catch (e: IllegalArgumentException) {
            badPackets++
        }
    }

    private fun storageFailed(e: Exception) {
        val s = session ?: return
        storageProblem = e.message ?: e.toString()
        s.client = null
        closeWriter()
        s.storageRetryMs = nowMs() + STORAGE_RETRY_MS
        // Without a link the box buffers: what cannot be written now is asked for later.
        closeLink(Link.OFF, "waiting for storage")
    }

    private fun closeWriter() {
        val s = session ?: return
        try {
            s.writer?.close()
        } catch (e: IOException) {
            // nothing is buffered in it
        }
        s.writer = null
    }

    private fun retryStorage(s: Session, now: Double) {
        s.storageRetryMs = now + STORAGE_RETRY_MS
        if (store.usableBytes() < MIN_FREE_TO_GO_ON) return
        val problem = storageProblem ?: "unknown"
        try {
            adopt(s, store.reopen(s.id, s.trustedLength))
            event(Ev.STORAGE_ERROR) { put("problem", problem) }
            s.writer?.sync()
        } catch (e: IOException) {
            storageProblem = e.message ?: e.toString()
            s.client = null
            closeWriter()
            return
        }
        storageProblem = null
        attempts = 0
        attempt()
    }

    private fun checkStop() {
        val s = session ?: return
        val tapped = s.stopTappedMs ?: return
        val w = s.writer
        val left = if (w == null) 0 else s.stopTarget - w.tally.nextIndex
        val worthWaiting = w != null && link == Link.CONNECTED && left in 1..DRAIN_MAX_SAMPLES && nowMs() - tapped < DRAIN_MS
        if (!worthWaiting) finish(s, maxOf(0L, left))
    }

    private fun finish(s: Session, lostAtEnd: Long) {
        val w = s.writer
        var problem: String? = storageProblem
        if (w != null) {
            try {
                event(Ev.STOP) { put(Ev.LOST_AT_END, lostAtEnd) }
                w.sync()
                finishedRunId = w.tally.runId
                if (link == Link.CONNECTED) writeStop()
            } catch (e: IOException) {
                problem = e.message ?: e.toString()
            }
        }
        closeWriter()
        session = null
        store.setActive(null) // closed or not: the lifter ended it
        storageProblem = null
        sessionsVersion++
        if (problem == null) store.writeSummary(s.id)
        else message = "The recording is kept but could not be closed ($problem). Free some storage, then finish it from the list."
        if (link != Link.CONNECTED) closeLink(Link.OFF, null)
    }

    // ---- state ----

    private fun update() {
        val now = nowMs()
        val s = session
        val w = s?.writer
        if (s != null && w != null) {
            val t = w.tally
            s.progress = Progress(
                s.id, s.startedMs, s.simulated, t.samples, t.runs, t.gaps, t.missing, t.lostBetweenRuns,
                behind = t.notReceivedAt(now), stopping = s.stopTappedMs != null, lastMarker = s.lastMarker,
            )
        }
        publish(
            RecorderState(
                link, linkProblem, s?.linkLostMs, simulated, lastStatus?.batteryMv, lastStatus?.droppedSamples ?: 0,
                badPackets, s?.progress, storageProblem, message, sessionsVersion,
            ),
        )
    }

    private val Status.streaming: Boolean get() = flags and 1 != 0

    companion object {
        const val SYNC_MS = 1000L

        /** The box reports once a second: this long without a word and the link is dead. */
        const val SILENCE_MS = 5000L

        /** Longer than a scan and a connection attempt together take to fail by themselves. */
        const val ATTEMPT_MS = 50_000L
        val RETRY_MS = longArrayOf(1000, 2000, 4000, 5000)

        /** Without a session the search ends after this many attempts. */
        const val IDLE_ATTEMPTS = 4
        const val STORAGE_RETRY_MS = 2000L

        /** An hour of recording is about 17 MB. */
        const val MIN_FREE_TO_START = 50_000_000L
        const val MIN_FREE_TO_GO_ON = 5_000_000L

        /** How long, and for how many samples, a stop waits for what was taken before it. */
        const val DRAIN_MS = 1500L
        const val DRAIN_MAX_SAMPLES = 800L
        const val MARKER_MAX_CHARS = 200
    }
}
