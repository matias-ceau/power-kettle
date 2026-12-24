package org.powerkettle.app

/**
 * A way to reach a box: Bluetooth, or the simulated box of debug builds. All calls and
 * callbacks happen on the recorder thread.
 */
interface BoxTransport {
    interface Listener {
        /** Connected and subscribed; [status] and [buffer] have just been read. */
        fun onReady(status: ByteArray, buffer: ByteArray)
        fun onImu(packet: ByteArray)
        fun onStatus(status: ByteArray)
        fun onBuffer(buffer: ByteArray)

        /** The attempt failed or the link is gone; nothing follows. */
        fun onClosed(reason: String)
    }

    /** Starts one attempt to connect, which ends in [Listener.onReady] or [Listener.onClosed]. */
    fun open(listener: Listener)

    /** Writes to the control characteristic, with response. A write that fails closes the link. */
    fun write(bytes: ByteArray)

    /** Hangs up, or gives up the attempt. No callback follows. */
    fun close()
}
