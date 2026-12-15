package org.powerkettle.bench

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread
import org.powerkettle.analysis.readRawLog
import org.powerkettle.analysis.toRecording
import org.powerkettle.analysis.bench.Benchmark

/** One screen: run the analysis stages on a 30-minute tiled session and show the timings. */
class BenchActivity : Activity() {
    private lateinit var output: TextView
    private lateinit var runButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        runButton = Button(this).apply {
            text = "Run batch (30 min)"
            setOnClickListener { runBatch() }
        }
        val copyButton = Button(this).apply {
            text = "Copy results"
            setOnClickListener {
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("PowerKettle bench", output.text))
                Toast.makeText(this@BenchActivity, "Copied", Toast.LENGTH_SHORT).show()
            }
        }
        output = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            text = "Tap \"Run batch\"."
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(runButton)
            addView(copyButton)
            addView(
                ScrollView(this@BenchActivity).apply { addView(output) },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f),
            )
            // Targeting API 35+ draws edge to edge: keep the content clear of the system bars.
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
                v.setPadding(pad + bars.left, pad + bars.top, pad + bars.right, pad + bars.bottom)
                insets
            }
        }
        setContentView(root)
    }

    private fun runBatch() {
        runButton.isEnabled = false
        output.text = "Running..."
        thread(name = "bench") {
            val text = try {
                val bytes = assets.open("clip.pkraw").use { it.readBytes() }
                val clip = toRecording(readRawLog(bytes)).runs[0]
                val run = Benchmark.tile(clip, 30.0)
                val timings = Benchmark.batch(run)
                Benchmark.report(timings, header(run.n))
            } catch (e: OutOfMemoryError) {
                "OUT OF MEMORY: ${e.message}\n" + header(0)
            } catch (e: Throwable) {
                "FAILED: $e\n" + header(0)
            }
            runOnUiThread {
                output.text = text
                runButton.isEnabled = true
            }
        }
    }

    private fun header(samples: Int): String =
        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
            "max heap ${Runtime.getRuntime().maxMemory() / (1024 * 1024)} MB, $samples samples (30 min)"
}
