package org.powerkettle.app

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.RandomAccessFile
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The whole recorder but Android, against the simulated box in virtual time. */
class RecorderEngineTest {
    @TempDir
    lateinit var dir: File

    private fun world(disk: SmallDisk = SmallDisk()) = World(dir, disk)

    /** One run, no gap, every sample right, and the summary says the same. */
    private fun assertClean(w: World, id: String, atLeast: Int): SessionSummary {
        val run = w.recording(id).runs.single()
        assertEquals(emptyList(), run.gaps)
        assertEquals(0L, run.sampleIndex[0])
        assertTrue(run.n >= atLeast, "samples ${run.n}")
        assertRowsMatch(run)
        val s = w.summary(id)
        assertTrue(s.finished)
        assertEquals(run.n.toLong(), s.samples)
        assertEquals(listOf(1, 0), listOf(s.runs, s.gaps))
        assertEquals(listOf(0L, 0L, 0L), listOf(s.missing, s.lostBetweenRuns, s.lostAtEnd))
        return s
    }

    private fun stopAndWait(w: World) {
        w.engine.stop()
        w.advance(2000)
        assertNull(w.state.session)
    }

    @Test
    fun aMinuteIsOneCleanRun() {
        val w = world()
        val id = w.begin()
        w.advance(60_000)
        assertEquals(Link.CONNECTED, w.state.link)
        assertEquals(3900, w.state.batteryMv)
        assertTrue(w.state.session!!.samples > 23_900)
        stopAndWait(w)
        val s = assertClean(w, id, 24_000)
        assertTrue(abs(s.durationS - 60) < 0.5, "duration ${s.durationS}")
        assertTrue(s.simulated)
        assertEquals(0, w.box.readStatus()[1].toInt() and 1, "the box still streams")
        assertEquals(Link.CONNECTED, w.state.link)
    }

    @Test
    fun aDropIsResumedAndLeavesNoGap() {
        val w = world()
        val id = w.begin()
        w.advance(20_000)
        w.transport.dropFor(60_000)
        w.advance(30_000)
        assertNotNull(w.state.linkLostMs)
        assertEquals(12_000.0, w.state.session!!.behind.toDouble(), 100.0)
        w.advance(90_000)
        assertNull(w.state.linkLostMs)
        stopAndWait(w)
        assertClean(w, id, 43_900)
        val events = w.recording(id).events.map { it.second["e"].toString().trim('"') }
        assertEquals(listOf(Ev.RUN, Ev.DISCONNECT, Ev.RECONNECT, Ev.STOP), events)
    }

    @Test
    fun packetsLostInTheAirAreRepaired() {
        val w = world()
        val id = w.begin()
        w.advance(10_000)
        w.box.dropNotifications = 4
        w.advance(10_000)
        stopAndWait(w)
        assertClean(w, id, 7900)
    }

    @Test
    fun aKillInTheMiddleOfARecordLosesNothing() {
        val w = world()
        val id = w.begin()
        w.advance(20_000)
        w.kill()
        // The last record is only half there.
        RandomAccessFile(w.raw(id), "rw").use { it.setLength(it.length() - 100) }
        w.advance(30_000)
        val found = w.summary(id)
        assertFalse(found.finished)
        assertNull(w.state.session)
        w.continueSession(id)
        w.advance(30_000)
        assertEquals(id, w.state.session!!.id)
        stopAndWait(w)
        assertClean(w, id, 31_900)
    }

    @Test
    fun aKilledSessionCanBeFinishedAsItIs() {
        val w = world()
        val id = w.begin()
        w.advance(20_000)
        w.kill()
        w.advance(3_600_000)
        w.engine.finishAfterKill(id)
        val s = w.summary(id)
        assertTrue(s.finished && s.closedAfterKill)
        assertNull(s.lostAtEnd, "nobody knows what came after the kill")
        assertTrue(abs(s.durationS - 20) < 1, "duration ${s.durationS}")
        assertEquals(1, w.recording(id).runs.size)
    }

