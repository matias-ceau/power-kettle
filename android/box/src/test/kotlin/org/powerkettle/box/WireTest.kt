package org.powerkettle.box

import org.powerkettle.analysis.decodeBufferState
import org.powerkettle.analysis.decodeImuPacket
import org.powerkettle.analysis.decodeStatus
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class WireTest {
    // The same bytes as kGoldenImu / kGoldenStatus / kGoldenBuffer in firmware/test/test_proto/test_main.cpp
    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    private val goldenImu = bytes(
        0x34, 0x12, 0xe8, 0x03, 0x00, 0x00, 0x02, 0x01, 0x01, 0x00, 0x02,
        0x00, 0x03, 0x00, 0x04, 0x00, 0x05, 0x00, 0x06, 0x00, 0xff, 0xff,
        0xfe, 0xff, 0xfd, 0xff, 0xfc, 0xff, 0xfb, 0xff, 0xfa, 0xff,
    )
    private val goldenStatus = bytes(
        0x01, 0x01, 0x93, 0x0f, 0x90, 0x01, 0x10, 0x00, 0xd0, 0x07,
        0x00, 0xfe, 0x07, 0x00, 0x00, 0x00, 0x40, 0xe2, 0x01, 0x00,
        0xea, 0x16, 0xb0, 0x4c, 0x02, 0x00, 0x00, 0x00,
    )
    private val goldenBuffer = bytes(
        0x01, 0x03, 0x00, 0x00, 0x78, 0x56, 0x34, 0x12,
        0xe8, 0x03, 0x00, 0x00, 0x70, 0x11, 0x01, 0x00,
    )

    @Test
    fun imuPacketMatchesGoldenAndDecodes() {
        val rows = shortArrayOf(1, 2, 3, 4, 5, 6, -1, -2, -3, -4, -5, -6)
        val b = encodeImuPacket(0x1234, 1000, 1, rows, 0, 2)
        assertContentEquals(goldenImu, b)
        val p = decodeImuPacket(b)
        assertEquals(0x1234, p.seq)
        assertEquals(1000L, p.firstIndex)
        assertEquals(1, p.flags)
        assertContentEquals(rows, p.samples)
    }

    @Test
    fun imuPacketHonoursRowOffset() {
        val rows = shortArrayOf(9, 9, 9, 9, 9, 9, 1, 2, 3, 4, 5, 6)
        val p = decodeImuPacket(encodeImuPacket(0, 0, 0, rows, 1, 1))
        assertContentEquals(shortArrayOf(1, 2, 3, 4, 5, 6), p.samples)
    }

    @Test
    fun statusMatchesGoldenAndDecodes() {
        val b = encodeStatus(1, 3987, 400, 16, 2000, -512, 7, 123456, 9876543210)
        assertContentEquals(goldenStatus, b)
        val s = decodeStatus(b)
        assertEquals(3987, s.batteryMv)
        assertEquals(-512, s.tempRaw)
        assertEquals(7L, s.droppedSamples)
        assertEquals(123456L, s.sampleIndex)
        assertEquals(9876543210L, s.timeUs)
    }

    @Test
    fun bufferStateMatchesGoldenAndDecodes() {
        val b = encodeBufferState(3, 0x12345678, 1000, 70000)
        assertContentEquals(goldenBuffer, b)
        val s = decodeBufferState(b)
        assertEquals(3, s.flags)
        assertEquals(0x12345678L, s.runId)
        assertEquals(1000L, s.oldestIndex)
        assertEquals(70000L, s.backlog)
    }
}
