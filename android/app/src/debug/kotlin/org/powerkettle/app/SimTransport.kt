package org.powerkettle.app

import org.powerkettle.box.SimBox

/**
 * The simulated box as a [BoxTransport]. Time passes only through [advance], connected or not:
 * the box goes on sampling while the phone is away.
 */
class SimTransport(val box: SimBox) : BoxTransport {
    private var listener: BoxTransport.Listener? = null
    private var connectAtMs = 0L
    private var reachableAtMs = 0L

    val reachable: Boolean get() = box.timeMs >= reachableAtMs

    override fun open(listener: BoxTransport.Listener) {
        close()
        this.listener = listener
        connectAtMs = box.timeMs + CONNECT_MS
    }

    override fun write(bytes: ByteArray) {
        if (box.connected) box.writeControl(bytes)
    }

    override fun close() {
        listener = null
        if (box.connected) box.disconnect()
    }

    /** The box is out of reach for [ms]: the link drops and attempts to connect fail. */
    fun dropFor(ms: Long) {
        reachableAtMs = box.timeMs + ms
        box.disconnect()
    }

    /** The box is switched off and on: its buffer, run and sample count are gone. */
    fun restartBox() = box.restart()

    fun advance(ms: Long) {
        var left = ms
        while (left > 0) {
            val step = minOf(left, STEP_MS)
            if (listener != null && !box.connected && box.timeMs >= connectAtMs) answer()
            box.advance(step)
            left -= step
        }
    }

    private fun answer() {
        val l = listener ?: return
        if (!reachable) {
            listener = null
            l.onClosed("the simulated box is out of reach")
            return
        }
        box.connect(
            object : SimBox.Listener {
                override fun onImu(packet: ByteArray) = l.onImu(packet)
                override fun onStatus(status: ByteArray) = l.onStatus(status)
                override fun onBuffer(buffer: ByteArray) = l.onBuffer(buffer)
                override fun onDisconnected() {
                    if (listener !== l) return // hung up by the phone
                    listener = null
                    l.onClosed("link lost")
                }
            },
        )
        l.onReady(box.readStatus(), box.readBuffer())
    }

    private companion object {
        const val STEP_MS = 5L
        const val CONNECT_MS = 300L
    }
}
