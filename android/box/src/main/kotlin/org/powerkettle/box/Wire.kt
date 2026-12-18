package org.powerkettle.box

import java.nio.ByteBuffer
import java.nio.ByteOrder

const val IMU_HEADER = 8
const val SAMPLE_BYTES = 12
const val MAX_PACKET_SAMPLES = 19

private fun le(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

/** IMU packet: u16 seq, u32 first_index, u8 n, u8 flags, n x i16[6]. [rows] is row-major n x 6. */
fun encodeImuPacket(seq: Int, firstIndex: Long, flags: Int, rows: ShortArray, offsetRows: Int, n: Int): ByteArray {
    val b = le(IMU_HEADER + n * SAMPLE_BYTES)
    b.putShort(seq.toShort())
    b.putInt(firstIndex.toInt())
    b.put(n.toByte())
    b.put(flags.toByte())
    for (k in 0 until n * 6) b.putShort(rows[offsetRows * 6 + k])
    return b.array()
}

/** Status packet (28 bytes, version 1). */
fun encodeStatus(
    flags: Int, batteryMv: Int, odrHz: Int, accRangeG: Int, gyroRangeDps: Int, tempRaw: Int,
    dropped: Long, sampleIndex: Long, timeUs: Long,
): ByteArray {
    val b = le(28)
    b.put(1)
    b.put(flags.toByte())
    b.putShort(batteryMv.toShort())
    b.putShort(odrHz.toShort())
    b.put(accRangeG.toByte())
    b.put(0)
    b.putShort(gyroRangeDps.toShort())
    b.putShort(tempRaw.toShort())
    b.putInt(dropped.toInt())
    b.putInt(sampleIndex.toInt())
    b.putLong(timeUs)
    return b.array()
}

/** Buffer packet (16 bytes, version 1). */
fun encodeBufferState(flags: Int, runId: Long, oldestIndex: Long, backlog: Long): ByteArray {
    val b = le(16)
    b.put(1)
    b.put(flags.toByte())
    b.putShort(0)
    b.putInt(runId.toInt())
    b.putInt(oldestIndex.toInt())
    b.putInt(backlog.toInt())
    return b.array()
}
