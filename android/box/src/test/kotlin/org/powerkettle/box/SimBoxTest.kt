package org.powerkettle.box

import org.powerkettle.analysis.Command
import org.powerkettle.analysis.REC_IMU
import org.powerkettle.analysis.Run
import org.powerkettle.analysis.decodeBufferState
import org.powerkettle.analysis.decodeImuPacket
import org.powerkettle.analysis.decodeStatus
import org.powerkettle.analysis.encodeCommand
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail

class SimBoxTest {
    private val rows = 400_000

    /** How far the phone may be behind the box's newest sample: one packet plus 50 ms at 400 Hz. */
    private val maxBehind = 40L

    /** Rows whose values say where they come from: raw[r * 6 + k] = (r * 6 + k) % 30000. */
    private val source = Run(
        sampleIndex = LongArray(rows) { it.toLong() },
        raw = ShortArray(rows * 6) { (it % 30000).toShort() },
        gaps = emptyList(),
        statuses = emptyList(),
        rateHz = 400.0,
        accRangeG = 16,
        gyroRangeDps = 2000,
    )

    /** Every sample of [run] with index i equals source row [offset] + i. */
    private fun assertRowsMatch(run: Run, source: Run, offset: Long) {
        for (j in 0 until run.n) {
            val row = (offset + run.sampleIndex[j]).toInt()
            for (k in 0 until 6) {
                if (run.raw[j * 6 + k] != source.raw[row * 6 + k]) {
                    fail("sample ${run.sampleIndex[j]} differs from source row $row")
                }
            }
        }
    }

    private fun gapTotal(run: Run): Long = run.gaps.sumOf { (last, next) -> next - last - 1 }

    private fun status(box: SimBox) = decodeStatus(box.readStatus())
    private fun buffer(box: SimBox) = decodeBufferState(box.readBuffer())

    private fun assertStreaming(box: SimBox) = assertEquals(1, status(box).flags and 1, "streaming")

    /**
     * [run] is the phone's current run and it is complete to its end: it starts at index 0, every
     * index up to the phone's next one arrived or is an explicit gap, the box is still streaming,
     * and the phone is behind the box's newest sample by at most one packet plus 50 ms.
     * (Gaps only show between packets that arrived: samples that never come are invisible to them.)
     */
    private fun assertReachesEnd(run: Run, box: SimBox, phone: TestPhone) {
        assertEquals(0L, run.sampleIndex[0], "first index")
        assertEquals(phone.nextIndex, run.sampleIndex.last() + 1, "last index")
        assertEquals(phone.nextIndex, run.n + gapTotal(run), "samples and gaps")
        assertStreaming(box)
        val behind = status(box).sampleIndex - phone.nextIndex
        assertTrue(behind in 0..maxBehind, "phone is $behind samples behind the box")
    }

    /** One run, no gaps, every sample from the source row of its index, up to the box's newest. */
    private fun assertOneCleanRun(box: SimBox, phone: TestPhone): Run {
        val runs = phone.recording().runs
        assertEquals(1, runs.size, "runs")
        val run = runs[0]
        assertEquals(emptyList(), run.gaps, "gaps")
        assertRowsMatch(run, source, 0)
        assertReachesEnd(run, box, phone)
        return run
    }

    /** Advances in 1 s steps until the backlog is under 100; returns the steps taken (at most [limit] + 1). */
    private fun catchUp(box: SimBox, limit: Int): Int {
        var steps = 0
        do {
            box.advance(1000)
            steps++
            // backlog is 0 when not streaming: a stopped stream must not count as caught up
            assertStreaming(box)
        } while (buffer(box).backlog >= 100 && steps <= limit)
        return steps
    }