    @Test
    fun aLateResumeShowsTheGapEverywhere() {
        val w = world()
        val id = w.begin()
        w.advance(20_000)
        w.kill()
        w.advance(12 * 60_000)
        w.continueSession(id)
        w.advance(180_000)
        val shown = w.state.session!!
        assertTrue(shown.gaps >= 1)
        stopAndWait(w)
        val run = w.recording(id).runs.single()
        assertRowsMatch(run)
        assertTrue(gapTotal(run) > 40_000, "gap of ${gapTotal(run)}")
        val s = w.summary(id)
        assertEquals(run.gaps.size, s.gaps)
        assertEquals(gapTotal(run), s.missing)
        assertEquals(gapTotal(run), shown.missing)
        assertEquals(0L, s.lostAtEnd)
        assertTrue(lossLines(s).isNotEmpty())
    }

    @Test
    fun aRestartedBoxGivesASecondRunAndACountOfWhatIsBetween() {
        val w = world()
        val id = w.begin()
        w.advance(20_000)
        w.transport.dropFor(10_000)
        w.transport.restartBox()
        w.advance(40_000)
        stopAndWait(w)
        val runs = w.recording(id).runs
        assertEquals(2, runs.size)
        assertRowsMatch(runs[0])
        assertRowsMatch(runs[1], w.box.runStartRow)
        val s = w.summary(id)
        assertEquals(2, s.runs)
        val between = w.box.runStartRow - runs[0].n
        assertTrue(abs(s.lostBetweenRuns - between) < 100, "said ${s.lostBetweenRuns}, was $between")
        assertEquals(w.shown.last { it.session != null }.session!!.lostBetweenRuns, s.lostBetweenRuns)
    }

    @Test
    fun aFullDiskIsSaidAndNothingIsLostOnceThereIsRoom() {
        val disk = SmallDisk()
        val w = world(disk)
        val id = w.begin()
        w.advance(20_000)
        disk.free = 1000 // full in the middle of some record soon
        w.advance(60_000)
        assertNotNull(w.state.storageProblem)
        val stuck = w.state.session!!.samples
        w.advance(10_000)
        assertEquals(stuck, w.state.session!!.samples)
        disk.free = 1_000_000_000
        w.advance(60_000)
        assertNull(w.state.storageProblem)
        stopAndWait(w)
        assertClean(w, id, 59_000)
    }

    @Test
    fun aStopWithAFullDiskKeepsTheSessionForLater() {
        val disk = SmallDisk()
        val w = world(disk)
        val id = w.begin()
        w.advance(20_000)
        disk.free = 1000
        w.advance(5000)
        stopAndWait(w)
        assertTrue(w.state.message!!.contains("could not be closed"))
        assertFalse(w.summary(id).finished)
        disk.free = 1_000_000_000
        w.engine.finishAfterKill(id)
        val s = w.summary(id)
        assertTrue(s.finished)
        assertTrue(s.samples > 7900)
        assertRowsMatch(w.recording(id).runs.single())
    }

    @Test
    fun afterAFailedSyncOnlyWhatWasSyncedIsTrusted() {
        val disk = SmallDisk()
        val w = world(disk)
        val id = w.begin()
        w.advance(20_000)
        disk.failSync = true
        w.advance(5000)
        assertNotNull(w.state.storageProblem)
        disk.failSync = false
        w.advance(20_000)
        assertNull(w.state.storageProblem)
        stopAndWait(w)
        assertClean(w, id, 17_900)
    }

    @Test
    fun recordingIsRefusedWithoutRoom() {
        val w = world(SmallDisk(10_000_000))
        w.connect()
        w.engine.start()
        assertNull(w.state.session)
        assertTrue(w.state.message!!.contains("storage"))
        assertEquals(emptyList(), w.store.list())
    }

    @Test
    fun aSilentLinkIsTakenAsDead() {
        val w = world()
        val id = w.begin()
        w.advance(20_000)
        w.box.disconnectAfterLosing(1_000_000)
        w.advance(4000)
        assertEquals(Link.CONNECTED, w.state.link)
        w.advance(20_000)
        assertEquals(Link.CONNECTED, w.state.link)
        assertNull(w.state.linkLostMs)
        stopAndWait(w)
        assertClean(w, id, 17_500)
    }

