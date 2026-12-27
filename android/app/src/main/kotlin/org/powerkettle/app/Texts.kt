package org.powerkettle.app

import java.util.Locale

// What the screen and the notification say. Samples are given as time at the nominal rate.

private const val HZ = 400.0

/** The marker buttons: those of the record page (app/js/format.js), in its order. */
val MARKERS = listOf("snatch L", "snatch R", "swing 2H", "swing L", "swing R", "rest", "overhead hold", "table lift")

/** Below this a delay is the normal packet rhythm, not a backlog. */
const val BEHIND_SHOWN = 800L

/** What the box can hold through a drop, with some margin (firmware: about 9.5 minutes). */
const val BOX_HOLDS_S = 540.0

fun clock(seconds: Double): String {
    val s = maxOf(0.0, seconds).toLong()
    return if (s >= 3600) "%d:%02d:%02d".format(Locale.ROOT, s / 3600, s / 60 % 60, s % 60)
    else "%d:%02d".format(Locale.ROOT, s / 60, s % 60)
}

/** "12000 samples (30 s)" */
fun amount(samples: Long): String {
    val s = samples / HZ
    val time = when {
        s < 1 -> "%.2f s".format(Locale.ROOT, s)
        s < 120 -> "%.0f s".format(Locale.ROOT, s)
        else -> "%.0f min".format(Locale.ROOT, s / 60)
    }
    return "$samples samples ($time)"
}

private fun lossLines(gaps: Int, missing: Long, runs: Int, between: Long): List<String> = buildList {
    if (gaps > 0) add("$gaps gap${if (gaps > 1) "s" else ""}: ${amount(missing)} missing")
    if (runs > 1 || between > 0) add("$runs runs (the box started again): about ${amount(between)} missing between them")
}

/** Every loss of a session, one line each; empty when nothing is missing. */
fun lossLines(s: SessionSummary): List<String> = buildList {
    if (s.problem != null) add("The file cannot be read: ${s.problem}")
    addAll(lossLines(s.gaps, s.missing, s.runs, s.lostBetweenRuns))
    val end = s.lostAtEnd
    when {
        end != null && end > 0 -> add("The end is missing: about ${amount(end)} were still on the box at the stop")
        s.closedAfterKill -> add("The app was closed while recording: what came after is not here")
        !s.finished -> add("Not finished: the app was closed while recording")
    }
}

fun lossLines(p: Progress): List<String> = lossLines(p.gaps, p.missing, p.runs, p.lostBetweenRuns)

/** What the notification that sounds says; null while there is no reason to call the lifter. */
fun problemAlert(s: RecorderState): String? = s.storageProblem?.let { "Free some storage: $it" }

fun linkText(s: RecorderState, nowMs: Double): String = when {
    s.storageProblem != null -> "Paused: nothing is being saved"
    s.link == Link.CONNECTED -> {
        val behind = s.session?.behind ?: 0
        if (behind > BEHIND_SHOWN) "Connected, catching up: ${amount(behind)} still on the box" else "Connected"
    }
    s.linkLostMs != null -> {
        val away = (nowMs - s.linkLostMs) / 1000
        "No link for ${clock(away)}, searching. " +
            if (away < BOX_HOLDS_S) "The box keeps recording." else "The box's memory is full: the oldest samples are being lost."
    }
    s.link == Link.OFF -> "Not connected" + (s.linkProblem?.let { ": $it" } ?: "")
    else -> "Searching for the box" + (s.linkProblem?.let { " ($it)" } ?: "")
}

fun summaryLine(s: SessionSummary): String = "${clock(s.durationS)} · ${s.samples} samples"
