package ua.playauto

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic as Char
import android.bluetooth.BluetoothGattDescriptor as Descriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

internal fun bleUuid(id: String): UUID = UUID.fromString(
    if (id.length == 4) "0000$id-0000-1000-8000-00805f9b34fb" else id
)

internal data class UartProfile(val service: UUID, val receive: UUID, val send: UUID)
private fun uart(service: String, receive: String, send: String = receive) =
    UartProfile(bleUuid(service), bleUuid(receive), bleUuid(send))

private val profiles = listOf(
    uart("fff0", "fff1", "fff2"),
    uart("ffe0", "ffe1", "ffe2"),
    uart("ffe0", "ffe1"),
    uart("18f0", "2af0", "2af1"),
    uart("e7810a71-73ae-499d-8c15-faa9aef0c3f2", "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f"),
    uart("6e400001-b5a3-f393-e0a9-e50e24dcca9e", "6e400003-b5a3-f393-e0a9-e50e24dcca9e",
        "6e400002-b5a3-f393-e0a9-e50e24dcca9e")
)
private val cccd = bleUuid("2902")
private const val MAX_TRACED_SERVICES = 12
private const val MAX_TRACED_CHARACTERISTICS = 8

private fun UUID.traceId(): String {
    val id = toString()
    if (id.endsWith("-0000-1000-8000-00805f9b34fb")) return id.take(8).removePrefix("0000")
    if (profiles.any { this == it.service || this == it.receive || this == it.send }) return id
    return id.take(8) + "…"
}

// Look up exact endpoints within one service instance. Do not probe writable characteristics
// on unrelated devices. The subsequent ELM handshake still has to identify the adapter.
internal fun uartProfile(properties: (UUID, UUID) -> Int?): UartProfile? = profiles.firstOrNull {
    val receive = properties(it.service, it.receive) ?: 0
    val send = properties(it.service, it.send) ?: 0
    receive and (Char.PROPERTY_NOTIFY or Char.PROPERTY_INDICATE) != 0 &&
        send and (Char.PROPERTY_WRITE or Char.PROPERTY_WRITE_NO_RESPONSE) != 0
}

