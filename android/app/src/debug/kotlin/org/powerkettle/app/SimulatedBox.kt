package org.powerkettle.app

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import org.powerkettle.analysis.bench.Benchmark
import org.powerkettle.analysis.readRawLog
import org.powerkettle.analysis.toRecording
import org.powerkettle.box.SimBox

/**
 * Debug builds: a simulated box that lives as long as the process and runs in real time on the
 * recorder thread. It plays an hour of the simulated session `mixed_demo` over and over; after
 * the hour the bell lies still.
 */
object SimulatedBox {
    const val AVAILABLE = true
    private const val MINUTES = 60.0
    private const val STEP_MS = 40L

    private var transport: SimTransport? = null

    /** On the recorder thread. */
    fun transport(context: Context, handler: Handler): BoxTransport? = transport ?: run {
        val clip = context.assets.open("clip.pkraw").use { it.readBytes() }
        val run = Benchmark.tile(toRecording(readRawLog(clip)).runs[0], MINUTES)
        SimTransport(SimBox(run, seed = System.nanoTime())).also {
            transport = it
            var last = SystemClock.elapsedRealtime()
            handler.post(object : Runnable {
                override fun run() {
                    val now = SystemClock.elapsedRealtime()
                    it.advance(now - last)
                    last = now
                    handler.postDelayed(this, STEP_MS)
                }
            })
        }
    }

    @Composable
    fun Controls() {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Fault("Drop link 15 s") { it.dropFor(15_000) }
            Fault("Drop link 3 min") { it.dropFor(180_000) }
            Fault("Restart box") { it.restartBox() }
        }
    }

    @Composable
    private fun Fault(label: String, action: (SimTransport) -> Unit) {
        OutlinedButton(onClick = { Recorder.post { transport?.let(action) } }) { Text(label) }
    }
}
