package org.powerkettle.app

import kotlinx.serialization.json.JsonObject
import org.powerkettle.analysis.MAGIC
import org.powerkettle.analysis.RawRecord
import org.powerkettle.analysis.encodeRawRecord
import org.powerkettle.analysis.readRawLog
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** An append-only file as the writer needs it; tests put a full disk behind it. */
interface AppendFile : Closeable {
    /** Hands [bytes] to the operating system. If it throws, any part of them may be in the file. */
    @Throws(IOException::class)
    fun append(bytes: ByteArray)

    /** What was appended survives a power cut. */
    @Throws(IOException::class)
    fun sync()

    @Throws(IOException::class)
    fun truncate(length: Long)
}

/** Unbuffered: once [append] returns, a killed process loses nothing of it. */
class DiskFile(file: File) : AppendFile {
    private val f = RandomAccessFile(file, "rw").apply { seek(length()) }

    override fun append(bytes: ByteArray) = f.write(bytes)
    override fun sync() = f.fd.sync()
    override fun truncate(length: Long) {
        f.setLength(length)
        f.seek(length)
    }
    override fun close() = f.close()
}

/**
 * Appends records to a session's raw file and counts them. After an IOException the writer is
 * finished: the file is to be opened again through [SessionStore.reopen], which cuts off a half
 * written record.
 */
class SessionWriter(private val file: AppendFile, private var length: Long, val tally: Tally) : Closeable {
    /** The file up to here has survived a [sync]. */
    var syncedLength = length
        private set

    fun append(type: Int, phoneMs: Double, payload: ByteArray) {
        val bytes = encodeRawRecord(RawRecord(type, phoneMs, payload))
        tally.add(type, phoneMs, payload) // first: a record it refuses must not get into the file
        file.append(bytes)
        length += bytes.size
    }

    fun sync() {
        if (syncedLength == length) return
        file.sync()
        syncedLength = length
    }

    override fun close() = file.close()
}

/** What is readable of a raw file: its meta, the count of its records, and where the last whole one ends. */
class SessionScan(val meta: JsonObject, val tally: Tally, val goodLength: Long)

private const val RECORD_HEADER = 11 // type u8, phone_ms f64, payload length u16
private const val MAX_META = 1 shl 20

/** `readNBytes` for Android below 33: false at the end of the file. */
private fun InputStream.fill(b: ByteArray, n: Int = b.size): Boolean {
    var at = 0
    while (at < n) {
        val r = read(b, at, n - at)
        if (r < 0) return false
        at += r
    }
    return true
}

/**
 * Reads the records of [file] up to the first one that is cut short or that the app cannot have
 * written (after a power cut the end of a file can be zeros), or up to [maxLength]. Throws
 * IllegalArgumentException when there is no readable header.
 */
fun scanSession(file: File, maxLength: Long = Long.MAX_VALUE): SessionScan =
    BufferedInputStream(FileInputStream(file), 1 shl 16).use { input ->
        val head = ByteArray(MAGIC.size + 4)
        require(input.fill(head)) { "no header" }
        val metaLength = ByteBuffer.wrap(head, MAGIC.size, 4).order(ByteOrder.LITTLE_ENDIAN).getInt()
        require(metaLength in 0..MAX_META) { "bad header" }
        val metaBytes = ByteArray(metaLength)
        require(input.fill(metaBytes)) { "header cut short" }
        val meta = readRawLog(head + metaBytes).meta

        val tally = Tally()
        var good = (head.size + metaLength).toLong()
        val header = ByteArray(RECORD_HEADER)
        val view = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        while (input.fill(header)) {
            val payload = ByteArray(view.getShort(9).toInt() and 0xFFFF)
            if (good + RECORD_HEADER + payload.size > maxLength || !input.fill(payload)) break
            try {
                tally.add(header[0].toInt() and 0xFF, view.getDouble(1), payload)
            } catch (e: IllegalArgumentException) {
                break
            }
            good += RECORD_HEADER + payload.size
        }
        SessionScan(meta, tally, good)
    }

/** Copies the bytes of [from] after [offset] to [to] and makes them durable. */
fun copyTail(from: File, offset: Long, to: File) {
    FileInputStream(from).use { input ->
        var left = offset
        while (left > 0) {
            val n = input.skip(left)
            if (n <= 0) throw EOFException()
            left -= n
        }
        to.outputStream().use { out ->
            input.copyTo(out)
            out.fd.sync()
        }
    }
}
