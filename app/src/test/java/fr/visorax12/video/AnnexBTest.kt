package fr.visorax12.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnexBTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private val sc = byteArrayOf(0, 0, 0, 1)
    private val vps = hex("40010c01ffff21600000030000030000030000030096ac0c0000030004000003007940")
    private val sps = hex("42010121600000030000030000030000030096a003c08010e7f96bbb726bb13501010104000003000400000300f020")
    private val pps = hex("4401c07312240890")
    private val aud = hex("460130")
    private val seiEnd = hex("5001f019530c2800f02d7500764ebaff3a007171b9300100c00071c68080")
    private fun slice(first: Boolean) = byteArrayOf(0x02, 0x01, if (first) 0xD2.toByte() else 0x52) + ByteArray(40) { 0x5A }

    private fun stream(): ByteArray {
        var out = ByteArray(0)
        for (nal in listOf(aud, vps, sps, pps, slice(true), slice(false), seiEnd, aud, slice(true), seiEnd)) {
            out += sc + nal
        }
        return out
    }

    @Test
    fun splitterIsIndependentOfChunking() {
        val data = stream()
        val whole = AnnexBSplitter().feed(data + sc).map { it.toList() }
        assertEquals(10, whole.size)
        for (chunk in intArrayOf(1, 2, 3, 5, 7, 64)) {
            val splitter = AnnexBSplitter()
            val got = ArrayList<List<Byte>>()
            val all = data + sc
            var at = 0
            while (at < all.size) {
                val n = minOf(chunk, all.size - at)
                got += splitter.feed(all, at, n).map { it.toList() }
                at += n
            }
            assertEquals("morceaux de $chunk", whole, got)
        }
    }

    @Test
    fun pictureIsSentBeforeTheNextOneArrives() {
        val splitter = AnnexBSplitter()
        val assembler = AccessUnitAssembler()
        val pictures = ArrayList<AccessUnit>()
        for (nal in splitter.feed(stream())) assembler.push(nal)?.let { pictures += it }
        // La 1re image est close par son SEI de fin ; la 2e aussi, dès que le SEI commence.
        assertEquals(1, pictures.size)
        val first = pictures[0]
        assertEquals(2, first.vclCount)
        assertNotNull(first.sps)
        assertTrue(first.startsPicture)
        val second = assembler.closeIfNextIsNotSlice(splitter.pendingByte)
        assertNotNull(second)
        assertEquals(1, second!!.vclCount)
        assertNull(second.sps)
    }
}
