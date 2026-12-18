package org.powerkettle.box

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Replays the firmware's trace (firmware/test/test_core/box_trace.inc) on the Kotlin port. */
class TraceParityTest {
    private val core = BoxCore(SampleStore(16, 4, 6, 8, 6))

    private fun u32(b: ByteBuffer, at: Int) = b.getInt(at).toLong() and 0xFFFFFFFFL

    private fun packet(m: Int, p: Int, send: Boolean): String {
        val out = core.nextPacket(m, p != 0) ?: return "-"
        val b = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        val seq = b.getShort(0).toInt() and 0xFFFF
        val first = u32(b, 2)
        val n = b.get(6).toInt() and 0xFF
        val flags = b.get(7).toInt() and 0xFF
        var sum = 0L
        for (k in 0 until n * 6) sum += b.getShort(8 + k * 2).toLong() and 0xFFFF
        sum = sum and 0xFFFFFFFFL
        if (send) core.packetSent()
        return "$seq $first $n $flags $sum"
    }

    private fun run(op: String, args: List<Long>): String = when (op) {
        "start" -> { core.start(args[0]); "-" }
        "stop" -> { core.stop(); "-" }
        "lost" -> { core.linkLost(); "-" }
        "resume" -> "${if (core.resume(args[0])) 1 else 0} ${core.dropped}"
        "skip" -> { core.skip(args[0].toInt()); "-" }
        "add" -> {
            for (k in 0 until args[0].toInt()) {
                val i = core.sampleIndex
                val row = ShortArray(6) { j -> ((i * 6 + j) % 32768).toShort() }
                core.add(row, 0, 1)
            }
            "-"
        }
        "pkt" -> packet(args[0].toInt(), args[1].toInt(), true)
        "peek" -> packet(args[0].toInt(), args[1].toInt(), false)
        "service" -> if (core.service()) "1" else "0"
        "buf" -> {
            val b = ByteBuffer.wrap(core.bufferState()).order(ByteOrder.LITTLE_ENDIAN)
            "${b.get(1).toInt() and 0xFF} ${u32(b, 4)} ${u32(b, 8)} ${u32(b, 12)}"
        }
        "stat" -> "${if (core.streaming) 1 else 0} ${core.sampleIndex} ${core.dropped}"
        else -> fail("unknown operation '$op'")
    }

    @Test
    fun replaysTheFirmwareTrace() {
        val file = File(System.getProperty("repo.root"), "firmware/test/test_core/box_trace.inc")
        val all = file.readLines()
        assertEquals("R\"TRACE(", all.first())
        assertEquals(")TRACE\"", all.last())
        assertTrue(all.size > 700, "trace has only ${all.size} lines")
        for (lineNo in 2 until all.size) {
            val line = all[lineNo - 1]
            val (left, expected) = line.split(" | ").also { assertEquals(2, it.size, "line $lineNo: $line") }
            val words = left.split(" ")
            val actual = run(words[0], words.drop(1).map { it.toLong() })
            if (actual != expected) {
                fail("trace line $lineNo: '$left' expected '$expected' (firmware) but got '$actual' (Kotlin)")
            }
        }
    }
}
