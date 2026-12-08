package ua.playauto

import android.bluetooth.BluetoothGattCharacteristic as C
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BleTransportTest {
    private fun select(service: String, vararg chars: Pair<String, Int>): UartProfile? {
        val characteristics = chars.associate { (id, flags) -> bleUuid(id) to flags }
        return uartProfile { s, c -> if (s == bleUuid(service)) characteristics[c] else null }
    }

    @Test fun knownProfilesUseExpectedEndpointsAndProperties() {
        val notify = C.PROPERTY_NOTIFY
        val write = C.PROPERTY_WRITE
        val both = notify or write
        for ((service, rx, tx) in listOf(
            Triple("fff0", "fff1", "fff2"),
            Triple("ffe0", "ffe1", "ffe1"),
            Triple("ffe0", "ffe1", "ffe2"),
            Triple("18f0", "2af0", "2af1"),
            Triple("6e400001-b5a3-f393-e0a9-e50e24dcca9e", "6e400003-b5a3-f393-e0a9-e50e24dcca9e",
                "6e400002-b5a3-f393-e0a9-e50e24dcca9e"),
            Triple("e7810a71-73ae-499d-8c15-faa9aef0c3f2", "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f",
                "bef8d6c9-9c21-4c9e-b632-bd58c1009f9f")
        )) {
            val expected = UartProfile(bleUuid(service), bleUuid(rx), bleUuid(tx))
            val actual = if (rx == tx) select(service, rx to both)
                else select(service, rx to C.PROPERTY_INDICATE, tx to C.PROPERTY_WRITE_NO_RESPONSE)
            assertEquals(expected, actual)
        }
    }

    @Test fun rejectsUnrelatedMissingOrReversedEndpoints() {
        val notify = C.PROPERTY_NOTIFY
        val write = C.PROPERTY_WRITE
        assertNull(select("180f", "fff1" to notify, "fff2" to write))
        assertNull(select("fff0", "fff1" to notify))
        assertNull(select("fff0", "fff1" to write, "fff2" to notify))
        assertNull(select("ffe0", "ffe1" to C.PROPERTY_READ, "ffe2" to write))
        assertNull(select("fff0", "fff3" to notify, "fff4" to write))
    }
}
