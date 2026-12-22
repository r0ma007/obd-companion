package com.roman.obdcompanion

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothSocket
import android.content.Context
import java.io.IOException
import java.util.UUID

interface Transport {
    interface Listener {
        fun onData(bytes: ByteArray)
        fun onDisconnected(reason: String)
    }
    fun connect(address: String, listener: Transport.Listener): Boolean
    fun write(bytes: ByteArray): Boolean
    fun close()
}

@SuppressLint("MissingPermission")
class ClassicTransport(private val ctx: Context) : Transport {
    private var socket: BluetoothSocket? = null
    @Volatile private var closed = false
    override fun connect(address: String, listener: Transport.Listener): Boolean {
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return false
        val device: BluetoothDevice = try { adapter.getRemoteDevice(address) } catch (e: Exception) { return false }
        try { adapter.cancelDiscovery() } catch (e: Exception) {}
        val spp = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        var s: BluetoothSocket? = null
        try {
            s = device.createRfcommSocketToServiceRecord(spp); socket = s; s.connect()
        } catch (e: Exception) {
            try { s?.close() } catch (_: Exception) {}
            // Clone adapters often need raw RFCOMM channel 1.
            try {
                val m = device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                s = m.invoke(device, 1) as BluetoothSocket; socket = s; s.connect()
            } catch (e2: Exception) { return false }
        }
        socket = s; closed = false
        Thread {
            val buf = ByteArray(1024)
            try {
                val input = s!!.inputStream
                while (!closed) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) listener.onData(buf.copyOf(n))
                }
            } catch (e: IOException) { /* fallthrough */ }
            if (!closed) listener.onDisconnected("החיבור למתאם נותק")
        }.apply { isDaemon = true }.start()
        return true
    }
    override fun write(bytes: ByteArray): Boolean {
        val s = socket ?: return false
        return try { s.outputStream.write(bytes); s.outputStream.flush(); true }
        catch (e: Exception) { false }
    }
    override fun close() {
        closed = true
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }
}

/** Pure BLE write-type choice, unit-tested (v1.6.5). */
object BleWriteLogic {
    /**
     * Write-without-response only when the characteristic supports it;
     * some UART adapters (CC2541/HM-10 style) expose PROPERTY_WRITE
     * only, and a hard-coded NO_RESPONSE write fails silently there.
     */
    fun writeType(properties: Int): Int =
        if (properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT

    fun needsResponse(properties: Int): Boolean =
        writeType(properties) == BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
}

@SuppressLint("MissingPermission")
class BleTransport(private val ctx: Context) : Transport {
    private var gatt: BluetoothGatt? = null
    private var writeChar: BluetoothGattCharacteristic? = null
    @Volatile private var closed = false
    @Volatile private var ready = false
    // Write-with-response completion (v1.6.5): one chunk in flight.
    @Volatile private var writeLatch: java.util.concurrent.CountDownLatch? = null
    @Volatile private var writeStatus = BluetoothGatt.GATT_FAILURE

