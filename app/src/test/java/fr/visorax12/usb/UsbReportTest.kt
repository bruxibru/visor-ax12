package fr.visorax12.usb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbReportTest {
    @Test
    fun gogglesAreKnownByTheirUsbIds() {
        assertTrue(UsbReport.isGoggles(0x2CA3, 0x0020))
        assertFalse(UsbReport.isGoggles(0x0E8D, 0x2005))
    }

    @Test
    fun onlyNetworkInterfacesAreNamedAsNetwork() {
        assertTrue(UsbReport.isRndisControl(0xE0, 0x01, 0x03))
        assertTrue(UsbReport.isRndisControl(0x02, 0x02, 0xFF))
        assertFalse(UsbReport.isRndisControl(0xFF, 0x42, 0x01))
        assertTrue(UsbReport.isCdcData(0x0A))
        assertEquals("propre au fabricant — on n'y touche pas", UsbReport.role(0xFF, 0x00, 0x00))
    }
}
