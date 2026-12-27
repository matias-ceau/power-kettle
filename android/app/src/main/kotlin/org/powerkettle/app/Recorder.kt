package org.powerkettle.app

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors

/**
 * The process's one [RecorderEngine] and the thread it lives on. The engine, the files and the
 * transports are touched on that thread only; everyone else posts to it and reads [state].
 */
object Recorder {
    private const val TICK_MS = 200L
    private const val KEEP_ZIP_MS = 24 * 3_600_000L

    private val handler: Handler by lazy { Handler(HandlerThread("recorder").apply { start() }.looper) }
    private val exports by lazy { Executors.newSingleThreadExecutor() }
    private val flow = MutableStateFlow(RecorderState())
    val state: StateFlow<RecorderState> get() = flow

    // Milliseconds of the epoch that never go back, whatever happens to the phone's clock.
    private val epochMs = System.currentTimeMillis() - SystemClock.elapsedRealtime()
    fun nowMs(): Double = (epochMs + SystemClock.elapsedRealtime()).toDouble()

    // Recorder thread only, from here on.
    private lateinit var appContext: Context
    private lateinit var store: SessionStore
    private lateinit var engine: RecorderEngine
    private var bluetooth: BoxTransport? = null
    private var ticking = false

    private val tick = object : Runnable {
        override fun run() {
            engine.tick()
            ticking = flow.value.busy
            if (ticking) handler.postDelayed(this, TICK_MS)
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        store = SessionStore(File(appContext.filesDir, "sessions"))
        engine = RecorderEngine(store, ::nowMs) { flow.value = it }
    }

    fun post(work: () -> Unit) {
        handler.post(work)
    }

    /** Runs [command] on the engine and keeps it ticking while it is busy; [done] runs right after it. */
    fun command(done: () -> Unit = {}, command: (RecorderEngine) -> Unit) = post {
        command(engine)
        done()
        if (!ticking) {
            ticking = true
            handler.post(tick)
        }
    }

    private fun transport(simulated: Boolean): BoxTransport =
        (if (simulated) SimulatedBox.transport(appContext, handler) else null)
            ?: bluetooth ?: BleTransport(appContext, handler).also { bluetooth = it }

    fun connect(simulated: Boolean, done: () -> Unit) = command(done) { it.connect(transport(simulated), simulated) }

    fun continueSession(id: String, done: () -> Unit) = command(done) {
        val simulated = SimulatedBox.AVAILABLE && store.simulated(id)
        it.resume(id, transport(simulated), simulated)
    }

    /** Continues the session that was being recorded when the process died, if one was. */
    fun continueInterrupted(done: () -> Unit) = post {
        val id = if (engine.activeSessionId == null) store.interruptedId() else null
        if (id == null) done() else continueSession(id, done)
    }

    /** Runs [then], on the recorder thread, if a session was cut off by the end of the process. */
    fun ifInterrupted(then: () -> Unit) = post {
        if (engine.activeSessionId == null && store.interruptedId() != null) then()
    }

    /** The sessions but the one being recorded, newest first; [then] runs on the recorder thread. */
    fun list(then: (List<SessionSummary>) -> Unit) = post {
        then(store.list().filter { it.id != engine.activeSessionId })
    }

    /**
     * Zips a session that is not being recorded into the cache. [then] gets the file, or null
     * with the reason. One at a time, on a thread of its own: it takes seconds, and the recorder
     * must not wait. Only old zips are deleted: another app may still be reading the last one.
     */
    fun export(id: String, then: (File?, String?) -> Unit) {
        exports.execute {
            val into = File(appContext.cacheDir, "exports")
            into.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > KEEP_ZIP_MS }?.forEach { it.delete() }
            try {
                then(store.export(id, into), null)
            } catch (e: IOException) {
                then(null, e.message ?: e.toString())
            }
        }
    }
}