@SuppressLint("MissingPermission") // Caller checks CONNECT and translates SecurityException (including revocation).
@Suppress("DEPRECATION") // API 29–32 require the value-based GATT methods.
internal class BleTransport(
    private val context: Context,
    private val address: String,
    private val trace: (String) -> Unit = {}
) : ObdTransport {
    private val lock = Object()
    private var gatt: BluetoothGatt? = null
    private var receive: Char? = null
    private var send: Char? = null
    private var connected = false
    private var discovered = false
    private var subscribed = false
    private var wrote = false
    private var closed = false
    private var failure: String? = null
    private var receivedChunks = 0L
    private var sentChunks = 0L
    private val incoming = ArrayDeque<Byte>()

    // Called under lock. collectSession bounds each blocking operation and closes on timeout.
    private fun await(condition: () -> Boolean) {
        while (!closed && failure == null && !condition()) lock.wait()
        failure?.let { throw ObdFailure(it) }
        if (closed) throw ObdFailure("link")
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) = synchronized(lock) {
            trace("GATT connection state=$state status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS || state == BluetoothProfile.STATE_DISCONNECTED) {
                failure = if (subscribed) "link" else "ble_connect"
            } else if (state == BluetoothProfile.STATE_CONNECTED) connected = true
            lock.notifyAll()
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = synchronized(lock) {
            trace("GATT service discovery status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) discovered = true else failure = "ble_connect"
            lock.notifyAll()
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: Descriptor, status: Int) = synchronized(lock) {
            if (d.uuid != cccd || d.characteristic !== receive) return@synchronized
            trace("GATT CCCD completion status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) subscribed = true else failure = "ble_subscribe"
            lock.notifyAll()
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: Char, status: Int) = synchronized(lock) {
            if (c !== send) return@synchronized
            trace("GATT TX chunk=$sentChunks completion status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) wrote = true else failure = "ble_write"
            lock.notifyAll()
        }

        @Deprecated("Old API notification")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: Char) {
            c.value?.let { onData(c, it) }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: Char, value: ByteArray) = onData(c, value)
    }

    private fun onData(c: Char, value: ByteArray) = synchronized(lock) {
        if (closed || failure != null || c !== receive) return@synchronized
        receivedChunks++
        trace("GATT RX chunk=$receivedChunks bytes=${value.size} bufferedBefore=${incoming.size}")
        if (value.size > 8192 - incoming.size) failure = "malformed"
        else for (b in value) incoming.addLast(b)
        lock.notifyAll()
    }

    override fun connect() {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter?.isEnabled != true) throw ObdFailure("bluetooth_off")
        val device = adapter.getRemoteDevice(address)
        val g = synchronized(lock) {
            await { true }
            trace("GATT connecting transport=LE")
            (device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
                ?: throw ObdFailure("ble_connect")).also { gatt = it }
        }
        synchronized(lock) {
            await { connected }
            val discovering = g.discoverServices()
            trace("GATT discoverServices queued=$discovering")
            if (!discovering) throw ObdFailure("ble_connect")
            await { discovered }
            val services = g.services
            trace("GATT discovered services=${services.size}")
            for (service in services.take(MAX_TRACED_SERVICES)) {
                val chars = service.characteristics
                val endpoints = chars.joinToString(separator = ", ", limit = MAX_TRACED_CHARACTERISTICS,
                    truncated = "…(+${chars.size - MAX_TRACED_CHARACTERISTICS})") {
                    "${it.uuid.traceId()} properties=0x${it.properties.toString(16)}"
                }
                trace("GATT service=${service.uuid.traceId()} characteristics=${chars.size} [$endpoints]")
            }
            if (services.size > MAX_TRACED_SERVICES) {
                trace("GATT services omitted=${services.size - MAX_TRACED_SERVICES}")
            }
            fun endpoint(service: UUID, characteristic: UUID): Char? =
                services.singleOrNull { it.uuid == service }?.characteristics?.singleOrNull { it.uuid == characteristic }
            val profile = uartProfile { s, c -> endpoint(s, c)?.properties } ?: throw ObdFailure("ble_profile")
            val rx = endpoint(profile.service, profile.receive)!!
            receive = rx
            send = endpoint(profile.service, profile.send)!!
            trace("GATT selected service=${profile.service} rx=${profile.receive} tx=${profile.send}")
            val descriptor = rx.getDescriptor(cccd)
            trace("GATT CCCD present=${descriptor != null}")
            if (descriptor == null) throw ObdFailure("ble_subscribe")
            val notificationsEnabled = g.setCharacteristicNotification(rx, true)
            trace("GATT setCharacteristicNotification accepted=$notificationsEnabled")
            if (!notificationsEnabled) throw ObdFailure("ble_subscribe")
            val notify = rx.properties and Char.PROPERTY_NOTIFY != 0
            trace("GATT subscribing mode=${if (notify) "notify" else "indicate"}")
            val value = if (notify) Descriptor.ENABLE_NOTIFICATION_VALUE
                else Descriptor.ENABLE_INDICATION_VALUE
            val queued = if (Build.VERSION.SDK_INT >= 33) {
                val status = g.writeDescriptor(descriptor, value)
                trace("GATT writeDescriptor submission status=$status")
                status == BluetoothStatusCodes.SUCCESS
            } else {
                descriptor.value = value
                g.writeDescriptor(descriptor).also { trace("GATT writeDescriptor queued=$it") }
            }
            if (!queued) throw ObdFailure("ble_subscribe")
            await { subscribed }
        }
    }

    override val input = object : InputStream() {
        override fun read(): Int = synchronized(lock) {
            await { incoming.isNotEmpty() }
            incoming.removeFirst().toInt() and 255
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int = synchronized(lock) {
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            if (len == 0) return@synchronized 0
            await { incoming.isNotEmpty() }
            val count = minOf(len, incoming.size)
            repeat(count) { b[off + it] = incoming.removeFirst() }
            count
        }
    }

    override val output = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) = synchronized(lock) {
            if (off < 0 || len < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            await { subscribed }
            val g = gatt ?: throw ObdFailure("ble_connect")
            val c = send ?: throw ObdFailure("ble_profile")
            val type = if (c.properties and Char.PROPERTY_WRITE != 0) Char.WRITE_TYPE_DEFAULT
                else Char.WRITE_TYPE_NO_RESPONSE
            var i = off
            while (i < off + len) {
                // Default ATT MTU is 23, leaving 20 bytes for a write.
                val next = i + minOf(20, off + len - i)
                val bytes = b.copyOfRange(i, next)
                sentChunks++
                trace("GATT TX chunk=$sentChunks bytes=${bytes.size} writeType=$type")
                wrote = false
                val queued = if (Build.VERSION.SDK_INT >= 33) {
                    val status = g.writeCharacteristic(c, bytes, type)
                    trace("GATT writeCharacteristic submission status=$status")
                    status == BluetoothStatusCodes.SUCCESS
                } else {
                    c.writeType = type
                    c.value = bytes
                    g.writeCharacteristic(c).also { trace("GATT writeCharacteristic queued=$it") }
                }
                if (!queued) throw ObdFailure("ble_write")
                await { wrote }
                i = next
            }
        }
    }

    override fun close() {
        val g = synchronized(lock) {
            if (closed) return
            trace("GATT closing connected=$connected subscribed=$subscribed txChunks=$sentChunks rxChunks=$receivedChunks")
            closed = true
            incoming.clear()
            lock.notifyAll()
            gatt.also { gatt = null }
        }
        try {
            g?.close()
        } catch (_: SecurityException) {
            // Permission can be revoked while closing. All local I/O is already aborted.
        }
    }
}
