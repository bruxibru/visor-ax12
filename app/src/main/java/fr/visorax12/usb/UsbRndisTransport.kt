package fr.visorax12.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import fr.visorax12.net.RndisException
import fr.visorax12.net.RndisTransport

/**
 * La carte réseau du masque, vue par l'USB d'Android.
 *
 * Ne prend QUE les deux interfaces réseau (RNDIS contrôle et données). Les
 * interfaces « propres au fabricant » et le stockage ne sont jamais ouverts.
 */
class UsbRndisTransport private constructor(
    private val connection: UsbDeviceConnection,
    private val control: UsbInterface,
    private val data: UsbInterface,
    private val bulkInEndpoint: UsbEndpoint,
    private val bulkOutEndpoint: UsbEndpoint,
) : RndisTransport, AutoCloseable {

    override fun sendCommand(message: ByteArray) {
        // SEND_ENCAPSULATED_COMMAND : requête de classe, vers l'interface de contrôle.
        val n = connection.controlTransfer(0x21, 0x00, 0, control.id, message, message.size, TIMEOUT_MS)
        if (n != message.size) throw RndisException("commande non envoyée (code $n)")
    }

    override fun readResponse(maxSize: Int): ByteArray {
        // GET_ENCAPSULATED_RESPONSE.
        val buffer = ByteArray(maxSize)
        val n = connection.controlTransfer(0xA1, 0x01, 0, control.id, buffer, maxSize, TIMEOUT_MS)
        return if (n <= 0) ByteArray(0) else buffer.copyOf(n)
    }

    override fun bulkOut(data: ByteArray) {
        val n = connection.bulkTransfer(bulkOutEndpoint, data, data.size, TIMEOUT_MS)
        if (n != data.size) throw RndisException("trame non envoyée (code $n)")
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
        val n = connection.bulkTransfer(bulkInEndpoint, buffer, buffer.size, timeoutMs)
        return if (n < 0) 0 else n
    }

    override fun close() {
        connection.releaseInterface(data)
        connection.releaseInterface(control)
        connection.close()
    }

    companion object {
        const val TIMEOUT_MS = 1000

        /** Ouvre l'appareil et prend ses deux interfaces réseau, et elles seules. */
        fun open(manager: UsbManager, device: UsbDevice): UsbRndisTransport {
            var control: UsbInterface? = null
            var data: UsbInterface? = null
            for (i in 0 until device.interfaceCount) {
                val itf = device.getInterface(i)
                if (control == null &&
                    UsbReport.isRndisControl(itf.interfaceClass, itf.interfaceSubclass, itf.interfaceProtocol)
                ) {
                    control = itf
                } else if (control != null && data == null && UsbReport.isCdcData(itf.interfaceClass)) {
                    data = itf
                }
            }
            if (control == null || data == null) throw RndisException("pas d'interface réseau RNDIS sur cet appareil")
            var bulkIn: UsbEndpoint? = null
            var bulkOut: UsbEndpoint? = null
            for (e in 0 until data.endpointCount) {
                val ep = data.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) bulkIn = ep else bulkOut = ep
            }
            if (bulkIn == null || bulkOut == null) throw RndisException("canal de données incomplet")
            val connection = manager.openDevice(device) ?: throw RndisException("ouverture USB refusée")
            // Aucun pilote du noyau n'est sur ces deux interfaces : pas besoin de forcer.
            if (!connection.claimInterface(control, false) || !connection.claimInterface(data, false)) {
                connection.close()
                throw RndisException("interfaces réseau déjà prises par autre chose")
            }
            return UsbRndisTransport(connection, control, data, bulkIn, bulkOut)
        }
    }
}
