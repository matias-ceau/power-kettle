package org.powerkettle.bench

import android.app.Activity
import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.concurrent.thread
import org.powerkettle.analysis.Run
import org.powerkettle.analysis.readRawLog
import org.powerkettle.analysis.toRecording
import org.powerkettle.analysis.bench.Benchmark
import org.powerkettle.analysis.bench.HeapSampler

/**
 * The bench's state, outside the activity: a recreated activity (rotation is handled in place,
 * see the manifest, but other configuration changes still recreate it) shows the running state or
 * the last result, and a second run cannot start while one is going.
 */
private object BenchState {
    @Volatile var running = false
    @Volatile var text = "Tap a run button."
    var activity: BenchActivity? = null // the one on screen (UI thread only)
}

/** One screen: time the batch analysis (30-minute tile, with or without gaps) and the live analyser on the phone. */
class BenchActivity : Activity() {
    private lateinit var output: TextView
    private lateinit var buttons: List<Button>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (16 * resources.displayMetrics.density).toInt()
        fun button(label: String, action: () -> Unit) = Button(this).apply {
            text = label
            setOnClickListener { action() }
        }
        val copyButton = button("Copy results") {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("PowerKettle bench", output.text))
            Toast.makeText(this@BenchActivity, "Copied", Toast.LENGTH_SHORT).show()
        }
        buttons = listOf(
            button("Run batch (30 min)") { start("batch") { clip, p -> batch(clip, p, gaps = false) } },
            button("Run batch (30 min, gaps)") { start("batch with gaps") { clip, p -> batch(clip, p, gaps = true) } },
            button("Run live (30 min)") { start("live") { clip, p -> live(clip, p) } },
            copyButton,
        )
        output = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            for (b in buttons) addView(b)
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
        BenchState.activity = this
        render()
    }

    override fun onDestroy() {
        if (BenchState.activity === this) BenchState.activity = null
        super.onDestroy()
    }

    /** Shows the state: the text, and every button (copy included) disabled while a run is going. */
    private fun render() {
        output.text = BenchState.text
        for (b in buttons) b.isEnabled = !BenchState.running
    }

    /** How far a run got: the failure header says where it stopped and whether the tile was built. */
    private class Progress {
        @Volatile var stage = "reading the clip"
        @Volatile var samples: Int? = null // the tiled run's samples, once built
    }

    /**
     * The phone's heap limits: the standard app heap (memoryClass), the heap with largeHeap
     * (largeMemoryClass), and the heap this process got: the "large" build asks for largeHeap,
     * the "normal" build runs in the standard heap.
     */
    private fun memoryLine(): String {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val large = applicationInfo.flags and ApplicationInfo.FLAG_LARGE_HEAP != 0
        return "memory class ${am.memoryClass} MB, large memory class ${am.largeMemoryClass} MB, " +
            "this app (${if (large) "largeHeap" else "normal heap"}) ${Runtime.getRuntime().maxMemory() / MB} MB"
    }

    /** Runs [work] on the clip in a background thread, unless a run is already going. */
    private fun start(name: String, work: (Run, Progress) -> String) {
        if (BenchState.running) return
        BenchState.running = true
        BenchState.text = "Running $name..."
        render()
        val memory = memoryLine() // on the UI thread, while the activity is alive
        thread(name = "bench") {
            val p = Progress()
            Runtime.getRuntime().gc() // start from the live data only (the previous run's garbage collected)
            val sampler = HeapSampler()
            val text = try {
                val bytes = assets.open("clip.pkraw").use { it.readBytes() }
                val clip = toRecording(readRawLog(bytes)).runs[0]
                p.stage = "tiling"
                work(clip, p)
            } catch (e: OutOfMemoryError) {
                "OUT OF MEMORY ($name, during ${p.stage}): ${e.message}\n" + header(p.samples)
            } catch (e: Throwable) {
                "FAILED ($name, during ${p.stage}): $e\n" + header(p.samples)
            }
            val peak = sampler.stop()
            BenchState.text = "$text\n$memory\npeak heap used ${peak / MB} MB (during this run, sampled every 10 ms)"
            BenchState.running = false
            Handler(Looper.getMainLooper()).post { BenchState.activity?.render() }
        }
    }

    private fun batch(clip: Run, p: Progress, gaps: Boolean): String {
        val run = if (gaps) Benchmark.tileWithGaps(clip, 30.0, Benchmark.descentRow(clip)) else Benchmark.tile(clip, 30.0)
        p.samples = run.n
        p.stage = "the batch analysis"
        val what = if (gaps) "batch, ${run.gaps.size} gaps of 0.4 s (mid-descent)" else "batch"
        return Benchmark.report(Benchmark.batch(run), header(run.n) + "\n" + what)
    }

    private fun live(clip: Run, p: Progress): String {
        val run = Benchmark.tile(clip, 30.0)
        p.samples = run.n
        p.stage = "the live feed or finish"
        return Benchmark.report(Benchmark.live(run), header(run.n) + "\nlive, per feed, then finish()")
    }

    private fun header(samples: Int?): String =
        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n" +
            (if (samples == null) "before tiling" else "$samples samples (30 min)")

    private companion object {
        const val MB = 1024 * 1024
    }
}
