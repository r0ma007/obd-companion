package com.roman.obdcompanion

import android.bluetooth.BluetoothGattCharacteristic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BLE write-type choice by characteristic properties (v1.6.5). */
class TransportTest {

    @Test fun writeTypeMatchesCharacteristicProperties() {
        val noResp = BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE
        val write = BluetoothGattCharacteristic.PROPERTY_WRITE
        // Supports no-response (alone or with write): fast path.
        assertEquals(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            BleWriteLogic.writeType(noResp))
        assertEquals(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE,
            BleWriteLogic.writeType(noResp or write))
        assertFalse(BleWriteLogic.needsResponse(noResp or write))
        // WRITE only (CC2541/HM-10 style): must write with response,
        // a hard-coded NO_RESPONSE write is silently dropped there.
        assertEquals(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            BleWriteLogic.writeType(write))
        assertTrue(BleWriteLogic.needsResponse(write))
        // Unrelated properties do not change the choice.
        assertEquals(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            BleWriteLogic.writeType(write or BluetoothGattCharacteristic.PROPERTY_NOTIFY))
    }
}
