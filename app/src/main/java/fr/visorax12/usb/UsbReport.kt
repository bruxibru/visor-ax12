package fr.visorax12.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice

/**
 * Étape 3 : description d'un appareil USB, en lecture seule.
 *
 * Tout vient de ce qu'Android a déjà lu au branchement. Rien n'est envoyé à
 * l'appareil, aucune interface n'est prise.
 */
object UsbReport {
    const val GOGGLES_VENDOR = 0x2CA3
    const val GOGGLES_PRODUCT = 0x0020

    fun isGoggles(vendor: Int, product: Int): Boolean =
        vendor == GOGGLES_VENDOR && product == GOGGLES_PRODUCT

    /** Interface « contrôle » RNDIS : classe 0xE0/1/3 (ou l'ancienne 0x02/2/0xFF). */
    fun isRndisControl(cls: Int, sub: Int, proto: Int): Boolean =
        (cls == 0xE0 && sub == 0x01 && proto == 0x03) || (cls == 0x02 && sub == 0x02 && proto == 0xFF)

    /** Interface « données » : classe 0x0A (CDC Data). */
    fun isCdcData(cls: Int): Boolean = cls == 0x0A

    fun role(cls: Int, sub: Int, proto: Int): String = when {
        isRndisControl(cls, sub, proto) -> "réseau RNDIS (contrôle)"
        isCdcData(cls) -> "réseau (données)"
        cls == 0xFF -> "propre au fabricant — on n'y touche pas"
        cls == 0x08 -> "stockage"
        cls == 0x03 -> "clavier / souris"
        cls == 0x01 -> "audio"
        else -> "autre"
    }

    fun describe(device: UsbDevice): String {
        val out = StringBuilder()
        val goggles = isGoggles(device.vendorId, device.productId)
        out.append("%04x:%04x %s %s%s\n".format(
            device.vendorId, device.productId,
            device.manufacturerName ?: "?", device.productName ?: "?",
            if (goggles) "  ← MASQUE (Visor)" else "",
        ))
        for (i in 0 until device.interfaceCount) {
            val itf = device.getInterface(i)
            out.append("  interface %d : classe %02x/%02x/%02x — %s%s\n".format(
                itf.id, itf.interfaceClass, itf.interfaceSubclass, itf.interfaceProtocol,
                role(itf.interfaceClass, itf.interfaceSubclass, itf.interfaceProtocol),
                itf.name?.let { " « $it »" } ?: "",
            ))
            for (e in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(e)
                val type = when (ep.type) {
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> "bulk"
                    UsbConstants.USB_ENDPOINT_XFER_INT -> "interruption"
                    UsbConstants.USB_ENDPOINT_XFER_ISOC -> "isochrone"
                    else -> "contrôle"
                }
                val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "entrée" else "sortie"
                out.append("      point %02x : %s, %s, %d octets\n".format(ep.address, type, dir, ep.maxPacketSize))
            }
        }
        return out.toString()
    }
}
