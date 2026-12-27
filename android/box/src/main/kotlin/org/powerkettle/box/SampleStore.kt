package org.powerkettle.box

private const val U32 = 0xFFFFFFFFL

private fun u32(v: Long): Long = v and U32

/**
 * Holds the samples of one stream in index order and remembers how far they were sent: closed
 * flash sectors (oldest), the staging sector, then the RAM ring (newest). Flash is an in-memory
 * array; [flashErases] and [flashWrites] count the device calls of the firmware store that
 * succeed. A sector for which `sectorWorks` says false cannot be erased. A sample is six shorts; the cursor is a sample index ("sent" = index < cursor).
 *
 * A sent sample is given up only while the ring holds [history] newer sent ones (or when the
 * flash ring is full). It is not counted lost then: it normally arrived. The store remembers
 * which indices went that way (up to [segments] runs of consecutive indices) and counts them
 * lost if the send position is later set back to or below them.
 */
class SampleStore(
    private val ramSamples: Int,
    private val segments: Int,
    private val flashSectors: Int,
    private val sectorSamples: Int,
    private val history: Int,
    private val sectorWorks: (Int) -> Boolean = { true },
) {
    init {
        require(history in 0 until ramSamples) {
            "the history ($history samples) must be smaller than the RAM ring ($ramSamples)"
        }
    }

    var flashErases = 0
    var flashWrites = 0

    // RAM ring
    private val ring = ShortArray(ramSamples * 6)
    private var ringHead = 0
    private var ringCount = 0

    // index runs of the ring's contents (oldest first)
    private val runFirst = LongArray(segments)
    private val runCount = IntArray(segments)
    private var runHead = 0
    private var runN = 0

    private var cursor = 0L
    private var next = 0L
    private var lost = 0L

    // runs [first, end) of sent samples given up and never counted lost, in no order
    private val goneFirst = LongArray(segments)
    private val goneEnd = LongArray(segments)
    private var goneN = 0

    // flash log: closed sectors end just before writeSector, oldest first
    private val flash = ShortArray(flashSectors * sectorSamples * 6)
    private val dirFirst = LongArray(flashSectors)
    private val dirCount = IntArray(flashSectors)
    private var writeSector = 0
    private var closed = 0
    private var writeErased = false
    private var skips = 0 // sectors skipped since the last flush
    private val staging = ShortArray(sectorSamples * 6)
    private var stageFirst = 0L
    private var stageCount = 0

    /** Where the last [peek] started, and whether it reached the newest sample held. */
    var peekFirst = 0L
        private set
    var peekAtEnd = true
        private set

    fun clear() {
        ringHead = 0
        ringCount = 0
        runHead = 0
        runN = 0
        forgetFlashLog()
        goneN = 0
        cursor = 0
        next = 0
        lost = 0
    }

    /** `index` is greater than every index held; [src] holds the sample at [srcOffset] (shorts). */
    fun push(index: Long, src: ShortArray, srcOffset: Int) {
        next = u32(index + 1)
        while (!canAppend(index)) evictOldest()
        if (ringCount == ramSamples) evictOldest()
        val pos = ((ringHead + ringCount) % ramSamples) * 6
        for (k in 0 until 6) ring[pos + k] = src[srcOffset + k]
        ringCount++
        append(index)
    }

    /**
     * The next run of consecutive samples at or after the cursor, from one part of the log only,
     * except that a run continuing from staging into the ring's oldest run is read across that
     * boundary.
     * Copies up to [max] samples into [out] (rows of 6), sets [peekFirst] and [peekAtEnd], and
     * returns the count (0 when nothing is held at or after the cursor).
     */
    fun peek(out: ShortArray, max: Int): Int {
        peekFirst = cursor
        peekAtEnd = true
        for (i in 0 until closed) {
            val sector = closedSector(i)
            val f = dirFirst[sector]
            val c = dirCount[sector]
            val end = u32(f + c)
            if (end <= cursor) continue
            val start = if (cursor > f) cursor else f
            val avail = u32(end - start).toInt()
            val n = if (avail < max) avail else max
            val base = (sector * sectorSamples + u32(start - f).toInt()) * 6
            for (k in 0 until n * 6) out[k] = flash[base + k]
            peekFirst = start
            val newerHeld = i + 1 < closed || stageCount > 0 || runN != 0
            peekAtEnd = !newerHeld && n == avail
            return n
        }
        if (stageCount > 0) {
            val end = u32(stageFirst + stageCount)
            if (end > cursor) {
                val start = if (cursor > stageFirst) cursor else stageFirst
                val avail = u32(end - start).toInt()
                val n = if (avail < max) avail else max
                val off = u32(start - stageFirst).toInt()
                for (k in 0 until n * 6) out[k] = staging[off * 6 + k]
                peekFirst = start
                // A run that continues from staging into the ring is read on into the ring's
                // oldest run (never past it): while the ring is full of unsent samples every
                // push stages one more, and a reader stopping at staging's end would never
                // reach the ring.
                if (n == avail && n < max && runN != 0 && runFirstAt(0) == end) {
                    val ringAvail = runCountAt(0)
                    val m = ringPeekAt(0, out, n, if (ringAvail < max - n) ringAvail else max - n)
                    peekAtEnd = runN == 1 && m == ringAvail
                    return n + m
                }
                peekAtEnd = runN == 0 && n == avail
                return n
            }
        }
        var before = 0
        for (i in 0 until runN) {
            val runF = runFirstAt(i)
            val runC = runCountAt(i)
            val runEnd = u32(runF + runC)
            if (runEnd > cursor) {
                val start = if (cursor > runF) cursor else runF
                val avail = u32(runEnd - start).toInt()
                val n = ringPeekAt(before + u32(start - runF).toInt(), out, 0, if (avail < max) avail else max)
                peekFirst = start
                peekAtEnd = (i + 1 == runN) && n == avail
                return n
            }
            before += runC
        }
        peekFirst = cursor
        return 0
    }

    fun advance(first: Long, n: Int) {
        cursor = u32(first + n)
    }

    /**
     * The send position becomes [index]. Sent samples given up at or after it can no longer
     * arrive: they are counted lost now, and forgotten so that they count once.
     */
    fun seek(index: Long) {
        cursor = u32(index)
        var kept = 0
        for (i in 0 until goneN) {
            val first = goneFirst[i]
            var end = goneEnd[i]
            if (end > cursor) {
                lost = u32(lost + end - (if (first > cursor) first else cursor))
                end = cursor
            }
            if (end > first) {
                goneFirst[kept] = first
                goneEnd[kept] = end
                kept++
            }
        }
        goneN = kept
    }

    fun cursor(): Long = cursor

    fun isEmpty(): Boolean = ringCount == 0

    /** Index of the oldest sample held; the next sample index when nothing is held. */
    fun oldest(): Long {
        if (closed > 0) return dirFirst[closedSector(0)]
        if (stageCount > 0) return stageFirst
        return if (runN == 0) next else runFirstAt(0)
    }

    /** Samples held with index >= cursor. */
    fun backlog(): Long {
        var total = 0L
        for (i in 0 until closed) {
            val d = closedSector(i)
            total += unsent(dirFirst[d], dirCount[d])
        }
        total += unsent(stageFirst, stageCount)
        for (i in 0 until runN) total += unsent(runFirstAt(i), runCountAt(i))
        return u32(total)
    }

    /** The flash log holds samples: a closed sector, or staged samples. */
    fun flashActive(): Boolean = closed > 0 || stageCount > 0

    /**
     * Erases the write sector ahead while the flash log is active; at most one erase per call. A
     * sector that cannot be erased is skipped; after [MAX_SKIPS] of them it stops trying until the
     * next write.
     */
    fun service(): Boolean {
        if (!flashActive() || writeErased || skips >= MAX_SKIPS) return false
        writeErased = flashErase()
        if (!writeErased) skipSector()
        return writeErased
    }

    /** Samples lost since the last call: unsent ones that had to go, and sent ones given up that a later [seek] asked for. */
    fun takeLost(): Long {
        val n = lost
        lost = 0
        return n
    }

    // ---- index runs
    private fun runFirstAt(i: Int) = runFirst[(runHead + i) % segments]
    private fun runCountAt(i: Int) = runCount[(runHead + i) % segments]

    private fun extendsBack(index: Long): Boolean {
        if (runN == 0) return false
        val b = (runHead + runN - 1) % segments
        return u32(runFirst[b] + runCount[b]) == index
    }

    private fun canAppend(index: Long) = extendsBack(index) || runN < segments

    private fun append(index: Long) {
        if (extendsBack(index)) {
            runCount[(runHead + runN - 1) % segments]++
            return
        }
        val p = (runHead + runN) % segments
        runFirst[p] = index
        runCount[p] = 1
        runN++
    }

    private fun consumeRun() {
        if (runN == 0) return
        runFirst[runHead] = u32(runFirst[runHead] + 1)
        runCount[runHead]--
        if (runCount[runHead] == 0) {
            runHead = (runHead + 1) % segments
            runN--
        }
    }

    // ---- ring
    /** Copies up to [max] ring samples from [offset] after the front into [out] from row [outRow]. */
    private fun ringPeekAt(offset: Int, out: ShortArray, outRow: Int, max: Int): Int {
        if (offset >= ringCount) return 0
        val avail = ringCount - offset
        val n = if (avail < max) avail else max
        for (i in 0 until n) {
            val p = ((ringHead + offset + i) % ramSamples) * 6
            for (k in 0 until 6) out[(outRow + i) * 6 + k] = ring[p + k]
        }
        return n
    }

    // ---- flash
    private fun flashErase(): Boolean {
        if (!sectorWorks(writeSector)) return false
        flashErases++
        return true
    }

    private fun flashWrite() {
        flashWrites++
    }

    /** Samples of the run [f, f + c) at or after the cursor. */
    private fun unsent(f: Long, c: Int): Long {
        var sent = 0L
        if (cursor > f) sent = u32(cursor - f)
        if (sent > c) sent = c.toLong()
        return c - sent
    }

    private fun closedSector(i: Int) = (writeSector + flashSectors - closed + i) % flashSectors

    /** Samples in the ring with index below the cursor. */
    private fun sentInRing(): Long {
        var total = 0L
        for (i in 0 until runN) total += runCountAt(i) - unsent(runFirstAt(i), runCountAt(i))
        return total
    }

    /**
     * Removes the ring's oldest sample `e` and decides where it goes:
     * - `e` is sent and the ring still holds [history] sent samples without it: `e` is discarded,
     *   and with it the whole flash log if it is active (it only holds older samples, all sent);
     * - otherwise `e` is staged for flash. That covers every unsent sample, and also a sent one
     *   the ring cannot spare: while the cursor stands still (a drop) the newest sent samples
     *   may never have arrived, so they are kept like unsent ones.
     */
    private fun evictOldest() {
        val e = if (runN > 0) runFirst[runHead] else 0L
        val pos = ringHead * 6
        val s = ShortArray(6) { ring[pos + it] }
        if (ringCount > 0) {
            ringHead = (ringHead + 1) % ramSamples
            ringCount--
        }
        consumeRun()
        val sent = e < cursor
        if (sent && sentInRing() >= history) {
            if (flashActive()) {
                for (i in 0 until closed) {
                    val d = closedSector(i)
                    noteSentGone(dirFirst[d], dirCount[d])
                }
                noteSentGone(stageFirst, stageCount)
                forgetFlashLog()
            }
            noteGone(e, 1)
            return
        }
        stage(e, s)
    }

    /** The samples [f, f + c) are given up: remembers the sent ones among them. */
    private fun noteSentGone(f: Long, c: Int) = noteGone(f, (c - unsent(f, c)).toInt())

    /**
     * Remembers that the sent samples [first, first + count) were given up. The runs are kept
     * joined: a run that touches another becomes part of it. When there are more than
     * [segments] runs, the one with the lowest indices is dropped (those samples are then taken
     * as received).
     */
    private fun noteGone(first: Long, count: Int) {
        if (count == 0) return
        val end = u32(first + count)
        var before = goneN // run that ends at `first`
        var after = goneN // run that starts at `end`
        for (i in 0 until goneN) {
            if (goneEnd[i] == first) before = i
            if (goneFirst[i] == end) after = i
        }
        if (before < goneN && after < goneN) {
            goneEnd[before] = goneEnd[after]
            goneN--
            goneFirst[after] = goneFirst[goneN]
            goneEnd[after] = goneEnd[goneN]
            return
        }
        if (before < goneN) {
            goneEnd[before] = end
            return
        }
        if (after < goneN) {
            goneFirst[after] = first
            return
        }
        var slot = goneN
        if (goneN == segments) {
            slot = 0
            for (i in 1 until segments) if (goneFirst[i] < goneFirst[slot]) slot = i
            if (first < goneFirst[slot]) return // the new run is the lowest itself
        } else {
            goneN++
        }
        goneFirst[slot] = first
        goneEnd[slot] = end
    }

    private fun stage(e: Long, s: ShortArray) {
        val continues = e == u32(stageFirst + stageCount)
        if (stageCount > 0 && (!continues || stageCount == sectorSamples)) flush()
        if (stageCount == 0) stageFirst = e
        for (k in 0 until 6) staging[stageCount * 6 + k] = s[k]
        stageCount++
        if (stageCount == sectorSamples) flush()
    }

    /**
     * Writes the staged samples to the write sector and closes it. A sector that fails is skipped
     * and the next one is tried, until [MAX_SKIPS] were skipped since the last flush (one is always
     * tried); then the staged samples are given up.
     */
    private fun flush() {
        var ok: Boolean
        do {
            ok = writeErased || flashErase()
            writeErased = false
            if (ok) {
                for (k in 0 until stageCount * 6) flash[writeSector * sectorSamples * 6 + k] = staging[k]
                flashWrite()
                closeSector(stageFirst, stageCount)
            } else {
                skipSector()
            }
        } while (!ok && skips < MAX_SKIPS)
        if (!ok) {
            lost = u32(lost + unsent(stageFirst, stageCount))
            noteSentGone(stageFirst, stageCount)
        }
        stageCount = 0
        skips = 0
    }

    /** The write sector does not work now: the writer goes on to the next one. */
    private fun skipSector() {
        skips++
        closeSector(0, 0)
    }

    /**
     * Closes the write sector ([count] 0: skipped). When all sectors are then closed the oldest is
     * forgotten. Skipped sectors are not kept as the oldest: closed sector 0 always holds samples.
     */
    private fun closeSector(first: Long, count: Int) {
        dirFirst[writeSector] = first
        dirCount[writeSector] = count
        writeSector = (writeSector + 1) % flashSectors
        closed++
        if (closed == flashSectors) {
            val o = closedSector(0)
            lost = u32(lost + unsent(dirFirst[o], dirCount[o]))
            noteSentGone(dirFirst[o], dirCount[o])
            closed--
        }
        while (closed > 0 && dirCount[closedSector(0)] == 0) closed--
    }

    /** Drops every closed sector and the staged samples; the write position is kept. */
    private fun forgetFlashLog() {
        closed = 0
        stageCount = 0
    }

    private companion object {
        /** Sectors skipped between two writes: as `kMaxSkips` in the firmware. */
        const val MAX_SKIPS = 2
    }
}
