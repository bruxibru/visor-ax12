package fr.visorax12.net

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.ArrayDeque
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Faux masque : répond au protocole RNDIS comme un appareil réel, et à l'ARP. */
private class FakeGoggles(
    private val refuseFilter: Boolean = false,
    private val silent: Boolean = false,
    private val chatty: Boolean = false,
) : RndisTransport {
    val mac = byteArrayOf(0x02, 0x11, 0x22, 0x33, 0x44, 0x55)
    val ip = Arp.ip("192.168.60.2")
    val commands = ArrayList<Int>()
    var filter = 0
    var answeredKeepalive = false
    private val responses = ArrayDeque<ByteArray>()
    private val incoming = ArrayDeque<ByteArray>()

    private fun le(size: Int) = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    override fun sendCommand(message: ByteArray) {
        val type = Rndis.type(message)
        val id = Rndis.int(message, 8)
        commands += type
        if (silent) return
        when (type) {
            Rndis.MSG_INITIALIZE -> {
                if (chatty) {
                    // Un vrai appareil glisse parfois d'autres messages avant sa réponse.
                    responses += le(20).apply { putInt(Rndis.MSG_INDICATE_STATUS); putInt(20); putInt(0x4001000B); putInt(0); putInt(0) }.array()
                    responses += le(12).apply { putInt(Rndis.MSG_KEEPALIVE); putInt(12); putInt(77) }.array()
                }
                responses += le(52).apply {
                    putInt(Rndis.MSG_INITIALIZE or Rndis.COMPLETE); putInt(52); putInt(id); putInt(0)
                    putInt(1); putInt(0); putInt(1); putInt(0); putInt(1); putInt(15000); putInt(0); putInt(0); putInt(0)
                }.array()
            }
            Rndis.MSG_QUERY -> responses += le(30).apply {
                putInt(Rndis.MSG_QUERY or Rndis.COMPLETE); putInt(30); putInt(id); putInt(0); putInt(6); putInt(16); put(mac)
            }.array()
            Rndis.MSG_SET -> {
                filter = Rndis.int(message, 28)
                responses += le(16).apply {
                    putInt(Rndis.MSG_SET or Rndis.COMPLETE); putInt(16); putInt(id); putInt(if (refuseFilter) 0xC0000001.toInt() else 0)
                }.array()
            }
            Rndis.MSG_KEEPALIVE or Rndis.COMPLETE -> answeredKeepalive = id == 77
        }
    }

    override fun readResponse(maxSize: Int): ByteArray = responses.poll() ?: ByteArray(0)

    override fun bulkOut(data: ByteArray) {
        for (frame in Rndis.unwrap(data)) {
            // Question ARP pour notre adresse : on répond.
            val b = ByteBuffer.wrap(frame)
            if (frame.size >= 42 && b.getShort(12) == 0x0806.toShort() && b.getShort(20) == 1.toShort() &&
                frame.copyOfRange(38, 42).contentEquals(ip)
            ) {
                val reply = ByteBuffer.allocate(42)
                reply.put(frame, 6, 6); reply.put(mac); reply.putShort(0x0806.toShort())
                reply.putShort(1); reply.putShort(0x0800.toShort()); reply.put(6); reply.put(4); reply.putShort(2)
                reply.put(mac); reply.put(ip); reply.put(frame, 22, 6); reply.put(frame, 28, 4)
                incoming += Rndis.wrap(reply.array())
            }
        }
    }

    override fun bulkIn(buffer: ByteArray, timeoutMs: Int): Int {
        val data = incoming.poll() ?: return 0
        data.copyInto(buffer)
        return data.size
    }

    override fun pause(ms: Long) {}
}

class RndisTest {
    @Test
    fun openingSaysHelloAsksTheAddressAndTurnsPacketsOn() {
        val goggles = FakeGoggles()
        val session = RndisSession(goggles)
        session.open()
        assertEquals(listOf(Rndis.MSG_INITIALIZE, Rndis.MSG_QUERY, Rndis.MSG_SET), goggles.commands)
        assertEquals("02:11:22:33:44:55", session.macText)
        assertEquals(15000, session.maxTransfer)
        assertEquals(Rndis.FILTER_DIRECTED or Rndis.FILTER_BROADCAST or Rndis.FILTER_ALL_MULTICAST, goggles.filter)
    }

    @Test
    fun otherMessagesBeforeTheAnswerAreSkippedAndKeepaliveIsAnswered() {
        val goggles = FakeGoggles(chatty = true)
        RndisSession(goggles).open()
        assertTrue(goggles.answeredKeepalive)
    }

    @Test
    fun aRefusalIsAnError() {
        try {
            RndisSession(FakeGoggles(refuseFilter = true)).open()
            fail("le refus aurait dû lever une erreur")
        } catch (e: RndisException) {
            assertTrue(e.message!!.contains("refuse"))
        }
    }

    @Test
    fun aSilentDeviceIsAnErrorNotAHang() {
        try {
            RndisSession(FakeGoggles(silent = true)).open()
            fail("le silence aurait dû lever une erreur")
        } catch (e: RndisException) {
            assertTrue(e.message!!.contains("pas de réponse"))
        }
    }

    @Test
    fun framesSurviveWrappingAndSeveralFitInOneRead() {
        val a = ByteArray(60) { it.toByte() }
        val b = ByteArray(1514) { (it * 7).toByte() }
        val both = Rndis.wrap(a) + Rndis.wrap(b)
        val got = Rndis.unwrap(both)
        assertEquals(2, got.size)
        assertArrayEquals(a, got[0])
        assertArrayEquals(b, got[1])
        // Une lecture tronquée ne donne que ce qui est entier.
        assertEquals(1, Rndis.unwrap(both, both.size - 10).size)
        assertEquals(0, Rndis.unwrap(ByteArray(10)).size)
    }

    @Test
    fun arpFindsTheGoggles() {
        val goggles = FakeGoggles()
        val session = RndisSession(goggles)
        session.open()
        val us = Arp.ip("192.168.60.1")
        session.send(Arp.request(session.mac, us, goggles.ip))
        val frames = session.receive(100)
        assertEquals(1, frames.size)
        assertArrayEquals(goggles.mac, Arp.replyFrom(frames[0], goggles.ip))
        assertNull(Arp.replyFrom(frames[0], Arp.ip("192.168.60.9")))
        assertNotNull(Arp.request(session.mac, us, goggles.ip))
        assertEquals(0, session.receive(100).size)
    }
}
