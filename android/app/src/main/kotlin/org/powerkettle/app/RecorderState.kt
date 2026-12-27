package org.powerkettle.app

enum class Link { OFF, CONNECTING, CONNECTED, RETRY_WAIT }

/** A label the lifter tapped, and when (phone time). */
data class Marker(val text: String, val atMs: Double)

/** The session being recorded, as the screen and the notification show it. */
data class Progress(
    val id: String,
    val startedMs: Double,
    val simulated: Boolean,
    val samples: Long,
    val runs: Int,
    val gaps: Int,
    val missing: Long,
    val lostBetweenRuns: Long,
    /** Estimated samples the box has taken and the phone does not have yet. */
    val behind: Long,
    val stopping: Boolean,
    /** The last marker since the app started, for the lifter to check. */
    val lastMarker: Marker? = null,
)

data class RecorderState(
    val link: Link = Link.OFF,
    /** Why the link is not there, when it is not. */
    val linkProblem: String? = null,
    /** Since when a session has had no link; null with a link or without a session. */
    val linkLostMs: Double? = null,
    val simulated: Boolean = false,
    val batteryMv: Int? = null,
    /** Samples the box says it has lost in this run. */
    val boxDropped: Long = 0,
    /** Packets that could not be decoded. */
    val badPackets: Int = 0,
    val session: Progress? = null,
    /** Set while the phone cannot write: nothing is being saved. */
    val storageProblem: String? = null,
    /** The outcome of the last command, when there is something to say about it. */
    val message: String? = null,
    /** Changes when the list of sessions does. */
    val sessionsVersion: Int = 0,
) {
    val busy: Boolean get() = link != Link.OFF || session != null
}
