package org.powerkettle.app

import android.Manifest
import android.content.Intent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.UiDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.powerkettle.analysis.readRawLog
import org.powerkettle.analysis.toRecording
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** The whole app on the simulated box: screen, service, files. No Bluetooth, no box. */
@RunWith(AndroidJUnit4::class)
class RecordingSmokeTest {
    @get:Rule(order = 0)
    val permission: GrantPermissionRule = GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)

    @get:Rule(order = 1)
    val screen = createAndroidComposeRule<MainActivity>()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private val state get() = Recorder.state.value

    private fun waitFor(what: String, ms: Long, ok: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (!ok()) {
            assertTrue("no $what after $ms ms: $state", System.currentTimeMillis() < end)
            Thread.sleep(100)
        }
    }

    @Test
    fun recordsThroughADropWithTheScreenOff() {
        screen.onNodeWithText("Simulated box").performClick()
        waitFor("link", 20_000) { state.link == Link.CONNECTED }
        screen.waitUntil(5000) { screen.onAllNodesWithText("Disconnect").fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithText("Start").performClick()
        waitFor("samples", 10_000) { (state.session?.samples ?: 0) > 2000 }
        val id = state.session!!.id

        screen.onNodeWithText("snatch L").performScrollTo().performClick()
        waitFor("marker", 5000) { state.session!!.lastMarker?.text == "snatch L" }

        screen.onNodeWithText("Drop link 15 s").performScrollTo().performClick()
        waitFor("drop", 5000) { state.linkLostMs != null }
        device.pressHome()
        device.sleep()
        assertFalse(device.isScreenOn)
        val before = state.session!!.samples
        waitFor("link again", 40_000) { state.link == Link.CONNECTED && state.linkLostMs == null }
        waitFor("backlog", 30_000) { state.session!!.behind < 200 }
        Thread.sleep(10_000)
        assertFalse("the screen came on", device.isScreenOn)
        assertTrue("${state.session}", state.session!!.samples - before > 22 * 400)

        device.wakeUp()
        device.executeShellCommand("wm dismiss-keyguard")
        val target = instrumentation.targetContext
        target.startActivity(Intent(target, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        screen.waitUntil(10_000) { screen.onAllNodesWithText("Stop").fetchSemanticsNodes().isNotEmpty() }
        screen.onNodeWithText("Stop").performClick()
        waitFor("end", 5000) { state.session == null }

        val raw = File(target.filesDir, "sessions/$id/raw.pkraw")
        val recording = toRecording(readRawLog(raw.readBytes()))
        assertEquals(listOf("snatch L"), recording.markers.map { it.second })
        val run = recording.runs.single()
        assertEquals(emptyList<Pair<Long, Long>>(), run.gaps)
        assertTrue("samples ${run.n}", run.n > 27 * 400)
        screen.waitUntil(5000) { screen.onAllNodesWithText("Complete, no gaps").fetchSemanticsNodes().isNotEmpty() }

        val done = CountDownLatch(1)
        var zip: File? = null
        Recorder.export(id) { file, _ ->
            zip = file
            done.countDown()
        }
        assertTrue(done.await(20, TimeUnit.SECONDS))
        assertNotNull(zip)
        ZipFile(zip).use { assertEquals(raw.length(), it.getEntry("$id/raw.pkraw").size) }

        // The share sheet is another app's window.
        screen.onAllNodesWithText("Share").onFirst().performScrollTo().performClick()
        waitFor("share sheet", 20_000) { device.currentPackageName != target.packageName }
        device.pressBack()
        Recorder.command { it.disconnect() }
    }
}
