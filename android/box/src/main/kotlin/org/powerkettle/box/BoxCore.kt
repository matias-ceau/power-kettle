package org.powerkettle.box

private const val U32 = 0xFFFFFFFFL

private fun u32(v: Long): Long = v and U32

/**
 * Run state of the sensor box over a [SampleStore]: starting, stopping, link loss, `resume`,
 * counting lost samples and building IMU packets.
 */
class BoxCore(val store: SampleStore) {
    var streaming = false
        private set
    var waiting = false
        private set
    var runId = 0L
        private set
    var sampleIndex = 0L
        private set
    var dropped = 0L
        private set

    private var seq = 0
    private var loss = false
    private var havePacket = false
    private var packetFirst = 0L
    private var packetN = 0
    private val packetBuf = ShortArray(MAX_PACKET_SAMPLES * 6)

    /** New run: store cleared, sample index 0, seq 0, nothing dropped. */
    fun start(runId: Long) {
        store.clear()
        this.runId = u32(runId)
        streaming = true
        waiting = false
        sampleIndex = 0
        seq = 0
        dropped = 0
        loss = false
        havePacket = false
    }

    /** Stream off, store cleared. runId, sampleIndex and dropped keep their values. */
    fun stop() {
        streaming = false
        waiting = false
        store.clear()
        havePacket = false
    }

    /**
     * Sending restarts at [nextIndex] (at most the next sample index). Samples at or after it
     * that were sent and are no longer held are counted in [dropped] and flagged on the next
     * packet. False and no change when not streaming.
     */
    fun resume(nextIndex: Long): Boolean {
        if (!streaming) return false
        val i = u32(nextIndex)
        store.seek(if (i < sampleIndex) i else sampleIndex)
        collectLost()
        waiting = false
        havePacket = false
        return true
    }

    /** The link dropped: keep sampling, send nothing until resume or start. */
    fun linkLost() {
        if (streaming) waiting = true
    }

    /** [n] frames were lost in the sensor before the next sample. */
    fun skip(n: Int) {
        if (!streaming) return
        sampleIndex = u32(sampleIndex + n)
        dropped = u32(dropped + n)
        loss = true
    }

    /** [n] new samples (rows of 6 values from [offsetRows]), one index each. Ignored when not streaming. */
    fun add(rows: ShortArray, offsetRows: Int, n: Int) {
        if (!streaming) return
        for (i in 0 until n) {
            store.push(sampleIndex, rows, (offsetRows + i) * 6)
            sampleIndex = u32(sampleIndex + 1)
            collectLost()
        }
    }

    /**
     * The next IMU packet, or null: not streaming, waiting, nothing to send, or the samples that
     * came back are fewer than [maxSamples], reach the newest one held and [allowPartial] is false.
     * Does not move the cursor.
     */
    fun nextPacket(maxSamples: Int, allowPartial: Boolean): ByteArray? {
        havePacket = false
        if (!streaming || waiting || maxSamples == 0 || maxSamples > MAX_PACKET_SAMPLES) return null
        val n = store.peek(packetBuf, maxSamples)
        collectLost()
        if (n == 0) return null
        if (n < maxSamples && store.peekAtEnd && !allowPartial) return null
        havePacket = true
        packetFirst = store.peekFirst
        packetN = n
        return encodeImuPacket(seq, packetFirst, if (loss) 1 else 0, packetBuf, 0, n)
    }

    /** The packet of the last [nextPacket] went out: move past it. */
    fun packetSent() {
        if (!havePacket) return
        store.advance(packetFirst, packetN)
        seq = (seq + 1) and 0xFFFF
        loss = false
        havePacket = false
    }

    fun service(): Boolean = if (streaming) store.service() else false

    /** The 16 bytes of the buffer characteristic. */
    fun bufferState(): ByteArray {
        val flags = (if (waiting) 1 else 0) or (if (store.flashActive()) 2 else 0)
        val oldest = if (store.isEmpty()) sampleIndex else store.oldest()
        val backlog = if (streaming) store.backlog() else 0L
        return encodeBufferState(flags, runId, oldest, backlog)
    }

    private fun collectLost() {
        val lost = store.takeLost()
        if (lost > 0) {
            dropped = u32(dropped + lost)
            loss = true
        }
    }
}
