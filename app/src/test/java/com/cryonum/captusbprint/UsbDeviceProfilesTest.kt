package com.cryonum.captusbprint

import com.cryonum.captusbprint.usb.UsbDeviceProfiles
import org.junit.Assert.*
import org.junit.Test

class UsbDeviceProfilesTest {
    @Test fun identifiesCanonLbp2900ByExactUsbId() {
        val profile = UsbDeviceProfiles.identify(0x04A9, 0x2676)
        assertNotNull(profile)
        assertEquals("Canon LBP2900", profile!!.modelName)
        assertEquals("CAPT", profile.protocolFamily)
        assertEquals(0x04A9, profile.vendorId)
        assertEquals(0x2676, profile.productId)
    }

    @Test fun openRejectsAmbiguousOrReplacedPrinterEvenAfterPermissionWasGranted() {
        fun selected(vararg candidates: String) = runCatching {
            UsbDeviceProfiles.requireSingle(candidates.toList(), "A") { it }
        }
        assertEquals("PRINTER_DISCONNECTED", selected().exceptionOrNull()?.message)
        assertEquals("A", selected("A").getOrThrow())
        assertEquals("PRINTER_MULTIPLE", selected("A", "B").exceptionOrNull()?.message)
        assertEquals("USB_DEVICE_CHANGED", selected("B").exceptionOrNull()?.message)
    }

    @Test fun unknownIdsAreNeverGuessedAsCanonLbp2900() {
        assertNull(UsbDeviceProfiles.identify(0x04A9, 0x0001))
        assertNull(UsbDeviceProfiles.identify(0x0000, 0x2676))
        assertNull(UsbDeviceProfiles.identify(0xFFFF, 0xFFFF))
    }
}
