package org.powerkettle.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.powerkettle.analysis.REC_EVENT
import org.powerkettle.analysis.encodeRawLogHeader
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** One line of the sessions list. Every count of what is missing is here, none is hidden. */
data class SessionSummary(
    val id: String,
    val startedMs: Double,
    val durationS: Double,
    val samples: Long,
    val runs: Int,
    val gaps: Int,
    val missing: Long,
    val lostBetweenRuns: Long,
    val lostAtEnd: Long?,
    val closedAfterKill: Boolean,
    val simulated: Boolean,
    /** False when the raw file has no `stop`: the process died while it recorded. */
    val finished: Boolean,
    /** Why the raw file cannot be read, null when it can. */
    val problem: String? = null,
)

/** A session open for writing. */
class OpenSession(val id: String, val startedMs: Double, val simulated: Boolean, val writer: SessionWriter, val tornBytes: Long)

/**
 * The sessions, one directory each: `raw.pkraw`, the only truth, and `session.json`, a summary
 * that is made again from the raw file when it is missing or unreadable. The file `active` beside
 * them names the session being recorded.
 */
class SessionStore(
    private val root: File,
    private val openFile: (File) -> AppendFile = ::DiskFile,
    // The directory must exist: Java says 0 bytes for a path that does not.
    val usableBytes: () -> Long = { root.mkdirs(); root.usableSpace },
) {
    private fun dir(id: String) = File(root, id)
    private fun raw(id: String) = File(dir(id), RAW)

    /** Throws IOException when the file cannot be made. */
    fun create(startedMs: Double, simulated: Boolean): OpenSession {
        val name = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(startedMs.toLong()))
        var id = name
        var k = 2
        while (dir(id).exists()) id = "$name-${k++}"
        if (!dir(id).mkdirs()) throw IOException("cannot create the session's directory")
        try {
            val header = encodeRawLogHeader(
                buildJsonObject {
                    put("app", "powerkettle-android")
                    put("v", 1)
                    put(META_STARTED, startedMs)
                    put(META_SIMULATED, simulated)
                },
            )
            // Whole or not there at all: a raw file always has its header.
            writeWhole(raw(id), header)
            return OpenSession(id, startedMs, simulated, SessionWriter(openFile(raw(id)), header.size.toLong(), Tally()), 0)
        } catch (e: IOException) {
            dir(id).deleteRecursively()
            throw e
        }
    }

    /**
     * Opens an unfinished session to go on with it. What follows the last whole record (or
     * [maxLength]) is cut off; if it is more than one half written packet it is kept beside.
     */
    fun reopen(id: String, maxLength: Long = Long.MAX_VALUE): OpenSession {
        val file = raw(id)
        val scan = try {
            scanSession(file, maxLength)
        } catch (e: IllegalArgumentException) {
            throw IOException("cannot read the session: ${e.message}", e)
        }
        if (scan.tally.ended) throw IOException("the session is already finished")
        val torn = file.length() - scan.goodLength
        if (torn > MAX_TORN_PACKET) copyTail(file, scan.goodLength, File(dir(id), "torn-${scan.goodLength}.bin"))
        val out = openFile(file)
        try {
            if (torn > 0) out.truncate(scan.goodLength)
        } catch (e: IOException) {
            out.close()
            throw e
        }
        return OpenSession(id, startedMs(scan), simulated(scan), SessionWriter(out, scan.goodLength, scan.tally), torn)
    }

    /** Closes an unfinished session with what it has. */
    fun finishAfterKill(id: String, nowMs: Double) {
        val s = reopen(id)
        s.writer.use {
            it.append(REC_EVENT, nowMs, event(Ev.STOP) { put(Ev.RECOVERED, true) })
            it.sync()
        }
        writeSummary(id)
    }

    /** Remembers [id] as the session being recorded, null: none is. */
    fun setActive(id: String?) {
        val file = File(root, ACTIVE)
        file.delete() // first: if the new name cannot be written, the old one must not stand
        if (id == null) return
        try {
            writeWhole(file, id.toByteArray())
        } catch (e: IOException) {
            // after a kill the lifter continues it from the list
        }
    }

    /** The session that was being recorded when the process died, or that is being recorded now. */
    fun interruptedId(): String? {
        val id = try {
            File(root, ACTIVE).readText()
        } catch (e: IOException) {
            return null
        }
        return list().firstOrNull { it.id == id && !it.finished }?.id
    }

    /** Makes `session.json` from the raw file. A failure costs nothing: [list] makes it again. */
    fun writeSummary(id: String): SessionSummary {
        val s = summarise(id)
        if (s.finished) {
            try {
                writeWhole(File(dir(id), SUMMARY), toJson(s).toString().toByteArray())
            } catch (e: IOException) {
                // a cache
            }
        }
        return s
    }

    /** All sessions, newest first. */
    fun list(): List<SessionSummary> =
        (root.listFiles() ?: emptyArray()).filter { File(it, RAW).exists() }
            .map { readSummary(it.name) ?: writeSummary(it.name) }
            .sortedByDescending { it.id }

    fun simulated(id: String): Boolean = summarise(id).simulated

    /** The whole directory of the session as one zip in [into]. */
    fun export(id: String, into: File): File {
        into.mkdirs()
        val zip = File(into, "powerkettle-$id.zip")
        try {
            ZipOutputStream(zip.outputStream().buffered()).use { out ->
                for (f in dir(id).listFiles().orEmpty().filter { it.isFile && !it.name.endsWith(TMP) }.sortedBy { it.name }) {
                    out.putNextEntry(ZipEntry("$id/${f.name}"))
                    f.inputStream().use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        } catch (e: IOException) {
            zip.delete()
            throw e
        }
        return zip
    }

    private fun startedMs(scan: SessionScan) =
        (scan.meta[META_STARTED] as? JsonPrimitive)?.doubleOrNull ?: scan.tally.firstMs.takeIf { !it.isNaN() } ?: 0.0

    private fun simulated(scan: SessionScan) = (scan.meta[META_SIMULATED] as? JsonPrimitive)?.booleanOrNull == true

    private fun summarise(id: String): SessionSummary {
        val scan = try {
            scanSession(raw(id))
        } catch (e: IllegalArgumentException) {
            return unreadable(id, e)
        } catch (e: IOException) {
            return unreadable(id, e)
        }
        val t = scan.tally
        val started = startedMs(scan)
        // For a session closed after a kill the last record is the closing, not the session.
        val endMs = if (t.closedAfterKill) t.lastBeforeStopMs else t.lastMs
        return SessionSummary(
            id, started, if (endMs.isNaN()) 0.0 else maxOf(0.0, (endMs - started) / 1000), t.samples, t.runs, t.gaps,
            t.missing, t.lostBetweenRuns, t.lostAtEnd, t.closedAfterKill, simulated(scan), finished = t.ended,
        )
    }

    private fun unreadable(id: String, e: Exception) = SessionSummary(
        id, 0.0, 0.0, 0, 0, 0, 0, 0, null, closedAfterKill = false, simulated = false, finished = true,
        problem = e.message ?: e.toString(),
    )

    private fun toJson(s: SessionSummary) = buildJsonObject {
        put("v", 1)
        put("raw_bytes", raw(s.id).length())
        put("started_ms", s.startedMs)
        put("duration_s", s.durationS)
        put("samples", s.samples)
        put("runs", s.runs)
        put("gaps", s.gaps)
        put("missing", s.missing)
        put("lost_between_runs", s.lostBetweenRuns)
        put(Ev.LOST_AT_END, s.lostAtEnd)
        put("closed_after_kill", s.closedAfterKill)
        put(META_SIMULATED, s.simulated)
        put("problem", s.problem)
    }

    /** Null when there is none, or it is not about the raw file as it is now. */
    private fun readSummary(id: String): SessionSummary? = try {
        val o = Json.parseToJsonElement(File(dir(id), SUMMARY).readText()) as JsonObject
        fun p(key: String) = o[key] as? JsonPrimitive
        fun long(key: String) = p(key)!!.longOrNull!!
        if (long("v") != 1L || long("raw_bytes") != raw(id).length() || p("problem")?.isString == true) null
        else SessionSummary(
            id, p("started_ms")!!.doubleOrNull!!, p("duration_s")!!.doubleOrNull!!, long("samples"), long("runs").toInt(),
            long("gaps").toInt(), long("missing"), long("lost_between_runs"), p(Ev.LOST_AT_END)?.longOrNull,
            p("closed_after_kill")!!.booleanOrNull!!, p(META_SIMULATED)!!.booleanOrNull!!, finished = true,
        )
    } catch (e: Exception) { // missing, cut short or written by something else: made again
        null
    }

    private fun writeWhole(file: File, bytes: ByteArray) {
        val tmp = File(file.path + TMP)
        try {
            tmp.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            if (!tmp.renameTo(file)) throw IOException("cannot rename ${tmp.name}")
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        const val RAW = "raw.pkraw"
        const val SUMMARY = "session.json"
        private const val ACTIVE = "active"
        private const val TMP = ".tmp"
        private const val META_STARTED = "started_ms"
        private const val META_SIMULATED = "simulated"

        /** The longest packet record: a record header, a packet header and 19 samples. */
        const val MAX_TORN_PACKET = 11 + 8 + 19 * 12L

        fun event(name: String, fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit = {}): ByteArray =
            buildJsonObject {
                put("e", name)
                fields()
            }.toString().toByteArray()
    }
}
