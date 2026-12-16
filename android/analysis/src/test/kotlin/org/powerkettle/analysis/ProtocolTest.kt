package org.powerkettle.analysis

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

private val IMU_GOLDEN = hex("3412e80300000201010002000300040005000600fffffefffdfffcfffbfffaff")
private val STATUS_GOLDEN = hex("0101930f90011000d00700fe0700000040e20100ea16b04c02000000")

class ProtocolTest {
    @Test
    fun decodeImuGolden() {
        val p = decodeImuPacket(IMU_GOLDEN)
        assertEquals(0x1234, p.seq)
        assertEquals(1000L, p.firstIndex)
        assertEquals(1, p.flags)
        assertEquals(2, p.n)
        assertContentEquals(
            shortArrayOf(1, 2, 3, 4, 5, 6, -1, -2, -3, -4, -5, -6),
            p.samples,
        )
    }

    @Test
    fun decodeImuSingleSample() { // small-MTU case
        val b = ByteBuffer.allocate(8 + 12).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(1).putInt(5).put(1).put(0)
        for (v in 7..12) b.putShort(v.toShort())
        val p = decodeImuPacket(b.array())
        assertEquals(1, p.n)
        assertEquals(6, p.samples.size)
    }

    @Test
    fun decodeImuRejectsBadLength() {
        assertFailsWith<IllegalArgumentException> { decodeImuPacket(IMU_GOLDEN.copyOf(IMU_GOLDEN.size - 1)) }
        assertFailsWith<IllegalArgumentException> { decodeImuPacket(ByteArray(7)) }
    }

    @Test
    fun decodeImuRejectsMoreThan19Samples() {
        val b = ByteBuffer.allocate(8 + 12 * 20).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(1).putInt(0).put(20).put(0)
        assertFailsWith<IllegalArgumentException> { decodeImuPacket(b.array()) }
    }

    @Test
    fun decodeImuHighBitsAreUnsigned() {
        val b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        b.putShort(0xFFFF.toShort()).putInt(-1).put(0).put(0)
        val p = decodeImuPacket(b.array())
        assertEquals(0xFFFF, p.seq)
        assertEquals(0xFFFFFFFFL, p.firstIndex)
    }

    @Test
    fun decodeStatusGolden() {
        val s = decodeStatus(STATUS_GOLDEN)
        assertEquals(3987, s.batteryMv)
        assertEquals(400, s.odrHz)
        assertEquals(16, s.accRangeG)
        assertEquals(2000, s.gyroRangeDps)
        assertEquals(7L, s.droppedSamples)
        assertEquals(123456L, s.sampleIndex)
        assertEquals(9876543210L, s.timeUs)
        assertEquals(22.0, s.temperatureC, 1e-9)
    }

    @Test
    fun decodeStatusRejectsBadLengthAndVersion() {
        assertFailsWith<IllegalArgumentException> { decodeStatus(STATUS_GOLDEN.copyOf(STATUS_GOLDEN.size - 1)) }
        val v2 = STATUS_GOLDEN.copyOf().also { it[0] = 2 }
        assertFailsWith<IllegalArgumentException> { decodeStatus(v2) }
    }

    @Test
    fun encodeCommands() {
        assertContentEquals(byteArrayOf(0x01), encodeCommand(Command.Start))
        assertContentEquals(byteArrayOf(0x02), encodeCommand(Command.Stop))
        assertContentEquals(byteArrayOf(0x04), encodeCommand(Command.Ping))
        assertContentEquals(
            hex("03900110d007"),
            encodeCommand(Command.SetConfig(odrHz = 400, accRangeG = 16, gyroRangeDps = 2000)),
        )
        assertFailsWith<IllegalArgumentException> {
            encodeCommand(Command.SetConfig(odrHz = 300, accRangeG = 16, gyroRangeDps = 2000))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeCommand(Command.SetConfig(odrHz = 400, accRangeG = 3, gyroRangeDps = 2000))
        }
        assertFailsWith<IllegalArgumentException> {
            encodeCommand(Command.SetConfig(odrHz = 400, accRangeG = 16, gyroRangeDps = 300))
        }
    }
}
