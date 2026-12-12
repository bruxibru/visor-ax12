package fr.visorax12

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import fr.visorax12.net.Arp
import fr.visorax12.net.RndisSession
import fr.visorax12.usb.UsbRndisTransport

/**
 * Étape 4 : ouvrir la carte réseau du masque et lui demander son adresse.
 *
 * Ce qui est envoyé au masque, et rien d'autre :
 * - les trois messages d'ouverture RNDIS ;
 * - une question ARP « qui a 192.168.60.2 ? ».
 * Puis on écoute quelques secondes et on referme.
 */
object NetworkTest {
    const val OUR_IP = "192.168.60.1"
    const val GOGGLES_IP = "192.168.60.2"

    fun run(manager: UsbManager, device: UsbDevice, say: (String) -> Unit) {
        val transport = try {
            UsbRndisTransport.open(manager, device)
        } catch (e: Exception) {
            say("ÉCHEC à l'ouverture USB : ${e.message}")
            return
        }
        try {
            val session = RndisSession(transport)
            session.open()
            say("Carte réseau ouverte. Adresse matérielle ${session.macText}, transfert max ${session.maxTransfer} octets.")
            val us = Arp.ip(OUR_IP)
            val goggles = Arp.ip(GOGGLES_IP)
            var frames = 0
            var found: ByteArray? = null
            val end = SystemClock.elapsedRealtime() + 5000
            var nextAsk = 0L
            while (SystemClock.elapsedRealtime() < end && found == null) {
                val now = SystemClock.elapsedRealtime()
                if (now >= nextAsk) {
                    session.send(Arp.request(session.mac, us, goggles))
                    nextAsk = now + 1000
                }
                for (frame in session.receive(200)) {
                    frames++
                    Arp.replyFrom(frame, goggles)?.let { found = it }
                }
            }
            val answer = found
            if (answer != null) {
                say("Le masque répond en $GOGGLES_IP (adresse matérielle ${answer.joinToString(":") { "%02x".format(it) }}).")
                say("ÉTAPE 4 RÉUSSIE : le réseau du masque marche depuis l'appli.")
            } else {
                say("Pas de réponse ARP du masque en 5 s ($frames trames reçues).")
            }
        } catch (e: Exception) {
            say("ÉCHEC : ${e.javaClass.simpleName} ${e.message}")
        } finally {
            transport.close()
            say("Carte réseau refermée.")
        }
    }
}