    /**
     * Once caught up the box stays caught up and leaves the flash alone: over the next 30 s the
     * backlog stays under 100, and by the end no buffer notification has the flash bit and the
     * flash is no longer written.
     */
    private fun assertStaysCaughtUp(box: SimBox, phone: TestPhone) {
        repeat(30) {
            box.advance(1000)
            assertStreaming(box)
            assertTrue(buffer(box).backlog < 100, "backlog ${buffer(box).backlog}")
        }
        val writes = box.flashWrites
        val seen = phone.buffers.size
        box.advance(10_000)
        assertTrue(phone.buffers.size > seen)
        assertTrue(phone.buffers.drop(seen).none { it.flashActive }, "flash bit still set")
        assertEquals(writes, box.flashWrites, "flash still written")
    }

    @Test
    fun liveStreamIsOneRunWithoutGaps() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(60_000)
        val run = assertOneCleanRun(box, phone)
        assertTrue(abs(run.n - 24_000) <= 19, "samples ${run.n}")
        assertEquals(0, box.flashErases)
        assertTrue(run.rateEstimated)
        assertEquals(400.0, run.rateHz, 0.01)
    }

    /**
     * The link dies before the box knows: its next [packets] IMU packets are sent but never
     * arrive, and then it sees the drop.
     */
    private fun uncleanDrop(box: SimBox, packets: Int) {
        box.disconnectAfterLosing(packets)
        var waited = 0
        while (box.connected && waited < 1000) {
            box.advance(5)
            waited += 5
        }
        assertFalse(box.connected)
    }

    @Test
    fun shortDropNeverTouchesFlash() {
        // Flash starts once the unsent samples exceed the ring less the history: 10 s.
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(30_000)
        box.disconnect()
        box.advance(5000)
        phone.sync()
        box.advance(30_000)
        assertOneCleanRun(box, phone)
        assertEquals(0, box.flashWrites)
        assertTrue(phone.buffers.none { it.flashActive })
    }

    @Test
    fun fifteenSecondDropWritesFlashAndLosesNothing() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(30_000)
        box.disconnect()
        box.advance(15_000)
        assertTrue(box.flashWrites > 0, "the sent history did not go to flash")
        assertTrue(buffer(box).flashActive)
        phone.sync()
        box.advance(30_000)
        assertOneCleanRun(box, phone)
        assertEquals(0L, status(box).droppedSamples)
    }

    /** Ten packets are in the air when the link drops; the phone is back after [dropMs]. */
    private fun packetsInTheAirThenDrop(dropMs: Long) {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(30_000)
        uncleanDrop(box, 10)
        val missing = status(box).sampleIndex - phone.nextIndex
        assertTrue(missing >= 190, "only $missing samples were in the air")
        box.advance(dropMs)
        phone.sync()
        assertTrue(catchUp(box, 150) <= 150, "not caught up after a drop of $dropMs ms")
        box.advance(5000)
        assertOneCleanRun(box, phone)
        assertEquals(0L, status(box).droppedSamples, "dropped after a drop of $dropMs ms")
    }

    @Test
    fun packetsInTheAirSurviveADrop() {
        packetsInTheAirThenDrop(21_000)
        packetsInTheAirThenDrop(60_000)
        packetsInTheAirThenDrop(480_000)
    }

    @Test
    fun oneMinuteDropLosesNothing() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(30_000)
        box.disconnect()
        box.advance(60_000)
        phone.sync()
        box.advance(60_000)
        assertOneCleanRun(box, phone)
        assertTrue(box.flashWrites > 0)
        assertTrue(catchUp(box, 60) <= 60, "not caught up")
        assertStaysCaughtUp(box, phone)
        assertOneCleanRun(box, phone)
    }

    @Test
    fun eightMinuteDropLosesNothingAndCatchesUpWithinTwoMinutes() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(30_000)
        box.disconnect()
        box.advance(480_000)
        phone.sync()
        val steps = catchUp(box, 120)
        assertTrue(steps <= 120, "caught up after $steps s")
        assertEquals(0L, status(box).droppedSamples)
        assertStaysCaughtUp(box, phone)
        assertOneCleanRun(box, phone)
        assertEquals(0L, status(box).droppedSamples)
    }

    @Test
    fun twelveMinuteDropShowsOneExplicitGap() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(30_000)
        val dropFrom = phone.nextIndex
        box.disconnect()
        box.advance(720_000)
        val dropTo = status(box).sampleIndex
        phone.sync()
        box.advance(180_000)
        val runs = phone.recording().runs
        assertEquals(1, runs.size)
        val run = runs[0]
        // The sector being sent when the full flash ring overwrites it makes a second, adjacent gap.
        assertTrue(run.gaps.size in 1..2, "gaps ${run.gaps}")
        assertEquals(status(box).droppedSamples, gapTotal(run))
        assertRowsMatch(run, source, 0)
        val arrived = run.sampleIndex.count { it in dropFrom until dropTo }
        assertTrue(arrived >= 228_000, "arrived $arrived of the drop")
        assertReachesEnd(run, box, phone)
    }

    private fun rewind(forget: Int) {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(60_000)
        // The phone lost its last samples (not yet saved when the app died, say).
        val cut = phone.nextIndex - forget
        val lost = phone.records.filter { it.type == REC_IMU && decodeImuPacket(it.payload).firstIndex >= cut }
        phone.nextIndex = decodeImuPacket(lost.first().payload).firstIndex
        phone.records.removeAll(lost)
        box.disconnect()
        phone.sync()
        box.advance(10_000)
        assertOneCleanRun(box, phone)
    }

    @Test
    fun rewindAfterThePhoneLostItsLastSeconds() {
        rewind(800)
        rewind(4000)
    }

    @Test
    fun rewindBeyondWhatTheBoxHoldsIsCounted() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(60_000)
        // The phone lost its last 30 s; the box holds the last 20 s, all of it sent.
        val cut = phone.nextIndex - 12_000
        val lost = phone.records.filter { it.type == REC_IMU && decodeImuPacket(it.payload).firstIndex >= cut }
        val from = decodeImuPacket(lost.first().payload).firstIndex
        phone.nextIndex = from
        phone.records.removeAll(lost)
        box.disconnect()
        assertEquals(0L, status(box).droppedSamples)
        phone.sync()
        box.advance(10_000)
        val runs = phone.recording().runs
        assertEquals(1, runs.size)
        val run = runs[0]
        assertEquals(1, run.gaps.size, "gaps ${run.gaps}")
        assertEquals(from - 1, run.gaps[0].first)
        assertTrue(gapTotal(run) in 3900L..4100L, "gap of ${gapTotal(run)}")
        assertEquals(gapTotal(run), status(box).droppedSamples)
        assertRowsMatch(run, source, 0)
        assertReachesEnd(run, box, phone)
    }

    @Test
    fun packetsLostInTheAirAreRecoveredByResume() {
        // Lost just before the link drops (the phone records whatever arrives after a loss, so
        // the drop follows the lost packets at once): resume asks for them again.
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(20_000)
        uncleanDrop(box, 5)
        phone.sync()
        box.advance(10_000)
        assertOneCleanRun(box, phone)

        // Lost while the link stays up: the phone sees the jump and asks again.
        val box2 = SimBox(source)
        val healer = TestPhone(box2, healGaps = true)
        healer.sync()
        box2.advance(20_000)
        box2.dropNotifications = 5
        box2.advance(1000)
        assertEquals(0, box2.dropNotifications)
        box2.advance(10_000)
        assertOneCleanRun(box2, healer)
    }

    @Test
    fun repeatedDropsDuringCatchUp() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(30_000)
        box.disconnect()
        box.advance(120_000)
        repeat(5) {
            phone.sync()
            box.advance(5000)
            box.disconnect()
            box.advance(3000)
        }
        phone.sync()
        box.advance(120_000)
        assertOneCleanRun(box, phone)
    }

    @Test
    fun startWhileWaitingBeginsNewRun() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(30_000)
        box.disconnect()
        box.advance(20_000)
        val oldRun = phone.runId
        phone.startNewRun()
        box.advance(5)
        val b = buffer(box)
        assertNotEquals(oldRun, b.runId)
        assertEquals(phone.runId, b.runId)
        assertTrue(b.backlog < 100, "backlog ${b.backlog}")
        val before = phone.records.size
        box.advance(1000)
        val next = phone.records.drop(before).first { it.type == REC_IMU }
        assertEquals(0L, decodeImuPacket(next.payload).firstIndex)
        val runs = phone.recording().runs
        assertEquals(2, runs.size)
        assertEquals(emptyList(), runs[1].gaps)
        assertRowsMatch(runs[1], source, box.runStartRow)
        assertReachesEnd(runs[1], box, phone)
    }

    @Test
    fun restartMidSessionGivesSecondRun() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(30_000)
        box.restart()
        assertFalse(box.connected)
        box.advance(5000)
        assertEquals(0, status(box).flags and 1)
        assertEquals(0L, buffer(box).runId)
        phone.sync()
        box.advance(30_000)
        val runs = phone.recording().runs
        assertEquals(2, runs.size)
        assertTrue(box.runStartRow in 13_900L..14_100L, "runStartRow ${box.runStartRow}")
        assertRowsMatch(runs[0], source, 0)
        assertRowsMatch(runs[1], source, box.runStartRow)
        assertEquals(emptyList(), runs[1].gaps)
        assertReachesEnd(runs[1], box, phone)
    }

    @Test
    fun abandonedStreamStops() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(10_000)
        box.disconnect()
        box.advance(31 * 60_000L)
        assertEquals(0, status(box).flags and 1)
        assertEquals(0L, buffer(box).backlog)
        val oldRun = phone.runId
        phone.sync()
        box.advance(1000)
        assertNotEquals(oldRun, phone.runId)
        assertEquals(buffer(box).runId, phone.runId)
        val runs = phone.recording().runs
        assertEquals(2, runs.size)
        assertEquals(emptyList(), runs[1].gaps)
        assertReachesEnd(runs[1], box, phone)
    }

    @Test
    fun silentClientDoesNotKeepAStreamAlive() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(10_000)
        box.disconnect()
        box.advance(10 * 60_000L)
        val silent = TestPhone(box)
        silent.connect()
        box.advance(21 * 60_000L)
        assertTrue(silent.buffers.first().waiting)
        assertEquals(0, silent.lastStatus!!.flags and 1)
        assertTrue(silent.records.none { it.type == REC_IMU })
    }

    @Test
    fun sensorLossIsAnExplicitGap() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(10_000)
        box.sensorLoss(50)
        box.advance(10_000)
        val runs = phone.recording().runs
        assertEquals(1, runs.size)
        assertEquals(1, runs[0].gaps.size)
        assertEquals(50L, gapTotal(runs[0]))
        assertEquals(50L, status(box).droppedSamples)
        assertRowsMatch(runs[0], source, 0)
        assertReachesEnd(runs[0], box, phone)
    }

    @Test
    fun aGapThatCannotBeHealedIsAcceptedAndThePhoneFollowsAgain() {
        val box = SimBox(source)
        val phone = TestPhone(box, healGaps = true)
        phone.sync()
        box.advance(10_000)
        box.sensorLoss(50)
        box.advance(30_000)
        val runs = phone.recording().runs
        assertEquals(1, runs.size)
        assertEquals(1, runs[0].gaps.size, "gaps ${runs[0].gaps}")
        assertEquals(50L, gapTotal(runs[0]))
        assertEquals(50L, status(box).droppedSamples)
        val (from, to) = phone.goneForGood.single()
        assertEquals(from - 1 to to, runs[0].gaps[0])
        // asked twice; both times the box answered from the far side of the hole
        assertEquals(2, phone.resumesWritten)
        assertRowsMatch(runs[0], source, 0)
        assertReachesEnd(runs[0], box, phone)
    }

    @Test
    fun anAnswerWhoseFirstPacketIsLostAfterAReconnectIsAskedForAgain() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(20_000)
        box.disconnect()
        box.advance(3000)
        phone.sync()
        // The first packet of the answer never arrives: the answer seems to start too late.
        box.dropNotifications = 1
        box.advance(10_000)
        assertEquals(0, box.dropNotifications)
        assertEquals(emptyList(), phone.goneForGood)
        assertEquals(2, phone.resumesWritten)
        assertOneCleanRun(box, phone)
        assertEquals(0L, status(box).droppedSamples)
    }

    @Test
    fun anAnswerWhoseFirstPacketIsLostOnALiveLinkIsAskedForAgain() {
        val box = SimBox(source)
        val phone = TestPhone(box, healGaps = true)
        phone.sync()
        box.advance(20_000)
        box.dropNotifications = 1
        var waited = 0
        while (phone.resumesWritten < 1 && waited < 2000) {
            box.advance(5)
            waited += 5
        }
        assertEquals(1, phone.resumesWritten)
        // The first packet of the answer is lost on the way too.
        box.dropNotifications = 1
        box.advance(10_000)
        assertEquals(0, box.dropNotifications)
        assertEquals(emptyList(), phone.goneForGood)
        assertEquals(2, phone.resumesWritten)
        assertOneCleanRun(box, phone)
        assertEquals(0L, status(box).droppedSamples)
    }

    @Test
    fun aDropLongerThanTheBufferIsCountedAndThePhoneFollowsAgain() {
        val box = SimBox(source)
        val phone = TestPhone(box, healGaps = true)
        phone.sync()
        box.advance(30_000)
        uncleanDrop(box, 10)
        box.advance(720_000)
        phone.sync()
        box.advance(180_000)
        val runs = phone.recording().runs
        assertEquals(1, runs.size)
        val run = runs[0]
        assertTrue(run.gaps.isNotEmpty())
        // Everything the phone did not get is counted, the packets in the air at the drop too.
        assertEquals(status(box).droppedSamples, gapTotal(run))
        assertEquals(gapTotal(run), phone.goneForGood.sumOf { (from, to) -> to - from })
        assertRowsMatch(run, source, 0)
        assertReachesEnd(run, box, phone)
    }

    @Test
    fun aNewRunIsKnownByItsChangedRunId() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(10_000)
        val oldRun = phone.runId
        assertNotEquals(0L, oldRun)
        val before = phone.records.count { it.type == REC_IMU }
        // The start never arrives: the buffer notifications that follow still carry the old
        // run, and its packets keep coming. None of that is the new run.
        box.dropControlWrites = 1
        phone.startNewRun()
        box.advance(3000)
        assertEquals(oldRun, buffer(box).runId)
        assertTrue(phone.buffers.takeLast(3).all { it.runId == oldRun })
        assertEquals(0L, phone.runId)
        assertEquals(before, phone.records.count { it.type == REC_IMU })
        // This one arrives.
        phone.startNewRun()
        box.advance(2000)
        assertNotEquals(oldRun, phone.runId)
        assertEquals(buffer(box).runId, phone.runId)
        val runs = phone.recording().runs
        assertEquals(2, runs.size)
        assertEquals(emptyList(), runs[1].gaps)
        assertRowsMatch(runs[1], source, box.runStartRow)
        assertReachesEnd(runs[1], box, phone)
    }

    @Test
    fun aControlWriteTakesEffectAtTheNextTick() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.connect()
        box.writeControl(byteArrayOf(1))
        assertEquals(0, status(box).flags and 1)
        assertEquals(0L, buffer(box).runId)
        assertTrue(phone.buffers.isEmpty())
        assertEquals(null, phone.lastStatus)
        box.advance(5)
        assertStreaming(box)
        assertEquals(1, phone.buffers.size)
        assertEquals(buffer(box).runId, phone.buffers[0].runId)
        assertEquals(1, phone.lastStatus!!.flags and 1)
    }

    @Test
    fun aLostResumeIsWrittenAgain() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(30_000)
        box.disconnect()
        box.advance(20_000)
        box.dropControlWrites = 1
        phone.sync()
        box.advance(900)
        assertEquals(1, phone.resumesWritten)
        assertTrue(buffer(box).waiting)
        box.advance(30_000)
        assertEquals(2, phone.resumesWritten)
        assertFalse(buffer(box).waiting)
        assertOneCleanRun(box, phone)
    }

    @Test
    fun aWriteFromAConnectionThatIsGoneIsDropped() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(10_000)
        box.disconnect()
        box.advance(5000)
        // The resume is written, and the link drops before the box gets to it.
        phone.sync()
        box.disconnect()
        // Somebody else connects and says nothing: the stream must not be sent to them.
        val silent = TestPhone(box)
        silent.connect()
        box.advance(5000)
        assertTrue(buffer(box).waiting)
        assertTrue(silent.records.none { it.type == REC_IMU })
        box.disconnect()
        phone.sync()
        box.advance(10_000)
        assertOneCleanRun(box, phone)
    }

    @Test
    fun everyPacketOnTheWireHasItsOwnSeq() {
        val box = SimBox(source)
        val phone = TestPhone(box, healGaps = true)
        phone.sync()
        box.advance(20_000)
        box.dropNotifications = 3
        box.advance(10_000)
        assertEquals(0, box.dropNotifications)
        assertTrue(phone.resumesWritten >= 1)
        phone.arrivedSeqs.zipWithNext { a, b ->
            assertTrue(((b - a) and 0xFFFF) in 1..4, "seq $a is followed by $b")
        }
        assertOneCleanRun(box, phone)
    }

    @Test
    fun aGapDuringCatchUpIsHealedWhilePacketsAreOnTheirWay() {
        val box = SimBox(source)
        val phone = TestPhone(box, healGaps = true)
        phone.sync()
        box.advance(30_000)
        box.disconnect()
        box.advance(60_000)
        // Three packets a tick: when the phone sees the gap and asks, more packets of the
        // old sequence are already on their way and arrive before the replay.
        box.packetsPerSecond = 600
        phone.sync()
        box.advance(1000)
        assertTrue(buffer(box).backlog > 10_000, "backlog ${buffer(box).backlog}")
        box.dropNotifications = 1
        box.advance(30_000)
        assertEquals(1, phone.resumesWritten - 1, "one resume for the reconnect, one for the gap")
        assertEquals(emptyList(), phone.goneForGood)
        assertOneCleanRun(box, phone)
        assertEquals(0L, status(box).droppedSamples)
    }

    @Test
    fun aLostResumeForAGapIsWrittenAgain() {
        val box = SimBox(source)
        val phone = TestPhone(box, healGaps = true)
        phone.sync()
        box.advance(20_000)
        box.dropNotifications = 1
        box.dropControlWrites = 1
        box.advance(1900)
        assertEquals(1, phone.resumesWritten)
        box.advance(10_000)
        // asked again after two seconds, and the box went back
        assertEquals(2, phone.resumesWritten)
        assertEquals(emptyList(), phone.goneForGood)
        assertOneCleanRun(box, phone)
    }

    @Test
    fun aGapIsGivenUpWhenTheBoxNeverGoesBack() {
        val box = SimBox(source)
        val phone = TestPhone(box, healGaps = true)
        phone.sync()
        box.advance(20_000)
        // One packet is lost, and both requests for it too.
        box.dropNotifications = 1
        box.dropControlWrites = 2
        box.advance(30_000)
        assertEquals(2, phone.resumesWritten)
        val runs = phone.recording().runs
        assertEquals(1, runs.size)
        // The lost packet is the only thing missing: what arrived while asking was kept.
        assertEquals(1, runs[0].gaps.size, "gaps ${runs[0].gaps}")
        assertTrue(gapTotal(runs[0]) in 1L..19L, "gap of ${gapTotal(runs[0])}")
        val (from, to) = phone.goneForGood.single()
        assertEquals(from - 1 to to, runs[0].gaps[0])
        assertRowsMatch(runs[0], source, 0)
        assertReachesEnd(runs[0], box, phone)
    }

    private fun waitingBox(): Pair<SimBox, TestPhone> {
        val box = SimBox(source, SimBoxConfig(abandonMs = 120_000))
        val phone = TestPhone(box)
        phone.sync()
        box.advance(10_000)
        box.disconnect()
        box.advance(80_000)
        // Somebody connects, says nothing and goes: a second link loss while waiting.
        TestPhone(box).connect()
        box.advance(1000)
        box.disconnect()
        return box to phone
    }

    @Test
    fun anotherDropWhileWaitingDoesNotRestartTheCountdown() {
        val (box, phone) = waitingBox()
        box.advance(38_000) // 119 s after the first drop
        assertStreaming(box)
        assertTrue(buffer(box).waiting)
        // still resumable just before the time is up
        phone.sync()
        assertTrue(catchUp(box, 60) <= 60, "not caught up")
        box.advance(5000)
        assertOneCleanRun(box, phone)

        val (late, _) = waitingBox()
        late.advance(40_000) // 121 s after the first drop
        assertEquals(0, status(late).flags and 1)
        assertFalse(buffer(late).waiting)
    }

    @Test
    fun setConfigStopsTheStream() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync()
        box.advance(5000)
        assertStreaming(box)
        val seen = phone.buffers.size
        box.writeControl(encodeCommand(Command.SetConfig(200, 8, 500)))
        box.advance(5)
        assertEquals(0, status(box).flags and 1)
        assertEquals(0L, buffer(box).backlog)
        // answered at once, not at the next full second
        assertEquals(seen + 1, phone.buffers.size)
        assertEquals(0, phone.lastStatus!!.flags and 1)
        val imu = phone.records.count { it.type == REC_IMU }
        box.advance(5000)
        assertEquals(imu, phone.records.count { it.type == REC_IMU })
    }

    @Test
    fun invalidBytesAreIgnoredButAnswered() {
        // no notifications by the clock, so that each one seen answers a write
        val box = SimBox(source, SimBoxConfig(statusPeriodMs = 3_600_000))
        val phone = TestPhone(box)
        phone.sync()
        box.advance(5000)
        for (bytes in listOf(byteArrayOf(9), byteArrayOf(), byteArrayOf(5, 0, 0), byteArrayOf(1, 1), byteArrayOf(3, 0x2c, 1, 16, 0xd0.toByte(), 7))) {
            val seen = phone.buffers.size
            val runId = buffer(box).runId
            box.advance(100)
            assertEquals(seen, phone.buffers.size, "a notification without a command")
            box.writeControl(bytes)
            box.advance(5)
            assertEquals(seen + 1, phone.buffers.size, "no answer to ${bytes.toList()}")
            assertStreaming(box)
            assertEquals(runId, buffer(box).runId)
        }
        box.advance(5000)
        assertOneCleanRun(box, phone)
    }

    @Test
    fun parseControlReadsEachCommand() {
        assertEquals(Command.Start, parseControl(byteArrayOf(1)))
        assertEquals(Command.Stop, parseControl(byteArrayOf(2)))
        assertEquals(Command.Ping, parseControl(byteArrayOf(4)))
        assertEquals(Command.Resume(1000), parseControl(byteArrayOf(5, 0xe8.toByte(), 3, 0, 0)))
        assertEquals(Command.Resume(0xFFFFFFFFL), parseControl(byteArrayOf(5, -1, -1, -1, -1)))
        // 400 Hz, 16 g, 2000 dps
        assertEquals(Command.SetConfig(400, 16, 2000), parseControl(byteArrayOf(3, 0x90.toByte(), 1, 16, 0xd0.toByte(), 7)))
        assertEquals(Command.SetConfig(100, 2, 125), parseControl(byteArrayOf(3, 100, 0, 2, 125, 0)))
        assertEquals(Command.SetConfig(800, 8, 1000), parseControl(byteArrayOf(3, 0x20, 3, 8, 0xe8.toByte(), 3)))
        // what encodeCommand writes is read back
        for (c in listOf(Command.Start, Command.Stop, Command.Ping, Command.Resume(123_456), Command.SetConfig(200, 4, 250))) {
            assertEquals(c, parseControl(encodeCommand(c)))
        }
    }

    @Test
    fun parseControlRejectsWrongLengthsAndValues() {
        assertEquals(null, parseControl(byteArrayOf()))
        for (op in listOf(1, 2, 4)) {
            assertEquals(null, parseControl(byteArrayOf(op.toByte(), 0)), "op $op with a second byte")
        }
        assertEquals(null, parseControl(byteArrayOf(5)))
        assertEquals(null, parseControl(byteArrayOf(5, 0, 0, 0)))
        assertEquals(null, parseControl(byteArrayOf(5, 0, 0, 0, 0, 0)))
        assertEquals(null, parseControl(byteArrayOf(3, 0x90.toByte(), 1, 16, 0xd0.toByte())))
        assertEquals(null, parseControl(byteArrayOf(3, 0x90.toByte(), 1, 16, 0xd0.toByte(), 7, 0)))
        // 300 Hz, 3 g and 100 dps do not exist
        assertEquals(null, parseControl(byteArrayOf(3, 0x2c, 1, 16, 0xd0.toByte(), 7)))
        assertEquals(null, parseControl(byteArrayOf(3, 0x90.toByte(), 1, 3, 0xd0.toByte(), 7)))
        assertEquals(null, parseControl(byteArrayOf(3, 0x90.toByte(), 1, 16, 100, 0)))
        for (op in listOf(0, 6, 7, 0x7f, 0xff)) {
            assertEquals(null, parseControl(byteArrayOf(op.toByte())), "op $op")
            assertEquals(null, parseControl(ByteArray(5).also { it[0] = op.toByte() }), "op $op, 5 bytes")
        }
    }

    @Test
    fun historyMustBeSmallerThanTheRing() {
        assertFailsWith<IllegalArgumentException> { SimBoxConfig(ramSamples = 8000, historySamples = 8000) }
        assertFailsWith<IllegalArgumentException> { SimBoxConfig(ramSamples = 100) }
        assertFailsWith<IllegalArgumentException> { SampleStore(8, 4, 4, 4, 8) }
        assertFailsWith<IllegalArgumentException> { SampleStore(8, 4, 4, 4, -1) }
        SampleStore(8, 4, 4, 4, 7)
        SimBoxConfig(ramSamples = 8000, historySamples = 7999)
    }

    @Test
    fun smallMtuStillWorks() {
        val box = SimBox(source)
        val phone = TestPhone(box)
        phone.sync(mtu = 23)
        box.packetsPerSecond = 500
        box.advance(5000)
        val imu = phone.records.filter { it.type == REC_IMU }.map { decodeImuPacket(it.payload) }
        assertTrue(imu.size > 1900, "packets ${imu.size}")
        assertTrue(imu.all { it.n == 1 })
        assertOneCleanRun(box, phone)
    }

    @Test
    fun writeWhenNotConnectedThrows() {
        val box = SimBox(source)
        assertFailsWith<IllegalStateException> { box.writeControl(byteArrayOf(4)) }
    }

    @Test
    fun connectTwiceThrows() {
        val box = SimBox(source)
        TestPhone(box).connect()
        assertFailsWith<IllegalStateException> { box.connect(TestPhone(box)) }
    }
}
