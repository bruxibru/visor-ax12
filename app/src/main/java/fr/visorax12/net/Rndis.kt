package fr.visorax12.net

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * RNDIS côté hôte : la carte réseau USB des Goggles 3, ouverte par l'appli
 * elle-même puisque le noyau de la radio n'a pas de pilote pour elle.
 *
 * Le protocole est court :
 * - sur le canal de contrôle, trois échanges (bonjour, « quelle est ton adresse »,
 *   « envoie-moi les paquets ») ;
 * - sur le canal de données, des trames Ethernet précédées d'un en-tête de 44 octets.
 *
 * Écrit d'après la spécification RNDIS de Microsoft (MS-RNDIS). Kotlin pur,
 * aucune dépendance Android : testable sur le Mac contre un faux appareil.
 */

/** Ce qu'il faut savoir faire sur l'USB. L'appli Android et le faux appareil des tests l'implémentent. */
interface RndisTransport {
    /** SEND_ENCAPSULATED_COMMAND sur l'interface de contrôle. */
    fun sendCommand(message: ByteArray)

    /** GET_ENCAPSULATED_RESPONSE : une réponse, ou un tableau vide s'il n'y en a pas encore. */
    fun readResponse(maxSize: Int): ByteArray

    /** Écrit sur le canal de données. */
    fun bulkOut(data: ByteArray)

    /** Lit le canal de données : nombre d'octets lus, 0 si rien dans le délai. */
    fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int

    fun pause(ms: Long) = Thread.sleep(ms)
}

class RndisException(message: String) : IOException(message)

object Rndis {
    const val MSG_PACKET = 0x00000001
    const val MSG_INITIALIZE = 0x00000002
    const val MSG_QUERY = 0x00000004
    const val MSG_SET = 0x00000005
    const val MSG_INDICATE_STATUS = 0x00000007
    const val MSG_KEEPALIVE = 0x00000008
    const val COMPLETE = 0x80000000.toInt()

    const val OID_GEN_CURRENT_PACKET_FILTER = 0x0001010E
    const val OID_802_3_PERMANENT_ADDRESS = 0x01010101

    const val FILTER_DIRECTED = 0x01
    const val FILTER_ALL_MULTICAST = 0x04
    const val FILTER_BROADCAST = 0x08

    const val STATUS_SUCCESS = 0

    const val PACKET_HEADER = 44
    const val MAX_TRANSFER = 16384

    private fun buffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    fun initialize(requestId: Int): ByteArray = buffer(24).apply {
        putInt(MSG_INITIALIZE)
        putInt(24)
        putInt(requestId)
        putInt(1) // version majeure
        putInt(0) // version mineure
        putInt(MAX_TRANSFER)
    }.array()

    fun query(requestId: Int, oid: Int): ByteArray = buffer(28).apply {
        putInt(MSG_QUERY)
        putInt(28)
        putInt(requestId)
        putInt(oid)
        putInt(0) // pas de données jointes
        putInt(20) // décalage compté depuis le champ « numéro de requête »
        putInt(0)
    }.array()

    fun set(requestId: Int, oid: Int, value: ByteArray): ByteArray = buffer(28 + value.size).apply {
        putInt(MSG_SET)
        putInt(28 + value.size)
        putInt(requestId)
        putInt(oid)
        putInt(value.size)
        putInt(20)
        putInt(0)
        put(value)
    }.array()

    fun keepalive(requestId: Int): ByteArray = buffer(12).apply {
        putInt(MSG_KEEPALIVE)
        putInt(12)
        putInt(requestId)
    }.array()

    /** Réponse à un « es-tu là ? » venu de l'appareil. */
    fun keepaliveComplete(requestId: Int): ByteArray = buffer(16).apply {
        putInt(MSG_KEEPALIVE or COMPLETE)
        putInt(16)
        putInt(requestId)
        putInt(STATUS_SUCCESS)
    }.array()

    fun u32(value: Int): ByteArray = buffer(4).putInt(value).array()

    /** Une trame Ethernet, emballée pour le canal de données. */
    fun wrap(frame: ByteArray): ByteArray = buffer(PACKET_HEADER + frame.size).apply {
        putInt(MSG_PACKET)
        putInt(PACKET_HEADER + frame.size)
        putInt(PACKET_HEADER - 8) // décalage des données, compté depuis ce champ
        putInt(frame.size)
        position(PACKET_HEADER)
        put(frame)
    }.array()

    /**
     * Trames Ethernet contenues dans une lecture du canal de données.
     * Une lecture peut en porter plusieurs, collées. Ce qui est malformé est ignoré.
     */
    fun unwrap(data: ByteArray, length: Int = data.size): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val b = ByteBuffer.wrap(data, 0, length).order(ByteOrder.LITTLE_ENDIAN)
        var at = 0
        while (at + PACKET_HEADER <= length) {
            val type = b.getInt(at)
            val messageLength = b.getInt(at + 4)
            if (messageLength < PACKET_HEADER || at + messageLength > length) break
            if (type == MSG_PACKET) {
                val dataOffset = b.getInt(at + 8)
                val dataLength = b.getInt(at + 12)
                val start = at + 8 + dataOffset
                if (dataOffset >= 0 && dataLength > 0 && start + dataLength <= at + messageLength) {
                    out.add(data.copyOfRange(start, start + dataLength))
                }
            }
            at += messageLength
        }
        return out
    }

    fun type(message: ByteArray): Int =
        if (message.size < 4) 0 else ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN).getInt(0)

    fun int(message: ByteArray, at: Int): Int =
        ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN).getInt(at)
}

