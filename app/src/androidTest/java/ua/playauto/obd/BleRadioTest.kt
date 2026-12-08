package ua.playauto

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.*
import android.bluetooth.BluetoothGattCharacteristic as Characteristic
import android.bluetooth.le.*
import android.os.Build
import android.os.ParcelUuid
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** On two isolated API 33+ emulators sharing a virtual radio, run with the instrumentation
 * argument elmRadio=peripheral first, then elmRadio=client on the other. Skipped by default. */
@RunWith(AndroidJUnit4::class)
@SuppressLint("MissingPermission", "NewApi")
class BleRadioTest {
    private val marker = UUID.fromString("eb099a30-f891-4d87-bc83-d947cba701ac")
    private fun short(id: String) = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")
    private val inst get() = InstrumentationRegistry.getInstrumentation()
    private val ctx get() = inst.targetContext
    private val manager get() = ctx.getSystemService(BluetoothManager::class.java)

    private fun setup(role: String, permission: String) {
        assumeTrue(Build.VERSION.SDK_INT >= 33 && InstrumentationRegistry.getArguments().getString("elmRadio") == role)
        for (p in listOf(Manifest.permission.BLUETOOTH_CONNECT, permission)) {
            inst.uiAutomation.grantRuntimePermission(ctx.packageName, p)
        }
        assertTrue("Enable Bluetooth on the two test emulators", manager.adapter.isEnabled)
    }

    @Test fun syntheticElmPeripheral() {
        setup("peripheral", Manifest.permission.BLUETOOTH_ADVERTISE)
        val service = BluetoothGattService(short("fff0"), BluetoothGattService.SERVICE_TYPE_PRIMARY)
        val tx = Characteristic(short("fff1"), Characteristic.PROPERTY_NOTIFY, 0)
        val rx = Characteristic(short("fff2"), Characteristic.PROPERTY_WRITE, Characteristic.PERMISSION_WRITE)
        val cccd = BluetoothGattDescriptor(short("2902"), BluetoothGattDescriptor.PERMISSION_WRITE)
        tx.addDescriptor(cccd)
        service.addCharacteristic(tx)
        service.addCharacteristic(rx)

        val installed = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        lateinit var server: BluetoothGattServer
        var subscribed = false
        var sentSpeed = false
        val remaining = ArrayDeque<ByteArray>()
        fun sendChunk(peer: BluetoothDevice) {
            remaining.removeFirstOrNull()?.let { bytes ->
                check(server.notifyCharacteristicChanged(peer, tx, false, bytes) == BluetoothStatusCodes.SUCCESS)
            }
        }
        val callback = object : BluetoothGattServerCallback() {
            override fun onServiceAdded(status: Int, service: BluetoothGattService) {
                if (status == BluetoothGatt.GATT_SUCCESS) installed.countDown()
            }
            override fun onDescriptorWriteRequest(d: BluetoothDevice, id: Int, desc: BluetoothGattDescriptor,
                prepared: Boolean, response: Boolean, offset: Int, value: ByteArray) {
                subscribed = desc.uuid == cccd.uuid && value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                if (response) server.sendResponse(d, id, if (subscribed) 0 else BluetoothGatt.GATT_FAILURE, 0, null)
            }
            @Synchronized override fun onCharacteristicWriteRequest(d: BluetoothDevice, id: Int, c: Characteristic,
                prepared: Boolean, response: Boolean, offset: Int, value: ByteArray) {
                val command = value.toString(Charsets.US_ASCII).trim()
                val reply = when (command) {
                    "ATZ" -> "ELM327 v1.5"
                    "ATE0", "ATL0", "ATS1", "ATH1", "ATCAF1", "ATSP0" -> "OK"
                    "0100" -> "SEARCHING...7E8 8 06 41 00 10 09 80 00 00"
                    "010D" -> { sentSpeed = true; "7E8 41 0D 32" }
                    "0104" -> "7E8 03 41 04 99"
                    "0110" -> "7E8 04 41 10 02 71"
                    "0111" -> "7E8 03 41 11 00"
                    else -> "?"
                }
                if (response) server.sendResponse(d, id, if (subscribed) 0 else BluetoothGatt.GATT_FAILURE, 0, null)
                if (subscribed) {
                    remaining.addAll((reply + "\r>").chunked(12).map { it.toByteArray(Charsets.US_ASCII) })
                    sendChunk(d)
                }
            }
            @Synchronized override fun onNotificationSent(d: BluetoothDevice, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS) sendChunk(d)
            }
            override fun onConnectionStateChange(d: BluetoothDevice, status: Int, newState: Int) {
                if (newState == BluetoothProfile.STATE_DISCONNECTED && sentSpeed) disconnected.countDown()
            }
        }
        server = requireNotNull(manager.openGattServer(ctx, callback))
        val advertiser = requireNotNull(manager.adapter.bluetoothLeAdvertiser)
        val advertising = CountDownLatch(1)
        val adv = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings) = advertising.countDown()
            override fun onStartFailure(errorCode: Int) { Log.e("PlayAutoRadio", "Advertising failed: $errorCode") }
        }
        try {
            assertTrue(server.addService(service))
            assertTrue("GATT service registration", installed.await(5, TimeUnit.SECONDS))
            advertiser.startAdvertising(AdvertiseSettings.Builder().setConnectable(true)
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY).build(),
                AdvertiseData.Builder().addServiceUuid(ParcelUuid(marker)).build(), adv)
            assertTrue("Peripheral advertising", advertising.await(5, TimeUnit.SECONDS))
            Log.i("PlayAutoRadio", "Test peripheral ready")
            assertTrue("Client read speed and disconnected", disconnected.await(75, TimeUnit.SECONDS))
        } finally {
            advertiser.stopAdvertising(adv)
            server.close()
        }
    }

    @Test fun findAndReadSyntheticElm() = runBlocking {
        setup("client", Manifest.permission.BLUETOOTH_SCAN)
        val scanner = requireNotNull(manager.adapter.bluetoothLeScanner)
        val address = CompletableDeferred<String>()
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, result: ScanResult) { address.complete(result.device.address) }
            override fun onScanFailed(code: Int) { address.completeExceptionally(AssertionError("Scan failed: $code")) }
        }
        val peer = try {
            scanner.startScan(listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(marker)).build()),
                ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
            withTimeout(15_000) { address.await() }
        } finally {
            scanner.stopScan(callback)
        }
        val expected = mapOf(Pid.SPEED to 50.0, Pid.LOAD to 60.0, Pid.MAF to 6.25, Pid.THROTTLE to 0.0)
        val samples = mutableMapOf<Pid, Double>()
        val complete = CompletableDeferred<Unit>()
        val collector = launch {
            collectObd(ctx, peer, true, EcuSelection(), { assertEquals(expected.keys, it) },
                { pid, value ->
                    samples[pid] = value
                    if (samples.keys == expected.keys) complete.complete(Unit)
                }, { _, reason -> fail(reason) })
        }
        try {
            withTimeout(35_000) { complete.await() }
            assertEquals(expected, samples)
        } finally {
            collector.cancelAndJoin()
        }
    }
}