    @Test
    fun anAttemptThatNeverAnswersIsGivenUpAndRepeated() {
        val w = world()
        var opened = 0
        var closed = 0
        val dead = object : BoxTransport {
            override fun open(listener: BoxTransport.Listener) { opened++ }
            override fun write(bytes: ByteArray) {}
            override fun close() { closed++ }
        }
        w.engine.connect(dead, simulated = false)
        w.advance(60_000)
        assertEquals(2, opened)
        assertTrue(closed >= 1)
        // Without a session the search ends by itself and says why.
        w.advance(300_000)
        assertEquals(Link.OFF, w.state.link)
        assertNotNull(w.state.linkProblem)
        assertEquals(RecorderEngine.IDLE_ATTEMPTS, opened)
    }

    @Test
    fun aSessionNeverStopsLookingForTheBox() {
        val w = world()
        w.begin()
        w.advance(5000)
        w.transport.dropFor(25 * 60_000)
        w.advance(24 * 60_000)
        assertTrue(w.state.link == Link.RETRY_WAIT || w.state.link == Link.CONNECTING)
        w.advance(120_000)
        assertEquals(Link.CONNECTED, w.state.link)
    }

    @Test
    fun aStopWithoutALinkSaysWhatStayedOnTheBox() {
        val w = world()
        val id = w.begin()
        w.advance(20_000)
        w.transport.dropFor(60_000)
        w.advance(30_000)
        stopAndWait(w)
        val s = w.summary(id)
        assertEquals(12_000.0, s.lostAtEnd!!.toDouble(), 100.0)
        assertTrue(lossLines(s).any { it.contains("30 s") }, lossLines(s).toString())
        // The box still streams that run to nobody: it is stopped at the next connection.
        assertEquals(1, w.box.readStatus()[1].toInt() and 1)
        w.advance(60_000)
        w.connect()
        w.advance(2000)
        assertEquals(0, w.box.readStatus()[1].toInt() and 1)
    }

    @Test
    fun aStopDuringACatchUpEndsWithinTwoSeconds() {
        val w = world()
        val id = w.begin()
        w.advance(20_000)
        w.transport.dropFor(180_000)
        w.advance(190_000)
        assertEquals(Link.CONNECTED, w.state.link)
        val behind = w.state.session!!.behind
        assertTrue(behind > 20_000, "behind $behind")
        stopAndWait(w)
        val s = w.summary(id)
        assertEquals(behind.toDouble(), s.lostAtEnd!!.toDouble(), 200.0)
        assertRowsMatch(w.recording(id).runs.single())
    }

    @Test
    fun garbageFromTheLinkIsCountedAndHarmless() {
        val w = world()
        lateinit var listener: BoxTransport.Listener
        val tapped = object : BoxTransport by w.transport {
            override fun open(listener_: BoxTransport.Listener) {
                listener = listener_
                w.transport.open(listener_)
            }
        }
        w.engine.connect(tapped, simulated = true)
        w.advance(1000)
        w.engine.start()
        val id = w.state.session!!.id
        w.advance(5000)
        listener.onImu(byteArrayOf(1, 2, 3))
        listener.onStatus(ByteArray(20))
        listener.onBuffer(ByteArray(0))
        w.advance(5000)
        assertEquals(3, w.state.badPackets)
        stopAndWait(w)
        assertClean(w, id, 3900)
    }

    @Test
    fun callbacksOfAnOldLinkAreIgnored() {
        val w = world()
        val listeners = ArrayList<BoxTransport.Listener>()
        val tapped = object : BoxTransport by w.transport {
            override fun open(listener: BoxTransport.Listener) {
                listeners.add(listener)
                w.transport.open(listener)
            }
        }
        w.engine.connect(tapped, simulated = true)
        w.advance(1000)
        w.engine.start()
        val id = w.state.session!!.id
        w.advance(5000)
        w.transport.dropFor(3000)
        w.advance(10_000)
        assertEquals(Link.CONNECTED, w.state.link)
        listeners[0].onClosed("late news")
        listeners[0].onImu(byteArrayOf(1))
        assertEquals(Link.CONNECTED, w.state.link)
        assertEquals(0, w.state.badPackets)
        stopAndWait(w)
        assertClean(w, id, 5900)
    }

