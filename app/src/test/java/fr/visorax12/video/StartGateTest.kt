package fr.visorax12.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StartGateTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private val vps = hex("40010c01ffff21600000030000030000030000030096ac0c0000030004000003007940")
    private val sps1080 = hex("42010121600000030000030000030000030096a003c08010e7f96bbb726bb13501010104000003000400000300f020")
    private val sps1440 = hex("42010121600000030000030000030000030096a002d08010e7f96bbb726bb135010101040000030004000003007820")
    private val pps = hex("4401c07312240890")
    private val slice = hex("0201d29d90dc5bd3def175f45d702272b20f2362b1b4a5ea95747edb438381fa")

    private val pushed = ArrayList<Pair<Long, ByteArray>>()
    private val push: (Long, ByteArray) -> Unit = { index, data -> pushed += index to data }

    /** Image P ; `params` = elle porte VPS/SPS/PPS (début d'un balayage). */
    private fun picture(params: Boolean = false, refresh: Boolean? = null, sps: ByteArray = sps1080): AccessUnit {
        val au = AccessUnit()
        if (params) {
            au.vps = vps; au.sps = sps; au.pps = pps
            au.nals += vps; au.nals += sps; au.nals += pps
        }
        au.nals += slice
        au.firstVcl = slice
        au.vclCount = 1
        au.refresh = refresh
        return au
    }

    @Test
    fun nothingGoesToTheDecoderBeforeTheParametersAreKnown() {
        val gate = StartGate()
        gate.feed(picture(), 0, push)
        assertTrue(pushed.isEmpty())
        assertFalse(gate.started)
        assertTrue(gate.waiting.isNotEmpty())
    }

    @Test
    fun startsOnTheGreyKeyframeAndHidesUntilTheSweepIsDone() {
        val gate = StartGate()
        gate.feed(picture(params = true, refresh = true), 0, push) // première image de la connexion
        assertTrue(gate.started)
        assertEquals(2, pushed.size) // image clé grise, puis l'image réelle
        assertEquals(1920, gate.width)
        // La grise est une image clé, précédée des paramètres.
        val grey = pushed[0].second
        assertEquals(0x40, grey[4].toInt())
        assertEquals(-1L, gate.showFrom)
        gate.feed(picture(refresh = true), 16, push)
        gate.feed(picture(refresh = false), 33, push) // fin d'un balayage commencé avant nous : ne compte pas
        assertEquals(-1L, gate.showFrom)
        gate.feed(picture(params = true, refresh = true), 50, push) // un balayage commence
        gate.feed(picture(refresh = true), 66, push)
        assertEquals(-1L, gate.showFrom)
        gate.feed(picture(refresh = false), 83, push) // il est fini
        assertTrue(gate.clean)
        assertEquals(pushed.last().first, gate.showFrom)
        assertEquals(7, pushed.size)
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L, 5L, 6L), pushed.map { it.first })
    }

    @Test
    fun withoutTheDjiMarkTheSweepIsCountedBlind() {
        val gate = StartGate(maxWaitMs = 100_000)
        gate.feed(picture(params = true), 0, push)
        gate.feed(picture(params = true), 16, push) // début du balayage, numéro 2
        repeat(StartGate.BLIND_SWEEP_FRAMES - 1) { gate.feed(picture(), 32, push) }
        assertFalse(gate.clean)
        gate.feed(picture(), 32, push)
        assertTrue(gate.clean)
        assertEquals(2L + StartGate.BLIND_SWEEP_FRAMES, gate.showFrom)
    }

    @Test
    fun noRefreshAsksForAReconnectionThenShowsAnyway() {
        val gate = StartGate(maxWaitMs = 3000)
        var now = 0L
        repeat(2) {
            gate.feed(picture(params = true, refresh = true), now, push)
            gate.feed(picture(refresh = true), now + 2999, push)
            assertNull(gate.reconnect)
            gate.feed(picture(refresh = true), now + 3000, push)
            assertNotNull(gate.reconnect)
            assertEquals(-1L, gate.showFrom)
            now += 4000
            gate.reset()
        }
        gate.feed(picture(params = true, refresh = true), now, push)
        gate.feed(picture(refresh = true), now + 3000, push)
        assertNull(gate.reconnect)
        assertTrue(gate.clean)
        assertTrue(gate.cleanReason.contains("3 essais"))
        assertEquals(pushed.last().first, gate.showFrom)
    }

    @Test
    fun aReconnectionHidesAgainAndKeepsNumbering() {
        val gate = StartGate()
        gate.feed(picture(params = true, refresh = true), 0, push)
        gate.feed(picture(params = true, refresh = true), 16, push)
        gate.feed(picture(refresh = false), 33, push)
        assertTrue(gate.clean)
        gate.reset()
        assertEquals(-1L, gate.showFrom)
        gate.feed(picture(), 1000, push) // les paramètres sont connus : départ immédiat
        assertTrue(gate.started)
        assertEquals(listOf(0L, 1L, 2L, 3L, 4L, 5L), pushed.map { it.first }) // grise + réelle à chaque départ
    }

    @Test
    fun aFormatChangeIsReportedAndNothingMoreIsPushed() {
        val gate = StartGate()
        gate.feed(picture(params = true, refresh = true), 0, push)
        val before = pushed.size
        gate.feed(picture(params = true, refresh = true, sps = sps1440), 16, push)
        assertTrue(gate.formatChanged)
        gate.feed(picture(), 33, push)
        assertEquals(before, pushed.size)

        // Même chose si la taille change entre deux connexions : le décodeur est ouvert pour l'ancienne.
        val other = StartGate()
        other.feed(picture(params = true, refresh = true), 0, push)
        other.reset()
        other.feed(picture(params = true, refresh = true, sps = sps1440), 1000, push)
        assertTrue(other.formatChanged)
    }

    @Test
    fun aRealKeyframeIsShownAtOnce() {
        val gate = StartGate()
        val au = picture(params = true)
        val idr = byteArrayOf(0x26, 0x01, 0x80.toByte()) + ByteArray(20) { 0x33 }
        au.nals[au.nals.size - 1] = idr
        au.firstVcl = idr
        au.irap = true
        gate.feed(au, 0, push)
        assertEquals(1, pushed.size)
        assertTrue(gate.clean)
        assertEquals(0L, gate.showFrom)
    }
}
