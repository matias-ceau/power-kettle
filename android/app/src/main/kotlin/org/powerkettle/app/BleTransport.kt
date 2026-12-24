package org.powerkettle.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.ParcelUuid
import org.powerkettle.analysis.BUFFER_UUID
import org.powerkettle.analysis.CONTROL_UUID
import org.powerkettle.analysis.IMU_UUID
import org.powerkettle.analysis.SERVICE_UUID
import org.powerkettle.analysis.STATUS_UUID
import java.util.UUID

/**
 * The box over Bluetooth Low Energy: scan (the first time), connect, MTU 247, high priority,
 * subscribe to the three characteristics, read status and buffer, then hand over. Android takes
 * one GATT operation at a time, so each waits for the answer to the one before. It holds no
 * protocol rule: those are `BoxClient`'s.
 *
 * Never tried against a real box: none is built yet (2026-12-24).
 */
@SuppressLint("MissingPermission") // asked for before connecting; a refusal is caught in guard()
class BleTransport(private val context: Context, private val handler: Handler) : BoxTransport {
    private enum class Step { DISCOVER, MTU, SUBSCRIBE, READ_STATUS, READ_BUFFER, READY }

    private val adapter get() = context.getSystemService(BluetoothManager::class.java)?.adapter

    /** The box, once found: reconnecting needs no scan. Forgotten when it no longer answers. */
    private var device: BluetoothDevice? = null
    private var failures = 0
    private var attempt: Attempt? = null

    override fun open(listener: BoxTransport.Listener) {
        close()
        val a = Attempt(listener)
        attempt = a
        a.guard { a.begin() }
    }

    override fun write(bytes: ByteArray) {
        attempt?.let { a -> a.guard { a.write(bytes) } }
    }

    override fun close() {
        attempt?.end()
        attempt = null
    }

    private inner class Attempt(private val listener: BoxTransport.Listener) : BluetoothGattCallback() {
        private var over = false
        private var gatt: BluetoothGatt? = null
        private var step = Step.DISCOVER
        private var control: BluetoothGattCharacteristic? = null
        private var status: BluetoothGattCharacteristic? = null
        private var buffer: BluetoothGattCharacteristic? = null
        private val toSubscribe = ArrayDeque<BluetoothGattCharacteristic>()
        private var statusValue = ByteArray(0)
        private val writes = ArrayDeque<ByteArray>()
        private var writing = false

        private val scanTimeout = Runnable { fail("the box was not found: is it switched on and near?") }
        private val scan = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post {
                    if (over || gatt != null) return@post
                    guard {
                        stopScan()
                        device = result.device
                        connect(result.device)
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                handler.post { fail("scan failed ($errorCode)") }
            }
        }

        /** An attempt Android refuses (no permission, Bluetooth just switched off) is a failed one. */
        fun guard(work: () -> Unit) {
            try {
                work()
            } catch (e: SecurityException) {
                fail("the app may not use Bluetooth: allow \"Nearby devices\"")
            } catch (e: IllegalStateException) {
                fail(e.message ?: "Bluetooth is not available")
            }
        }

        fun begin() {
            val bt = adapter ?: return failLater("this phone has no Bluetooth")
            if (!bt.isEnabled) return failLater("Bluetooth is off")
            val known = device
            if (known != null) return connect(known)
            val scanner = bt.bluetoothLeScanner ?: return failLater("Bluetooth is off")
            handler.postDelayed(scanTimeout, SCAN_MS)
            scanner.startScan(
                listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid.fromString(SERVICE_UUID)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(),
                scan,
            )
        }

        private fun stopScan() {
            handler.removeCallbacks(scanTimeout)
            try {
                adapter?.bluetoothLeScanner?.stopScan(scan)
            } catch (e: SecurityException) {
                // the permission is gone, and the scan with it
            } catch (e: IllegalStateException) {
                // Bluetooth is off, and so is the scan
            }
        }

        private fun connect(d: BluetoothDevice) {
            gatt = d.connectGatt(context, false, this, BluetoothDevice.TRANSPORT_LE, BluetoothDevice.PHY_LE_1M_MASK, handler)
            if (gatt == null) failLater("cannot connect")
        }

        /** Not from inside [open]: its caller has not finished yet. */
        private fun failLater(reason: String) {
            handler.post { fail(reason) }
        }

        private fun fail(reason: String) {
            if (over) return
            if (step != Step.READY && ++failures >= FORGET_AFTER) device = null
            end()
            listener.onClosed(reason)
        }

        fun end() {
            if (over) return
            over = true
            stopScan()
            try {
                gatt?.disconnect()
                gatt?.close()
            } catch (e: SecurityException) {
                // the permission is gone, and the connection with it
            }
        }

        private fun check(ok: Boolean, what: String) {
            if (!ok) fail("$what was refused")
        }

        /** Runs [next] when [status] is good and this attempt still counts. */
        private fun answered(what: String, code: Int, next: () -> Unit) {
            if (over) return
            if (code != BluetoothGatt.GATT_SUCCESS) return fail("$what failed ($code)")
            guard(next)
        }

        override fun onConnectionStateChange(g: BluetoothGatt, code: Int, newState: Int) {
            if (over) return
            if (newState == BluetoothProfile.STATE_DISCONNECTED || code != BluetoothGatt.GATT_SUCCESS) {
                return fail(if (step == Step.READY) "link lost" else "no connection ($code)")
            }
            if (newState != BluetoothProfile.STATE_CONNECTED) return
            guard {
                g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                check(g.discoverServices(), "reading the services")
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, code: Int) = answered("reading the services", code) {
            val service = g.getService(UUID.fromString(SERVICE_UUID))
            fun find(uuid: String) = service?.getCharacteristic(UUID.fromString(uuid))
            val imu = find(IMU_UUID)
            val st = find(STATUS_UUID)
            val buf = find(BUFFER_UUID)
            control = find(CONTROL_UUID)
            status = st
            buffer = buf
            if (imu == null || st == null || buf == null || control == null) {
                fail("the box's firmware is too old for this app: flash it again")
            } else {
                toSubscribe.addAll(listOf(imu, st, buf))
                step = Step.MTU
                check(g.requestMtu(MTU), "a larger packet size")
            }
        }

        // The box asks for an exchange too: only the first answer after our request counts.
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, code: Int) {
            if (over || step != Step.MTU) return
            if (code != BluetoothGatt.GATT_SUCCESS || mtu < MIN_MTU) return fail("the packet size is too small ($mtu)")
            step = Step.SUBSCRIBE
            guard { subscribeNext(g) }
        }

        private fun subscribeNext(g: BluetoothGatt) {
            val c = toSubscribe.removeFirstOrNull()
            if (c == null) {
                step = Step.READ_STATUS
                return check(g.readCharacteristic(status), "reading the status")
            }
            val d = c.getDescriptor(CCCD) ?: return fail("the box does not notify")
            check(g.setCharacteristicNotification(c, true) && write(g, d), "subscribing")
        }

        @Suppress("DEPRECATION")
        private fun write(g: BluetoothGatt, d: BluetoothGattDescriptor): Boolean {
            val on = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            if (Build.VERSION.SDK_INT >= 33) return g.writeDescriptor(d, on) == BluetoothStatusCodes.SUCCESS
            d.value = on
            return g.writeDescriptor(d)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, code: Int) =
            answered("subscribing", code) { subscribeNext(g) }

        // Android 13 and later call the four-argument forms, 12 the three-argument ones.
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, code: Int) =
            answered("reading", code) { read(g, value) }