/** La carte réseau du masque, une fois ouverte. */
class RndisSession(private val transport: RndisTransport) {
    private var nextRequest = 1
    private val readBuffer = ByteArray(Rndis.MAX_TRANSFER)

    /** Adresse matérielle donnée par l'appareil. */
    var mac: ByteArray = ByteArray(6)
        private set

    /** Taille maximale d'un transfert annoncée par l'appareil. */
    var maxTransfer = 0
        private set

    val macText: String
        get() = mac.joinToString(":") { "%02x".format(it) }

    /** Les trois échanges d'ouverture. Lève RndisException si l'appareil refuse ou se tait. */
    fun open() {
        val hello = command(Rndis.initialize(nextRequest), Rndis.MSG_INITIALIZE, 52)
        maxTransfer = Rndis.int(hello, 36)

        val address = command(Rndis.query(nextRequest, Rndis.OID_802_3_PERMANENT_ADDRESS), Rndis.MSG_QUERY, 24)
        val length = Rndis.int(address, 16)
        val offset = Rndis.int(address, 20)
        if (length != 6 || 8 + offset + 6 > address.size) {
            throw RndisException("adresse matérielle absente de la réponse")
        }
        mac = address.copyOfRange(8 + offset, 8 + offset + 6)

        val filter = Rndis.FILTER_DIRECTED or Rndis.FILTER_BROADCAST or Rndis.FILTER_ALL_MULTICAST
        command(
            Rndis.set(nextRequest, Rndis.OID_GEN_CURRENT_PACKET_FILTER, Rndis.u32(filter)),
            Rndis.MSG_SET,
            16,
        )
    }

    /** Envoie une commande et attend sa réponse (même numéro, statut « réussi »). */
    private fun command(message: ByteArray, type: Int, minSize: Int): ByteArray {
        val requestId = nextRequest++
        transport.sendCommand(message)
        repeat(RESPONSE_TRIES) {
            val response = transport.readResponse(1025)
            if (response.size >= 12) {
                val got = Rndis.type(response)
                if (got == (type or Rndis.COMPLETE) && Rndis.int(response, 8) == requestId) {
                    if (response.size < minSize) throw RndisException("réponse trop courte (${response.size} octets)")
                    val status = Rndis.int(response, 12)
                    if (status != Rndis.STATUS_SUCCESS) {
                        throw RndisException("l'appareil refuse la commande %d (statut 0x%08x)".format(type, status))
                    }
                    return response
                }
                if (got == Rndis.MSG_KEEPALIVE) {
                    transport.sendCommand(Rndis.keepaliveComplete(Rndis.int(response, 8)))
                }
                // Autre message (changement d'état du lien, par exemple) : on continue d'attendre.
            } else {
                transport.pause(RESPONSE_WAIT_MS)
            }
        }
        throw RndisException("pas de réponse à la commande $type")
    }

    fun send(frame: ByteArray) = transport.bulkOut(Rndis.wrap(frame))

    /** Trames Ethernet reçues, liste vide si rien dans le délai. */
    fun receive(timeoutMs: Int): List<ByteArray> {
        val n = transport.bulkIn(readBuffer, timeoutMs)
        return if (n <= 0) emptyList() else Rndis.unwrap(readBuffer, n)
    }

    companion object {
        const val RESPONSE_TRIES = 50
        const val RESPONSE_WAIT_MS = 20L
    }
}

/** Le strict nécessaire d'ARP : demander « qui a cette adresse ? » et lire la réponse. */
object Arp {
    fun ip(text: String): ByteArray = text.split(".").map { it.toInt().toByte() }.toByteArray()

    fun request(ourMac: ByteArray, ourIp: ByteArray, targetIp: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(42)
        b.put(ByteArray(6) { 0xFF.toByte() }) // à tout le monde
        b.put(ourMac)
        b.putShort(0x0806.toShort()) // ARP
        b.putShort(1) // Ethernet
        b.putShort(0x0800.toShort()) // IPv4
        b.put(6)
        b.put(4)
        b.putShort(1) // question
        b.put(ourMac)
        b.put(ourIp)
        b.put(ByteArray(6))
        b.put(targetIp)
        return b.array()
    }

    /** Adresse matérielle de `fromIp` si cette trame est sa réponse ARP, sinon null. */
    fun replyFrom(frame: ByteArray, fromIp: ByteArray): ByteArray? {
        if (frame.size < 42) return null
        val b = ByteBuffer.wrap(frame)
        if (b.getShort(12) != 0x0806.toShort() || b.getShort(20) != 2.toShort()) return null
        val senderIp = frame.copyOfRange(28, 32)
        if (!senderIp.contentEquals(fromIp)) return null
        return frame.copyOfRange(22, 28)
    }
}
