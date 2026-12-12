package fr.visorax12.net

import java.nio.ByteBuffer

/*
 * Un TCP minimal, pour un seul usage : se connecter au port 9100 du masque et
 * recevoir son flux. Une seule connexion, on n'envoie jamais de données.
 *
 * Ce qui le rend simple :
 * - le lien est un câble USB : pas de perte, pas de désordre en temps normal ;
 * - si un paquet manque quand même, on ne confirme que ce qui est arrivé dans
 *   l'ordre, et c'est l'émetteur qui renvoie (c'est le TCP standard) ;
 * - n'ayant rien à émettre, on n'a aucune retransmission de données à gérer.
 *
 * Tout passe par des trames Ethernet données et rendues : ni fil d'exécution,
 * ni USB ici. Testable sur le Mac contre un faux serveur.
 */
class TcpClient(
    private val ourMac: ByteArray,
    private val ourIp: ByteArray,
    private val peerIp: ByteArray,
    private val peerPort: Int,
    private val ourPort: Int,
    private val initialSequence: Int,
    private val send: (ByteArray) -> Unit,
    private val onData: (ByteArray, Int, Int) -> Unit,
) {
    enum class State { IDLE, FINDING_PEER, CONNECTING, CONNECTED, CLOSED }

    var state = State.IDLE
        private set

    /** Pourquoi la connexion s'est fermée, en clair. */
    var closeReason = ""
        private set

    var bytesReceived = 0L
        private set
    var segmentsOutOfOrder = 0L
        private set

    private var peerMac: ByteArray? = null
    private var sendNext = 0
    private var receiveNext = 0
    private var windowShift = 0
    private var unacked = 0
    private var lastSendMs = 0L
    private var unackedSinceMs = 0L
    private var tries = 0
    private var ipId = 1

    fun start(nowMs: Long) {
        state = State.FINDING_PEER
        tries = 0
        askForPeer(nowMs)
    }

    private fun askForPeer(nowMs: Long) {
        tries++
        lastSendMs = nowMs
        send(Arp.request(ourMac, ourIp, peerIp))
    }

    private fun sendSyn(nowMs: Long) {
        tries++
        lastSendMs = nowMs
        // Options : taille de segment 1460, puis fenêtre multipliée par 2^7.
        val options = byteArrayOf(2, 4, (MSS shr 8).toByte(), MSS.toByte(), 1, 3, 3, WINDOW_SHIFT.toByte())
        sendSegment(initialSequence, 0, FLAG_SYN, 0xFFFF, options)
    }

    /** À appeler régulièrement (toutes les 10 à 50 ms) : relances et confirmations en attente. */
    fun tick(nowMs: Long) {
        when (state) {
            State.FINDING_PEER -> if (nowMs - lastSendMs >= RETRY_MS) {
                if (tries >= MAX_TRIES) close("le masque ne répond pas sur le réseau") else askForPeer(nowMs)
            }
            State.CONNECTING -> if (nowMs - lastSendMs >= RETRY_MS) {
                if (tries >= MAX_TRIES) close("le port $peerPort ne répond pas") else sendSyn(nowMs)
            }
            State.CONNECTED -> if (unacked > 0 && nowMs - unackedSinceMs >= ACK_DELAY_MS) sendAck(nowMs)
            else -> {}
        }
    }

    /** Une trame Ethernet reçue du masque. */
    fun onFrame(frame: ByteArray, nowMs: Long) {
        if (frame.size < 14) return
        val type = ((frame[12].toInt() and 0xFF) shl 8) or (frame[13].toInt() and 0xFF)
        if (type == 0x0806) onArp(frame, nowMs) else if (type == 0x0800) onIp(frame, nowMs)
    }

    private fun onArp(frame: ByteArray, nowMs: Long) {
        if (frame.size < 42) return
        val op = ((frame[20].toInt() and 0xFF) shl 8) or (frame[21].toInt() and 0xFF)
        if (op == 1 && frame.copyOfRange(38, 42).contentEquals(ourIp)) {
            // Le masque demande qui nous sommes : on répond.
            val b = ByteBuffer.allocate(42)
            b.put(frame, 6, 6).put(ourMac).putShort(0x0806.toShort())
            b.putShort(1).putShort(0x0800.toShort()).put(6).put(4).putShort(2)
            b.put(ourMac).put(ourIp).put(frame, 22, 6).put(frame, 28, 4)
            send(b.array())
            return
        }
        val mac = Arp.replyFrom(frame, peerIp) ?: return
        peerMac = mac
        if (state == State.FINDING_PEER) {
            state = State.CONNECTING
            tries = 0
            sendSyn(nowMs)
        }
    }

    private fun onIp(frame: ByteArray, nowMs: Long) {
        if (frame.size < 14 + 20) return
        val ip = 14
        val headerLength = (frame[ip].toInt() and 0x0F) * 4
        if ((frame[ip].toInt() and 0xF0) != 0x40 || headerLength < 20) return
        if (frame[ip + 9].toInt() != 6) return // pas du TCP
        for (i in 0 until 4) {
            if (frame[ip + 12 + i] != peerIp[i] || frame[ip + 16 + i] != ourIp[i]) return
        }
        val totalLength = u16(frame, ip + 2)
        val tcp = ip + headerLength
        if (totalLength < headerLength + 20 || ip + totalLength > frame.size) return
        if (u16(frame, tcp) != peerPort || u16(frame, tcp + 2) != ourPort) return
        val sequence = i32(frame, tcp + 4)
        val ack = i32(frame, tcp + 8)
        val dataOffset = ((frame[tcp + 12].toInt() and 0xF0) shr 4) * 4
        val flags = frame[tcp + 13].toInt() and 0x3F
        val payload = tcp + dataOffset
        val length = ip + totalLength - payload
        if (dataOffset < 20 || length < 0) return

        if (state == State.CONNECTING) {
            if (flags and FLAG_RST != 0) {
                close("le masque refuse la connexion au port $peerPort (plugin Visor arrêté ?)")
                return
            }
            if (flags and (FLAG_SYN or FLAG_ACK) == (FLAG_SYN or FLAG_ACK) && ack == initialSequence + 1) {
                receiveNext = sequence + 1
                sendNext = initialSequence + 1
                windowShift = if (hasWindowScale(frame, tcp + 20, payload)) WINDOW_SHIFT else 0
                state = State.CONNECTED
                sendAck(nowMs)
            }
            return
        }
        if (state != State.CONNECTED) return
        if (flags and FLAG_RST != 0) {
            close("le masque a coupé la connexion")
            return
        }
        if (flags and FLAG_SYN != 0) {
            // Notre confirmation s'est perdue : on la renvoie.
            sendAck(nowMs)
            return
        }
        var urgent = false
        if (length > 0) {
            val gap = sequence - receiveNext
            if (gap == 0) {
                deliver(frame, payload, length, nowMs)
            } else if (gap < 0 && gap + length > 0) {
                // Recouvre du déjà reçu : on ne garde que la suite.
                deliver(frame, payload - gap, length + gap, nowMs)
            } else {
                // En avance (un paquet manque) ou entièrement déjà reçu : on redit où on en est.
                if (gap > 0) segmentsOutOfOrder++
                urgent = true
            }
            if (length < MSS || flags and FLAG_PSH != 0) urgent = true
        }
        if (flags and FLAG_FIN != 0 && sequence + length == receiveNext) {
            receiveNext++
            sendAck(nowMs)
            close("le masque a fermé la connexion")
            return
        }
        if (urgent || unacked >= 2) sendAck(nowMs)
    }

    private fun deliver(frame: ByteArray, offset: Int, length: Int, nowMs: Long) {
        receiveNext += length
        bytesReceived += length
        // Le délai de confirmation court depuis la première donnée non confirmée.
        if (unacked == 0) unackedSinceMs = nowMs
        unacked++
        onData(frame, offset, length)
    }

    private fun hasWindowScale(frame: ByteArray, from: Int, to: Int): Boolean {
        var at = from
        while (at < to) {
            when (val kind = frame[at].toInt() and 0xFF) {
                0 -> return false
                1 -> at++
                else -> {
                    if (at + 1 >= to) return false
                    val size = frame[at + 1].toInt() and 0xFF
                    if (size < 2) return false
                    if (kind == 3) return true
                    at += size
                }
            }
        }
        return false
    }

    private fun sendAck(nowMs: Long) {
        unacked = 0
        // On consomme tout de suite ce qui arrive : la fenêtre reste grande ouverte.
        sendSegment(sendNext, receiveNext, FLAG_ACK, 0xFFFF, EMPTY)
    }

    /** Ferme de notre côté. Un RST libère tout de suite la place chez le masque, qui ne sert qu'un client. */
    fun abort() {
        if (state == State.CONNECTED || state == State.CONNECTING) {
            sendSegment(if (state == State.CONNECTED) sendNext else initialSequence + 1, receiveNext, FLAG_RST or FLAG_ACK, 0, EMPTY)
        }
        close("fermée par l'appli")
    }

    private fun close(reason: String) {
        if (state == State.CLOSED) return
        state = State.CLOSED
        closeReason = reason
    }

    private fun sendSegment(sequence: Int, ack: Int, flags: Int, window: Int, options: ByteArray) {
        val mac = peerMac ?: return
        val tcpLength = 20 + options.size
        val frame = ByteArray(14 + 20 + tcpLength)
        mac.copyInto(frame, 0)
        ourMac.copyInto(frame, 6)
        frame[12] = 0x08
        frame[13] = 0x00
        val ip = 14
        frame[ip] = 0x45
        put16(frame, ip + 2, 20 + tcpLength)
        put16(frame, ip + 4, ipId++ and 0xFFFF)
        put16(frame, ip + 6, 0x4000) // ne pas fragmenter
        frame[ip + 8] = 64
        frame[ip + 9] = 6
        ourIp.copyInto(frame, ip + 12)
        peerIp.copyInto(frame, ip + 16)
        put16(frame, ip + 10, checksum(frame, ip, 20, 0))
        val tcp = ip + 20
        put16(frame, tcp, ourPort)
        put16(frame, tcp + 2, peerPort)
        put32(frame, tcp + 4, sequence)
        put32(frame, tcp + 8, ack)
        frame[tcp + 12] = ((tcpLength / 4) shl 4).toByte()
        frame[tcp + 13] = flags.toByte()
        put16(frame, tcp + 14, window)
        options.copyInto(frame, tcp + 20)
        var pseudo = 0
        for (i in 0 until 4 step 2) {
            pseudo += u16(ourIp, i) + u16(peerIp, i)
        }
        pseudo += 6 + tcpLength
        put16(frame, tcp + 16, checksum(frame, tcp, tcpLength, pseudo))
        send(frame)
    }

    companion object {
        const val FLAG_FIN = 0x01
        const val FLAG_SYN = 0x02
        const val FLAG_RST = 0x04
        const val FLAG_PSH = 0x08
        const val FLAG_ACK = 0x10

        const val MSS = 1460
        const val WINDOW_SHIFT = 7
        const val RETRY_MS = 1000L
        const val MAX_TRIES = 5
        const val ACK_DELAY_MS = 20L
        private val EMPTY = ByteArray(0)

        fun u16(b: ByteArray, at: Int): Int = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)

        fun i32(b: ByteArray, at: Int): Int = (u16(b, at) shl 16) or u16(b, at + 2)

        fun put16(b: ByteArray, at: Int, v: Int) {
            b[at] = (v shr 8).toByte()
            b[at + 1] = v.toByte()
        }

        fun put32(b: ByteArray, at: Int, v: Int) {
            put16(b, at, v ushr 16)
            put16(b, at + 2, v and 0xFFFF)
        }

        /** Somme de contrôle Internet (complément à un sur 16 bits). */
        fun checksum(b: ByteArray, from: Int, length: Int, initial: Int): Int {
            var sum = initial.toLong()
            var at = from
            val end = from + length
            while (at + 1 < end) {
                sum += u16(b, at)
                at += 2
            }
            if (at < end) sum += (b[at].toInt() and 0xFF) shl 8
            while (sum shr 16 != 0L) sum = (sum and 0xFFFF) + (sum shr 16)
            return sum.toInt().inv() and 0xFFFF
        }
    }
}
