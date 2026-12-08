package ua.playauto

import android.bluetooth.BluetoothDevice
import org.junit.Assert.assertEquals
import org.junit.Test

class AdapterChoicesTest {
    private val list = AdapterChoices(setOf("car", "bridge"))

    @Test fun combinesBondedAndDiscoveredWithoutLosingNameOrBond() {
        list.add("elm", "OBD", BluetoothDevice.DEVICE_TYPE_LE, true)
        list.add("elm", null, BluetoothDevice.DEVICE_TYPE_LE, false)
        assertEquals(listOf(AdapterChoice("elm", "OBD", true, true)), list.rows)
    }

    @Test fun excludesBothCarDevicesAndKeepsBothTransportsForDualDevice() {
        list.add("Car", "Radio", BluetoothDevice.DEVICE_TYPE_CLASSIC, true)
        list.add("Bridge", "CarlinKit", BluetoothDevice.DEVICE_TYPE_LE, true)
        list.add("elm", "OBD", BluetoothDevice.DEVICE_TYPE_DUAL, false)
        assertEquals(listOf(false, true), list.rows.map { it.ble })
        assertEquals(listOf("elm", "elm"), list.rows.map { it.address })
    }

    @Test fun separateLeAndClassicReportsMergeAndRescanDropsOnlyUnpaired() {
        list.add("A", "OBD", BluetoothDevice.DEVICE_TYPE_LE, false)
        list.add("A", null, BluetoothDevice.DEVICE_TYPE_CLASSIC, false)
        list.add("B", "Paired", BluetoothDevice.DEVICE_TYPE_LE, true)
        assertEquals(listOf(false, true, true), list.rows.map { it.ble })
        list.dropNearby()
        assertEquals(listOf("B"), list.rows.map { it.address })
    }

    @Test fun unknownIsSelectableAndResolvedWhenTypeBecomesKnown() {
        list.add("elm", "elm", BluetoothDevice.DEVICE_TYPE_UNKNOWN, true)
        assertEquals(listOf(false, true), list.rows.map { it.ble })
        list.add("elm", "OBD", BluetoothDevice.DEVICE_TYPE_CLASSIC, false)
        assertEquals(listOf(AdapterChoice("elm", "OBD", false, true)), list.rows)
    }
}
