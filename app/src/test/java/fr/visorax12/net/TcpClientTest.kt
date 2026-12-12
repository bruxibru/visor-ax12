package fr.visorax12.net

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Faux masque au niveau des trames : répond à l'ARP, accepte la connexion, envoie des données. */
private class FakeServer(val refuse: Boolean = false, val windowScale: Boolean = true) {
    val mac = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
    val ip = Arp.ip("192.168.60.2")
    val port = 9100
    val isn = 0x7FFFFFF0 // près du débordement, pour éprouver l'arithmétique des numéros
    var clientMac = ByteArray(6)
    var clientIp = ByteArray(4)
    var clientPort = 0
    var clientSeq = 0
    var lastAck = 0
    var lastWindow = 0
    var acks = 0
    var gotRst = false
    var badChecksums = 0
    var sent = 0 // octets de données déjà émis
    val toClient = ArrayList<ByteArray>()

    fun onFrame(frame: ByteArray) {
        val type = TcpClient.u16(frame, 12)
        if (type == 0x0806) {
            if (TcpClient.u16(frame, 20) == 1 && frame.copyOfRange(38, 42).contentEquals(ip)) {
                clientMac = frame.copyOfRange(22, 28)
                clientIp = frame.copyOfRange(28, 32)
                val b = java.nio.ByteBuffer.allocate(42)
                b.put(clientMac).put(mac).putShort(0x0806.toShort()).putShort(1).putShort(0x0800.toShort())
                b.put(6).put(4).putShort(2).put(mac).put(ip).put(clientMac).put(clientIp)
                toClient += b.array()
            }
            return
        }
        val ipAt = 14
        val tcp = ipAt + 20
        val tcpLength = TcpClient.u16(frame, ipAt + 2) - 20
        if (TcpClient.checksum(frame, ipAt, 20, 0) != 0) badChecksums++
        val pseudo = TcpClient.u16(frame, ipAt + 12) + TcpClient.u16(frame, ipAt + 14) +
            TcpClient.u16(frame, ipAt + 16) + TcpClient.u16(frame, ipAt + 18) + 6 + tcpLength
        if (TcpClient.checksum(frame, tcp, tcpLength, pseudo) != 0) badChecksums++
        val flags = frame[tcp + 13].toInt()
        clientPort = TcpClient.u16(frame, tcp)
        if (flags and TcpClient.FLAG_SYN != 0) {
            clientSeq = TcpClient.i32(frame, tcp + 4) + 1
            if (refuse) {
                toClient += segment(0, clientSeq, TcpClient.FLAG_RST or TcpClient.FLAG_ACK, ByteArray(0))
            } else {
                val options = if (windowScale) byteArrayOf(2, 4, 5, 0xB4.toByte(), 1, 3, 3, 7) else byteArrayOf(2, 4, 5, 0xB4.toByte())
                toClient += segment(isn, clientSeq, TcpClient.FLAG_SYN or TcpClient.FLAG_ACK, ByteArray(0), options)
            }
            return
        }
        if (flags and TcpClient.FLAG_RST != 0) {
            gotRst = true
            return
        }
        if (flags and TcpClient.FLAG_ACK != 0) {
            acks++
            lastAck = TcpClient.i32(frame, tcp + 8)
            lastWindow = TcpClient.u16(frame, tcp + 14)
        }
    }

    /** Segment de données placé à `offset` octets du début du flux. */
    fun data(offset: Int, payload: ByteArray, flags: Int = TcpClient.FLAG_ACK) =
        segment(isn + 1 + offset, clientSeq, flags, payload)

    fun segment(seq: Int, ack: Int, flags: Int, payload: ByteArray, options: ByteArray = ByteArray(0)): ByteArray {
        val tcpLength = 20 + options.size + payload.size
        val f = ByteArray(14 + 20 + tcpLength)
        clientMac.copyInto(f, 0); mac.copyInto(f, 6); f[12] = 0x08
        f[14] = 0x45; TcpClient.put16(f, 16, 20 + tcpLength); f[22] = 64; f[23] = 6
        ip.copyInto(f, 26); clientIp.copyInto(f, 30)
        val tcp = 34
        TcpClient.put16(f, tcp, port); TcpClient.put16(f, tcp + 2, clientPort)
        TcpClient.put32(f, tcp + 4, seq); TcpClient.put32(f, tcp + 8, ack)
        f[tcp + 12] = (((20 + options.size) / 4) shl 4).toByte(); f[tcp + 13] = flags.toByte()
        TcpClient.put16(f, tcp + 14, 65535)
        options.copyInto(f, tcp + 20); payload.copyInto(f, tcp + 20 + options.size)
        return f
    }
}

class TcpClientTest {
    private val ourMac = byteArrayOf(0x1A, 0x00, 0x00, 0x00, 0x00, 0x01)
    private val ourIp = Arp.ip("192.168.60.1")
    private val got = ByteArrayOutputStream()

    private fun connect(server: FakeServer): TcpClient {
        val client = TcpClient(
            ourMac, ourIp, server.ip, server.port, 40123, 0xFFFFFFF0.toInt(),
            send = { server.onFrame(it) },
            onData = { b, off, len -> got.write(b, off, len) },
        )
        client.start(0)
        pump(client, server)
        return client
    }

    /** Fait circuler les trames jusqu'à ce que plus personne n'ait rien à dire. */
    private fun pump(client: TcpClient, server: FakeServer, now: Long = 0) {
        while (server.toClient.isNotEmpty()) {
            val frames = ArrayList(server.toClient)
            server.toClient.clear()
            for (f in frames) client.onFrame(f, now)
        }
    }

