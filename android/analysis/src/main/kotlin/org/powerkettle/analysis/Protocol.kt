package org.powerkettle.analysis

import java.nio.ByteBuffer
import java.nio.ByteOrder

// Power Kettle BLE wire protocol: packet decoding and command encoding.
// Port of powerkettle/protocol.py. All multi-byte fields are little-endian.

const val SERVICE_UUID = "f3a10001-6c1e-4b8e-9d2a-5e7c0b4a1d00"
const val IMU_UUID = "f3a10002-6c1e-4b8e-9d2a-5e7c0b4a1d00"
const val CONTROL_UUID = "f3a10003-6c1e-4b8e-9d2a-5e7c0b4a1d00"
const val STATUS_UUID = "f3a10004-6c1e-4b8e-9d2a-5e7c0b4a1d00"
const val BUFFER_UUID = "f3a10005-6c1e-4b8e-9d2a-5e7c0b4a1d00"

const val MAX_SAMPLES_PER_PACKET = 19
const val STATUS_VERSION = 1
const val BUFFER_VERSION = 1

private const val IMU_HEADER_BYTES = 8 // seq u16, first_index u32, n u8, flags u8
private const val IMU_SAMPLE_BYTES = 12 // 6 x i16
private const val STATUS_BYTES = 28 // <BBHHBBHhIIQ
private const val BUFFER_BYTES = 16 // <BBHIII

val VALID_ODR_HZ: List<Int> = listOf(100, 200, 400, 800)
val VALID_ACC_RANGE_G: List<Int> = listOf(2, 4, 8, 16)
val VALID_GYRO_RANGE_DPS: List<Int> = listOf(125, 250, 500, 1000, 2000)

private const val CMD_START = 0x01
private const val CMD_STOP = 0x02
private const val CMD_SET_CONFIG = 0x03
private const val CMD_PING = 0x04
private const val CMD_RESUME = 0x05

/** One IMU notification. [samples] is row-major n x 6: ax ay az gx gy gz (raw int16). */
class ImuPacket(val seq: Int, val firstIndex: Long, val flags: Int, val samples: ShortArray) {
    val n: Int get() = samples.size / 6
}

data class Status(
    val version: Int,
    val flags: Int,
    val batteryMv: Int,
    val odrHz: Int,
    val accRangeG: Int,
    val gyroRangeDps: Int,
    val tempRaw: Int,
    val droppedSamples: Long,
    val sampleIndex: Long,
    val timeUs: Long,
) {
    val temperatureC: Double get() = 23 + tempRaw / 512.0
}

/** The buffer characteristic: what the box holds and whether it is waiting for the client. */
data class BufferState(
    val version: Int,
    val flags: Int,
    val runId: Long,
    val oldestIndex: Long,
    val backlog: Long,
) {
    /** A stream is running, the link was lost, and nothing is sent until `resume` or `start`. */
    val waiting: Boolean get() = flags and 1 != 0

    /** The flash ring holds samples. */
    val flashActive: Boolean get() = flags and 2 != 0
}

private fun le(b: ByteArray): ByteBuffer = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)

fun decodeImuPacket(b: ByteArray): ImuPacket {
    require(b.size >= IMU_HEADER_BYTES) { "IMU packet too short: ${b.size} bytes" }
    val buf = le(b)
    val seq = buf.getShort(0).toInt() and 0xFFFF
    val firstIndex = buf.getInt(2).toLong() and 0xFFFFFFFFL
    val n = buf.get(6).toInt() and 0xFF
    val flags = buf.get(7).toInt() and 0xFF
    require(n <= MAX_SAMPLES_PER_PACKET) { "IMU packet claims $n samples (max $MAX_SAMPLES_PER_PACKET)" }
    val expected = IMU_HEADER_BYTES + IMU_SAMPLE_BYTES * n
    require(b.size == expected) { "IMU packet length ${b.size} != $expected for n=$n" }
    val samples = ShortArray(6 * n) { buf.getShort(IMU_HEADER_BYTES + 2 * it) }
    return ImuPacket(seq, firstIndex, flags, samples)
}

fun decodeStatus(b: ByteArray): Status {
    require(b.size == STATUS_BYTES) { "status length ${b.size} != $STATUS_BYTES" }
    val buf = le(b)
    val version = buf.get(0).toInt() and 0xFF
    require(version == STATUS_VERSION) { "unsupported status version $version" }
    return Status(
        version = version,
        flags = buf.get(1).toInt() and 0xFF,
        batteryMv = buf.getShort(2).toInt() and 0xFFFF,
        odrHz = buf.getShort(4).toInt() and 0xFFFF,
        accRangeG = buf.get(6).toInt() and 0xFF,
        // byte 7 is reserved
        gyroRangeDps = buf.getShort(8).toInt() and 0xFFFF,
        tempRaw = buf.getShort(10).toInt(),
        droppedSamples = buf.getInt(12).toLong() and 0xFFFFFFFFL,
        sampleIndex = buf.getInt(16).toLong() and 0xFFFFFFFFL,
        timeUs = buf.getLong(20),
    )
}

fun decodeBufferState(b: ByteArray): BufferState {
    require(b.size == BUFFER_BYTES) { "buffer length ${b.size} != $BUFFER_BYTES" }
    val buf = le(b)
    val version = buf.get(0).toInt() and 0xFF
    require(version == BUFFER_VERSION) { "unsupported buffer version $version" }
    return BufferState(
        version = version,
        flags = buf.get(1).toInt() and 0xFF,
        // bytes 2-3 are reserved
        runId = buf.getInt(4).toLong() and 0xFFFFFFFFL,
        oldestIndex = buf.getInt(8).toLong() and 0xFFFFFFFFL,
        backlog = buf.getInt(12).toLong() and 0xFFFFFFFFL,
    )
}

sealed interface Command {
    object Start : Command
    object Stop : Command
    object Ping : Command
    data class SetConfig(val odrHz: Int, val accRangeG: Int, val gyroRangeDps: Int) : Command

    /** Ask the box to send again from sample [nextIndex] (a u32). */
    data class Resume(val nextIndex: Long) : Command
}

fun encodeCommand(c: Command): ByteArray = when (c) {
    Command.Start -> byteArrayOf(CMD_START.toByte())
    Command.Stop -> byteArrayOf(CMD_STOP.toByte())
    Command.Ping -> byteArrayOf(CMD_PING.toByte())
    is Command.Resume -> {
        require(c.nextIndex in 0..0xFFFFFFFFL) { "invalid next_index ${c.nextIndex}" }
        ByteBuffer.allocate(5).order(ByteOrder.LITTLE_ENDIAN)
            .put(CMD_RESUME.toByte())
            .putInt(c.nextIndex.toInt())
            .array()
    }
    is Command.SetConfig -> {
        require(c.odrHz in VALID_ODR_HZ) { "invalid odr_hz ${c.odrHz}" }
        require(c.accRangeG in VALID_ACC_RANGE_G) { "invalid acc_range_g ${c.accRangeG}" }
        require(c.gyroRangeDps in VALID_GYRO_RANGE_DPS) { "invalid gyro_range_dps ${c.gyroRangeDps}" }
        ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
            .put(CMD_SET_CONFIG.toByte())
            .putShort(c.odrHz.toShort())
            .put(c.accRangeG.toByte())
            .putShort(c.gyroRangeDps.toShort())
            .array()
    }
}