    override fun connect(address: String, listener: Transport.Listener): Boolean {
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter ?: return false
        val device = try { adapter.getRemoteDevice(address) } catch (e: Exception) { return false }
        closed = false; ready = false
        val latch = java.util.concurrent.CountDownLatch(1)
        val okRef = java.util.concurrent.atomic.AtomicBoolean(false)
        val cccdLatch = java.util.concurrent.CountDownLatch(1)
        val cb = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    try { g.discoverServices() } catch (e: Exception) { latch.countDown() }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (!closed) listener.onDisconnected("חיבור BLE נותק")
                    latch.countDown()
                }
            }
            override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
                // Prefer known ELM327 BLE pairs; otherwise any notify+write pair.
                val known = listOf(
                    "0000fff0-0000-1000-8000-00805f9b34fb" to ("0000fff1-0000-1000-8000-00805f9b34fb" to "0000fff2-0000-1000-8000-00805f9b34fb"),
                    "000018f0-0000-1000-8000-00805f9b34fb" to ("00002af0-0000-1000-8000-00805f9b34fb" to "00002af1-0000-1000-8000-00805f9b34fb"),
                    "6e400001-b5a3-f393-e0a9-e50e24dcca9e" to ("6e400003-b5a3-f393-e0a9-e50e24dcca9e" to "6e400002-b5a3-f393-e0a9-e50e24dcca9e")
                )
                var notifyChar: BluetoothGattCharacteristic? = null
                for ((svc, pair) in known) {
                    val service = g.getService(UUID.fromString(svc)) ?: continue
                    notifyChar = service.getCharacteristic(UUID.fromString(pair.first))
                    writeChar = service.getCharacteristic(UUID.fromString(pair.second))
                    if (notifyChar != null && writeChar != null) break
                    notifyChar = null; writeChar = null
                }
                if (notifyChar == null) {
                    for (service in g.services) for (ch in service.characteristics) {
                        if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0 && notifyChar == null) notifyChar = ch
                        if ((ch.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) != 0 && writeChar == null) writeChar = ch
                    }
                }
                val nc = notifyChar
                if (nc != null && writeChar != null) {
                    g.setCharacteristicNotification(nc, true)
                    val cccd = nc.getDescriptor(UUID.fromString("00002902-0000-1000-8000-00805f9b34fb"))
                    if (cccd != null) {
                        @Suppress("DEPRECATION") cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                        @Suppress("DEPRECATION") g.writeDescriptor(cccd)
                        // ready/ok are set in onDescriptorWrite once the
                        // adapter confirms notifications are actually on.
                    } else { okRef.set(true); ready = true; cccdLatch.countDown() }
                }
                latch.countDown()
            }
            @Deprecated("deprecated")
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
                @Suppress("DEPRECATION") val v = ch.value
                if (v != null && v.isNotEmpty()) listener.onData(v)
            }
            @Deprecated("deprecated")
            override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) { okRef.set(true); ready = true }
                cccdLatch.countDown()
            }
            override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
                if (value.isNotEmpty()) listener.onData(value)
            }
            override fun onCharacteristicWrite(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
                writeStatus = status; writeLatch?.countDown()
            }
        }
        gatt = device.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        val discovered = latch.await(15, java.util.concurrent.TimeUnit.SECONDS)
        if (discovered && writeChar != null && !ready)
            cccdLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)
        val success = okRef.get() && ready && !closed
        if (!success) {
            // Never leak a half-open GATT: late callbacks would mutate a
            // connection the caller already abandoned.
            closed = true; ready = false; writeChar = null
            try { gatt?.disconnect() } catch (_: Exception) {}
            try { gatt?.close() } catch (_: Exception) {}
            gatt = null
        }
        return success
    }
    override fun write(bytes: ByteArray): Boolean {
        val g = gatt ?: return false; val ch = writeChar ?: return false
        // v1.6.5: match the write type to the characteristic. A
        // WRITE-only characteristic silently drops NO_RESPONSE writes.
        val type = BleWriteLogic.writeType(ch.properties)
        val withResponse = BleWriteLogic.needsResponse(ch.properties)
        var off = 0
        while (off < bytes.size) {
            val chunk = bytes.copyOfRange(off, minOf(off + 20, bytes.size)); off += chunk.size
            val latch = if (withResponse) java.util.concurrent.CountDownLatch(1) else null
            if (latch != null) { writeStatus = BluetoothGatt.GATT_FAILURE; writeLatch = latch }
            val sent = try {
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    g.writeCharacteristic(ch, chunk, type) == BluetoothGatt.GATT_SUCCESS
                } else {
                    @Suppress("DEPRECATION") ch.value = chunk
                    ch.writeType = type
                    @Suppress("DEPRECATION") g.writeCharacteristic(ch)
                }
            } catch (e: Exception) { false }
            if (!sent) { writeLatch = null; return false }
            if (latch != null) {
                // One chunk in flight: wait for the adapter's ack
                // (bounded, so a dead link cannot wedge the poller).
                val acked = latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                writeLatch = null
                if (!acked || writeStatus != BluetoothGatt.GATT_SUCCESS || closed) return false
            } else Thread.sleep(30)
        }
        return true
    }
    override fun close() {
        closed = true; ready = false
        writeLatch?.countDown() // unblock a waiting write-with-response
        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null; writeChar = null
    }
}