    private fun bytes(n: Int, seed: Int) = ByteArray(n) { (it * 31 + seed).toByte() }

    @Test
    fun connectsAfterFindingTheGogglesAndItsChecksumsAreRight() {
        val server = FakeServer()
        val client = connect(server)
        assertEquals(TcpClient.State.CONNECTED, client.state)
        assertEquals(0, server.badChecksums)
        assertEquals(server.isn + 1, server.lastAck)
        assertEquals(40123, server.clientPort)
    }

    @Test
    fun dataArrivesInOrderAndIsAcknowledged() {
        val server = FakeServer()
        val client = connect(server)
        val a = bytes(1460, 1)
        val b = bytes(1460, 2)
        val c = bytes(300, 3)
        server.toClient += server.data(0, a)
        server.toClient += server.data(1460, b)
        server.toClient += server.data(2920, c, TcpClient.FLAG_ACK or TcpClient.FLAG_PSH)
        pump(client, server)
        assertArrayEquals(a + b + c, got.toByteArray())
        assertEquals(3220L, client.bytesReceived)
        assertEquals(server.isn + 1 + 3220, server.lastAck)
        assertEquals(0xFFFF, server.lastWindow)
        assertEquals(0, server.badChecksums)
    }

    @Test
    fun aLoneFullSegmentIsAcknowledgedByTheTimer() {
        val server = FakeServer()
        val client = connect(server)
        val before = server.acks
        server.toClient += server.data(0, bytes(1460, 1))
        pump(client, server, now = 100)
        assertEquals(before, server.acks)
        client.tick(110)
        assertEquals(before, server.acks)
        client.tick(125)
        assertEquals(before + 1, server.acks)
        assertEquals(server.isn + 1 + 1460, server.lastAck)
    }

    @Test
    fun aMissingSegmentIsAskedAgainAndNothingIsDeliveredTwice() {
        val server = FakeServer()
        val client = connect(server)
        val a = bytes(1460, 1)
        val b = bytes(1460, 2)
        val c = bytes(1460, 3)
        server.toClient += server.data(0, a)
        server.toClient += server.data(2920, c) // b manque
        pump(client, server)
        assertArrayEquals(a, got.toByteArray())
        assertEquals(server.isn + 1 + 1460, server.lastAck)
        assertEquals(1L, client.segmentsOutOfOrder)
        // L'émetteur renvoie b puis c, et aussi a par excès de zèle.
        server.toClient += server.data(0, a)
        server.toClient += server.data(1460, b)
        server.toClient += server.data(2920, c)
        pump(client, server)
        assertArrayEquals(a + b + c, got.toByteArray())
        assertEquals(server.isn + 1 + 4380, server.lastAck)
    }

    @Test
    fun anOverlappingSegmentGivesOnlyItsNewPart() {
        val server = FakeServer()
        val client = connect(server)
        val all = bytes(2000, 9)
        server.toClient += server.data(0, all.copyOfRange(0, 1000))
        server.toClient += server.data(500, all.copyOfRange(500, 2000))
        pump(client, server)
        assertArrayEquals(all, got.toByteArray())
    }

    @Test
    fun sequenceNumbersWrapAround() {
        val server = FakeServer()
        val client = connect(server)
        val expected = ByteArrayOutputStream()
        var offset = 0
        repeat(40) { // 58 ko : le numéro de séquence du serveur déborde en route
            val part = bytes(1460, it)
            expected.write(part)
            server.toClient += server.data(offset, part)
            offset += part.size
        }
        pump(client, server)
        assertArrayEquals(expected.toByteArray(), got.toByteArray())
        assertEquals(server.isn + 1 + offset, server.lastAck)
    }

    @Test
    fun aClosedPortSaysSoPlainly() {
        val client = connect(FakeServer(refuse = true))
        assertEquals(TcpClient.State.CLOSED, client.state)
        assertTrue(client.closeReason.contains("refuse"))
    }

    @Test
    fun aSilentNetworkGivesUpAfterItsTries() {
        val client = TcpClient(ourMac, ourIp, Arp.ip("192.168.60.2"), 9100, 40123, 1, send = {}, onData = { _, _, _ -> })
        client.start(0)
        var now = 0L
        repeat(10) {
            now += 1000
            client.tick(now)
        }
        assertEquals(TcpClient.State.CLOSED, client.state)
        assertTrue(client.closeReason.contains("ne répond pas"))
    }

    @Test
    fun theServerClosingEndsTheConnectionAndOurStopSendsAReset() {
        val server = FakeServer()
        val client = connect(server)
        server.toClient += server.data(0, bytes(100, 1), TcpClient.FLAG_ACK or TcpClient.FLAG_FIN)
        pump(client, server)
        assertEquals(TcpClient.State.CLOSED, client.state)
        assertEquals(server.isn + 1 + 101, server.lastAck)

        val other = FakeServer()
        val second = connect(other)
        second.abort()
        assertTrue(other.gotRst)
        assertEquals(TcpClient.State.CLOSED, second.state)
    }

    @Test
    fun theGogglesAskingWhoWeAreGetAnAnswer() {
        val server = FakeServer()
        val sent = ArrayList<ByteArray>()
        val client = TcpClient(ourMac, ourIp, server.ip, 9100, 40123, 1, send = { sent += it }, onData = { _, _, _ -> })
        val ask = Arp.request(server.mac, server.ip, ourIp)
        client.onFrame(ask, 0)
        assertEquals(1, sent.size)
        assertArrayEquals(ourMac, Arp.replyFrom(sent[0], ourIp))
    }
}