    @Test
    fun markersAreInTheFileAtTheTimeOfTheTap() {
        val w = world()
        w.connect()
        w.engine.marker("too early")
        w.engine.start()
        val id = w.state.session!!.id
        w.advance(5000)
        val t1 = w.nowMs
        w.engine.marker("snatch L")
        assertEquals("snatch L", w.state.session!!.lastMarker?.text)
        w.advance(5000)
        w.transport.dropFor(20_000)
        w.advance(10_000)
        val t2 = w.nowMs
        w.engine.marker("  table lift 74 cm é ") // without a link too
        w.engine.marker("   ")
        w.advance(60_000)
        stopAndWait(w)
        assertEquals(listOf(t1 to "snatch L", t2 to "table lift 74 cm é"), w.recording(id).markers)
        assertClean(w, id, 27_900)
    }

    @Test
    fun aMarkerThatCannotBeSavedIsSaid() {
        val disk = SmallDisk()
        val w = world(disk)
        val id = w.begin()
        w.advance(5000)
        disk.free = 0
        w.engine.marker("lost with the write")
        assertNotNull(w.state.storageProblem)
        assertTrue("lost with the write" in w.state.message!!, w.state.message)
        assertNull(w.state.session!!.lastMarker)
        w.engine.marker("while paused")
        assertTrue("while paused" in w.state.message!!)
        disk.free = Long.MAX_VALUE
        w.advance(5000)
        w.engine.marker("again")
        assertNull(w.state.message)
        stopAndWait(w)
        assertEquals(listOf("again"), w.recording(id).markers.map { it.second })
    }

    /** What a restart goes on with: the session that was being recorded, not another unfinished one. */
    @Test
    fun onlyTheSessionBeingRecordedIsActive() {
        val w = world()
        assertNull(w.store.interruptedId())
        val old = w.begin()
        w.advance(5000)
        assertEquals(old, w.store.interruptedId())
        w.kill()
        assertEquals(old, w.store.interruptedId())
        val new = w.begin()
        w.advance(5000)
        assertEquals(new, w.store.interruptedId())
        stopAndWait(w)
        assertFalse(w.summary(old).finished)
        assertNull(w.store.interruptedId(), "the old unfinished session is not taken up by itself")
        w.continueSession(old)
        w.kill()
        assertEquals(old, w.store.interruptedId())
        w.engine.finishAfterKill(old)
        assertNull(w.store.interruptedId())
    }

    @Test
    fun aSessionStoppedWithAFullDiskIsNotTakenUpAgain() {
        val disk = SmallDisk()
        val w = world(disk)
        val id = w.begin()
        w.advance(5000)
        disk.free = 0
        w.advance(1000)
        w.engine.stop()
        assertNull(w.state.session)
        assertFalse(w.summary(id).finished)
        assertNull(w.store.interruptedId())
    }

    @Test
    fun twoSessionsOnOneConnection() {
        val w = world()
        val a = w.begin()
        w.advance(5000)
        stopAndWait(w)
        w.advance(3000)
        w.engine.start()
        val b = w.state.session!!.id
        w.advance(5000)
        stopAndWait(w)
        assertEquals(listOf(b, a), w.store.list().map { it.id })
        assertClean(w, a, 1900)
        val s = w.summary(b)
        assertEquals(1, s.runs)
        assertRowsMatch(w.recording(b).runs.single(), w.box.runStartRow)
    }

    @Test
    fun repeatedKillsAndDropsStillGiveOneCleanRun() {
        val w = world()
        val id = w.begin()
        w.advance(10_000)
        repeat(6) { k ->
            if (k % 2 == 0) w.transport.dropFor(7000)
            w.advance(3000L + 700 * k)
            w.kill()
            RandomAccessFile(w.raw(id), "rw").use { it.setLength(it.length() - 37L * k) }
            w.advance(5000)
            w.continueSession(id)
            w.advance(4000)
        }
        w.advance(30_000)
        stopAndWait(w)
        assertClean(w, id, 35_000)
    }
}