        @Deprecated("Android 12")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, code: Int) =
            answered("reading", code) { read(g, c.value ?: ByteArray(0)) }

        private fun read(g: BluetoothGatt, value: ByteArray) {
            when (step) {
                Step.READ_STATUS -> {
                    statusValue = value.copyOf()
                    step = Step.READ_BUFFER
                    check(g.readCharacteristic(buffer), "reading the buffer state")
                }
                Step.READ_BUFFER -> {
                    step = Step.READY
                    failures = 0
                    listener.onReady(statusValue, value.copyOf())
                }
                else -> {}
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) =
            notified(c, value)

        @Deprecated("Android 12")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) =
            notified(c, c.value ?: ByteArray(0))

        private fun notified(c: BluetoothGattCharacteristic, value: ByteArray) {
            if (over || step != Step.READY) return
            val bytes = value.copyOf()
            when (c.uuid.toString()) {
                IMU_UUID -> listener.onImu(bytes)
                STATUS_UUID -> listener.onStatus(bytes)
                BUFFER_UUID -> listener.onBuffer(bytes)
            }
        }

        fun write(bytes: ByteArray) {
            if (over || step != Step.READY) return
            writes.addLast(bytes)
            writeNext()
        }

        @Suppress("DEPRECATION")
        private fun writeNext() {
            val g = gatt ?: return
            val c = control ?: return
            if (writing) return
            val bytes = writes.removeFirstOrNull() ?: return
            writing = true
            val ok = if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                c.value = bytes
                g.writeCharacteristic(c)
            }
            if (!ok) failLater("a command was refused")
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, code: Int) =
            answered("a command", code) {
                writing = false
                writeNext()
            }
    }

    private companion object {
        val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
        const val MTU = 247

        /** A 28-byte status needs 3 more; an MTU that small would carry one sample a packet. */
        const val MIN_MTU = 31
        const val SCAN_MS = 15_000L

        /** After that many failed attempts in a row the box is looked for again. */
        const val FORGET_AFTER = 3
    }
}
