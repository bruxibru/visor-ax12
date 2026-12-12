package fr.visorax12.video

import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Le Kotlin doit donner les octets de référence, calculés à part. */
class HevcTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun sha(b: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    // Paramètres relevés sur le flux Visor des Goggles 3.
    private val sps1440 = hex("42010121600000030000030000030000030096a002d08010e7f96bbb726bb135010101040000030004000003007820")
    private val sps1080 = hex("42010121600000030000030000030000030096a003c08010e7f96bbb726bb13501010104000003000400000300f020")
    private val pps = hex("4401c07312240890")

    @Test
    fun spsAndPpsOfTheGogglesStream() {
        val s = Hevc.parseSps(sps1440)
        assertEquals(1440 to 1080, s.width to s.height)
        assertEquals(5, s.log2Ctb)
        assertEquals(3, s.log2MinCb)
        assertEquals(4, s.log2MaxTb)
        assertEquals(8, s.log2MaxPocLsb)
        assertEquals(2, s.numStRps)
        assertTrue(s.sao)
        assertFalse(s.pcm || s.longTermRefs || s.temporalMvp)
        val big = Hevc.parseSps(sps1080)
        assertEquals(1920 to 1080, big.width to big.height)
        val p = Hevc.parsePps(pps)
        assertEquals(26, p.initQp)
        assertTrue(p.loopFilterAcrossSlices)
        assertFalse(p.tiles || p.entropySync || p.dependentSlices || p.deblockingOverrideEnabled)
    }

    @Test
    fun sliceHeaderGivesPictureNumber() {
        val s = Hevc.parseSps(sps1440)
        val p = Hevc.parsePps(pps)
        // Première tranche d'une capture : image P numéro 83.
        val real = hex("0201d29d90dc5bd3def175f45d702272b20f2362b1b4a5ea95747edb438381fa")
        val info = Hevc.peekSlice(real, s, p)
        assertTrue(info.firstInPicture)
        assertEquals(1, info.sliceType)
        assertEquals(83, info.pocLsb)
    }

    @Test
    fun escapeRoundTrip() {
        val raw = byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 2, 0, 0, 3, 7, 0, 0)
        assertEquals(raw.toList(), Hevc.unescape(Hevc.escape(raw)).toList())
    }

    @Test
    fun seiRefreshBit() {
        val idle = hex("4e01f42683001e530cff0005488362ffbc06ff0000ff0000ff55000e0000ff00e0ff53f8ff3d400e008080")
        val m = Hevc.seiMessages(idle)
        assertEquals(244, m[0].first)
        assertEquals(0, m[0].second[0].toInt() and 0x10)
    }

    @Test
    fun greyKeyframeMatchesPythonByteForByte() {
        val small = GreyKeyframe(sps1440, pps)
        assertEquals(435, small.before(83).size)
        assertEquals("24544744acd63c26a78393c094448ebd7d6b0363bb63c64b11f996d8eaf806b6", sha(small.before(83)))
        assertEquals("90e983f7b9ac21145b77ad15bded677bf3622df7282fd24b756d557e520160c9", sha(small.before(0)))
        assertEquals("6a5dacfa0b2da27f5a15bea8196567072888883791951aca8c2b720086ecdf7b", sha(small.before(200)))
        val big = GreyKeyframe(sps1080, pps)
        assertEquals(573, big.before(83).size)
        assertEquals("30ef37758602769ee3596d3253029efdf7f576f39e59f51a047724a9ae4d36c9", sha(big.before(83)))
        assertEquals("da95b6a0c217686fb1f997cd18296e253d3cb7d9932c406b67338ea06db5adeb", sha(big.before(0)))
        assertEquals("930a2e969015b4cfefadd847e6217401c01099e9f4bcbd6c97ebe4b950c3156e", sha(big.before(200)))
    }

    @Test
    fun greyKeyframeCarriesThePreviousPictureNumber() {
        val key = GreyKeyframe(sps1440, pps)
        val nal = key.before(83)
        assertEquals(Hevc.NAL_CRA, Hevc.nalType(nal))
        val info = Hevc.peekSlice(nal, key.sps, key.pps)
        assertEquals(Hevc.SLICE_I, info.sliceType)
        assertEquals(82, info.pocLsb)
        assertEquals(255, Hevc.peekSlice(key.before(0), key.sps, key.pps).pocLsb)
    }
}
