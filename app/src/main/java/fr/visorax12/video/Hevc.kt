package fr.visorax12.video

/*
 * H.265 : lecture des en-têtes et fabrication d'une image clé grise.
 *
 * Le flux « Native Video Output » de Visor ne contient aucune image clé : que
 * des images P, rafraîchies par bandes de temps en temps. Un décodeur matériel
 * n'en sort rien tant qu'il n'a pas vu d'image clé.
 *
 * On lui en fabrique une : une image CRA grise uniforme, codée avec les
 * paramètres (SPS/PPS) du flux lui-même et le numéro d'image qui précède la
 * première image reçue. Le décodeur démarre dessus, puis suit le flux réel.
 *
 * Écrit d'après la norme ITU-T H.265 (syntaxe 7.3, CABAC 9.3). Kotlin pur,
 * aucune dépendance Android : testable sur le Mac.
 */

class HevcUnsupported(message: String) : IllegalArgumentException(message)

object Hevc {
    val START_CODE = byteArrayOf(0, 0, 0, 1)

    const val NAL_CRA = 21
    const val NAL_VPS = 32
    const val NAL_SPS = 33
    const val NAL_PPS = 34
    const val NAL_AUD = 35
    const val NAL_END_OF_SEQ = 36
    const val NAL_END_OF_BITSTREAM = 37
    const val NAL_FILLER = 38
    const val NAL_SEI_PREFIX = 39
    const val NAL_SEI_SUFFIX = 40

    const val SLICE_I = 2

    fun nalType(nal: ByteArray): Int =
        if (nal.isEmpty()) -1 else (nal[0].toInt() shr 1) and 0x3F

    fun isVcl(type: Int): Boolean = type in 0..31

    fun isIrap(type: Int): Boolean = type in 16..23

    /** Retire les octets 0x03 d'anti-émulation (00 00 03 → 00 00). */
    fun unescape(payload: ByteArray, from: Int = 0, to: Int = payload.size): ByteArray {
        val out = ByteArray(to - from)
        var n = 0
        var zeros = 0
        for (i in from until to) {
            val b = payload[i].toInt() and 0xFF
            if (zeros >= 2 && b == 3) {
                zeros = 0
                continue
            }
            out[n++] = b.toByte()
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.copyOf(n)
    }

    /** Ajoute les octets 0x03 d'anti-émulation. */
    fun escape(payload: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream(payload.size + payload.size / 64 + 8)
        var zeros = 0
        for (raw in payload) {
            val b = raw.toInt() and 0xFF
            if (zeros >= 2 && b <= 3) {
                out.write(3)
                zeros = 0
            }
            out.write(b)
            zeros = if (b == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    fun parseSps(nal: ByteArray): Sps {
        require(nalType(nal) == NAL_SPS) { "ce NAL n'est pas un SPS" }
        val r = BitReader(unescape(nal, 2))
        r.skip(4)
        val maxSubLayersMinus1 = r.u(3)
        r.skip(1)
        skipProfileTierLevel(r, maxSubLayersMinus1)
        val spsId = r.ue()
        val chroma = r.ue()
        var separate = false
        if (chroma == 3) separate = r.u(1) == 1
        val width = r.ue()
        val height = r.ue()
        if (r.u(1) == 1) repeat(4) { r.ue() }
        r.ue()
        r.ue()
        val log2MaxPocLsb = r.ue() + 4
        val orderingPresent = r.u(1) == 1
        for (i in (if (orderingPresent) 0 else maxSubLayersMinus1)..maxSubLayersMinus1) {
            r.ue()
            r.ue()
            r.ue()
        }
        val log2MinCb = r.ue() + 3
        val log2Ctb = log2MinCb + r.ue()
        val log2MinTb = r.ue() + 2
        val log2MaxTb = log2MinTb + r.ue()
        r.ue()
        val maxThDepthIntra = r.ue()
        if (r.u(1) == 1) {
            if (r.u(1) == 1) skipScalingListData(r)
        }
        r.skip(1)
        val sao = r.u(1) == 1
        val pcm = r.u(1) == 1
        if (pcm) {
            r.skip(4)
            r.skip(4)
            r.ue()
            r.ue()
            r.skip(1)
        }
        val numStRps = r.ue()
        require(numStRps <= 64) { "SPS invalide" }
        val numDeltaPocs = IntArray(numStRps)
        for (i in 0 until numStRps) numDeltaPocs[i] = readStRps(r, i, numDeltaPocs)
        val longTermRefs = r.u(1) == 1
        var numLongTermSps = 0
        if (longTermRefs) {
            numLongTermSps = r.ue()
            repeat(numLongTermSps) {
                r.skip(log2MaxPocLsb)
                r.skip(1)
            }
        }
        val temporalMvp = r.u(1) == 1
        return Sps(
            spsId, chroma, separate, width, height, log2MaxPocLsb, log2MinCb, log2Ctb,
            log2MinTb, log2MaxTb, maxThDepthIntra, sao, pcm, numStRps, longTermRefs,
            numLongTermSps, temporalMvp,
        )
    }

    fun parsePps(nal: ByteArray): Pps {
        require(nalType(nal) == NAL_PPS) { "ce NAL n'est pas un PPS" }
        val r = BitReader(unescape(nal, 2))
        val ppsId = r.ue()
        val spsId = r.ue()
        val dependentSlices = r.u(1) == 1
        val outputFlagPresent = r.u(1) == 1
        val extraSliceHeaderBits = r.u(3)
        r.skip(1)
        r.skip(1)
        r.ue()
        r.ue()
        val initQp = 26 + r.se()
        r.skip(1)
        r.skip(1)
        if (r.u(1) == 1) r.ue()
        r.se()
        r.se()
        val sliceChromaQpOffsetsPresent = r.u(1) == 1
        r.skip(1)
        r.skip(1)
        val transquantBypass = r.u(1) == 1
        val tiles = r.u(1) == 1
        val entropySync = r.u(1) == 1
        if (tiles) {
            val columns = r.ue()
            val rows = r.ue()
            if (r.u(1) == 0) repeat(columns + rows) { r.ue() }
            r.skip(1)
        }
        val loopFilterAcrossSlices = r.u(1) == 1
        var deblockingOverrideEnabled = false
        var deblockingDisabled = false
        if (r.u(1) == 1) {
            deblockingOverrideEnabled = r.u(1) == 1
            deblockingDisabled = r.u(1) == 1
            if (!deblockingDisabled) {
                r.se()
                r.se()
            }
        }
        if (r.u(1) == 1) skipScalingListData(r)
        r.skip(1)
        r.ue()
        val sliceHeaderExtension = r.u(1) == 1
        return Pps(
            ppsId, spsId, dependentSlices, outputFlagPresent, extraSliceHeaderBits, initQp,
            sliceChromaQpOffsetsPresent, transquantBypass, tiles, entropySync,
            loopFilterAcrossSlices, deblockingOverrideEnabled, deblockingDisabled,
            sliceHeaderExtension,
        )
    }

    /** Début d'en-tête de tranche. Le numéro d'image n'est lu que sur la 1re tranche. */
    fun peekSlice(nal: ByteArray, sps: Sps?, pps: Pps?): SliceInfo {
        val type = nalType(nal)
        val r = BitReader(unescape(nal, 2, minOf(nal.size, 34)))
        val first = r.u(1) == 1
        if (isIrap(type)) r.skip(1)
        val ppsId = r.ue()
        if (!first || sps == null || pps == null || pps.ppsId != ppsId) {
            return SliceInfo(first, ppsId, null, null)
        }
        r.skip(pps.extraSliceHeaderBits)
        val sliceType = r.ue()
        if (pps.outputFlagPresent) r.skip(1)
        if (sps.separateColourPlane) r.skip(2)
        val pocLsb = if (type != 19 && type != 20) r.u(sps.log2MaxPocLsb) else 0
        return SliceInfo(first, ppsId, sliceType, pocLsb)
    }

    /** (type, contenu) de chaque message d'un NAL SEI. */
    fun seiMessages(nal: ByteArray): List<Pair<Int, ByteArray>> {
        val data = unescape(nal, 2)
        val out = ArrayList<Pair<Int, ByteArray>>()
        var pos = 0
        val n = data.size
        while (pos + 2 <= n && !(pos == n - 1 && (data[pos].toInt() and 0xFF) == 0x80)) {
            var type = 0
            while (pos < n && (data[pos].toInt() and 0xFF) == 0xFF) {
                type += 255
                pos++
            }
            if (pos >= n) break
            type += data[pos].toInt() and 0xFF
            pos++
            var size = 0
            while (pos < n && (data[pos].toInt() and 0xFF) == 0xFF) {
                size += 255
                pos++
            }
            if (pos >= n) break
            size += data[pos].toInt() and 0xFF
            pos++
            if (pos + size > n) break
            out.add(type to data.copyOfRange(pos, pos + size))
            pos += size
        }
        return out
    }

    private fun skipProfileTierLevel(r: BitReader, maxSubLayersMinus1: Int) {
        r.skip(8)
        r.skip(32)
        r.skip(4)
        r.skip(32)
        r.skip(12)
        r.skip(8)
        val profilePresent = BooleanArray(maxSubLayersMinus1)
        val levelPresent = BooleanArray(maxSubLayersMinus1)
        for (i in 0 until maxSubLayersMinus1) {
            profilePresent[i] = r.u(1) == 1
            levelPresent[i] = r.u(1) == 1
        }
        if (maxSubLayersMinus1 > 0) {
            for (i in maxSubLayersMinus1 until 8) r.skip(2)
        }
        for (i in 0 until maxSubLayersMinus1) {
            if (profilePresent[i]) {
                r.skip(32)
                r.skip(32)
                r.skip(24)
            }
            if (levelPresent[i]) r.skip(8)
        }
    }

    private fun skipScalingListData(r: BitReader) {
        for (sizeId in 0 until 4) {
            val step = if (sizeId == 3) 3 else 1
            var matrix = 0
            while (matrix < 6) {
                if (r.u(1) == 0) {
                    r.ue()
                } else {
                    if (sizeId > 1) r.se()
                    repeat(minOf(64, 1 shl (4 + (sizeId shl 1)))) { r.se() }
                }
                matrix += step
            }
        }
    }

    /** Lit un jeu de références court terme du SPS. Renvoie son nombre d'images. */
    private fun readStRps(r: BitReader, idx: Int, numDeltaPocs: IntArray): Int {
        val inter = if (idx != 0) r.u(1) else 0
        if (inter == 1) {
            r.skip(1)
            r.ue()
            var count = 0
            repeat(numDeltaPocs[idx - 1] + 1) {
                val used = r.u(1)
                val useDelta = if (used == 1) 1 else r.u(1)
                count += useDelta
            }
            return count
        }
        val negative = r.ue()
        val positive = r.ue()
        repeat(negative + positive) {
            r.ue()
            r.skip(1)
        }
        return negative + positive
    }
}

data class Sps(
    val spsId: Int = 0,
    val chromaFormatIdc: Int = 1,
    val separateColourPlane: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val log2MaxPocLsb: Int = 8,
    val log2MinCb: Int = 3,
    val log2Ctb: Int = 5,
    val log2MinTb: Int = 2,
    val log2MaxTb: Int = 5,
    val maxThDepthIntra: Int = 0,
    val sao: Boolean = false,
    val pcm: Boolean = false,
    val numStRps: Int = 0,
    val longTermRefs: Boolean = false,
    val numLongTermSps: Int = 0,
    val temporalMvp: Boolean = false,
)

data class Pps(
    val ppsId: Int = 0,
    val spsId: Int = 0,
    val dependentSlices: Boolean = false,
    val outputFlagPresent: Boolean = false,
    val extraSliceHeaderBits: Int = 0,
    val initQp: Int = 26,
    val sliceChromaQpOffsetsPresent: Boolean = false,
    val transquantBypass: Boolean = false,
    val tiles: Boolean = false,
    val entropySync: Boolean = false,
    val loopFilterAcrossSlices: Boolean = false,
    val deblockingOverrideEnabled: Boolean = false,
    val deblockingDisabled: Boolean = false,
    val sliceHeaderExtension: Boolean = false,
)

data class SliceInfo(
    val firstInPicture: Boolean,
    val ppsId: Int,
    val sliceType: Int?,
    val pocLsb: Int?,
)

class BitReader(private val data: ByteArray) {
    private var pos = 0
    private val nbits = data.size * 8

    /** Lit n bits (n ≤ 31). */
    fun u(n: Int): Int {
        if (n == 0) return 0
        require(n <= 31) { "u($n) trop large" }
        if (pos + n > nbits) throw IllegalArgumentException("fin de NAL inattendue")
        var v = 0
        var p = pos
        repeat(n) {
            v = (v shl 1) or ((data[p shr 3].toInt() shr (7 - (p and 7))) and 1)
            p++
        }
        pos = p
        return v
    }

    fun skip(n: Int) {
        if (pos + n > nbits) throw IllegalArgumentException("fin de NAL inattendue")
        pos += n
    }

    fun ue(): Int {
        var zeros = 0
        while (u(1) == 0) {
            zeros++
            if (zeros > 30) throw IllegalArgumentException("exp-golomb invalide")
        }
        return (1 shl zeros) - 1 + u(zeros)
    }

    fun se(): Int {
        val k = ue()
        return if (k and 1 == 1) (k + 1) / 2 else -(k / 2)
    }
}

/** Suite de bits qu'on écrit un par un, puis qu'on range en octets. */
class BitSink {
    private var buf = ByteArray(1024)
    var count = 0
        private set

    fun put(bit: Int) {
        if (count shr 3 >= buf.size) buf = buf.copyOf(buf.size * 2)
        if (bit != 0) {
            buf[count shr 3] = (buf[count shr 3].toInt() or (0x80 shr (count and 7))).toByte()
        }
        count++
    }

    fun u(n: Int, v: Int) {
        for (i in n - 1 downTo 0) put((v shr i) and 1)
    }

    fun ue(value: Int) {
        val v = value + 1
        val n = 32 - Integer.numberOfLeadingZeros(v)
        u(n - 1, 0)
        u(n, v)
    }

    fun se(v: Int) = ue(if (v > 0) 2 * v - 1 else -2 * v)

    fun alignWithStopBit() {
        put(1)
        while (count % 8 != 0) put(0)
    }

    /** Octets, complétés par des zéros. */
    fun toByteArray(): ByteArray = buf.copyOf((count + 7) shr 3)
}

/** Codeur CABAC (H.265 9.3.4.3, tables 9-52 et 9-53), pour une tranche I. */
internal class CabacEncoder(sliceQp: Int) {
    val bits = BitSink()
    private var low = 0
    private var range = 510
    private var first = true
    private var outstanding = 0
    private val state = IntArray(CTX_COUNT)
    private val mps = IntArray(CTX_COUNT)

    init {
        val qp = sliceQp.coerceIn(0, 51)
        for (i in 0 until CTX_COUNT) {
            val value = CTX_INIT[i]
            val slope = (value shr 4) * 5 - 45
            val offset = ((value and 15) shl 3) - 16
            val pre = (((slope * qp) shr 4) + offset).coerceIn(1, 126)
            mps[i] = if (pre > 63) 1 else 0
            state[i] = if (mps[i] == 1) pre - 64 else 63 - pre
        }
    }

    private fun put(bit: Int) {
        if (first) first = false else bits.put(bit)
        while (outstanding > 0) {
            bits.put(1 - bit)
            outstanding--
        }
    }

    private fun renorm() {
        while (range < 256) {
            if (low < 256) {
                put(0)
            } else if (low >= 512) {
                low -= 512
                put(1)
            } else {
                low -= 256
                outstanding++
            }
            range = range shl 1
            low = low shl 1
        }
    }

    fun decision(ctx: Int, bit: Int) {
        val lps = RANGE_LPS[state[ctx] * 4 + ((range shr 6) and 3)]
        range -= lps
        if (bit != mps[ctx]) {
            low += range
            range = lps
            if (state[ctx] == 0) mps[ctx] = 1 - mps[ctx]
            state[ctx] = NEXT_STATE_LPS[state[ctx]]
        } else {
            state[ctx] = minOf(state[ctx] + 1, 62)
        }
        renorm()
    }

    fun bypass(bit: Int) {
        low = low shl 1
        if (bit != 0) low += range
        if (low >= 1024) {
            put(1)
            low -= 1024
        } else if (low < 512) {
            put(0)
        } else {
            low -= 512
            outstanding++
        }
    }

    fun terminate(bit: Int) {
        range -= 2
        if (bit == 0) {
            renorm()
            return
        }
        low += range
        range = 2
        renorm()
        put((low shr 9) and 1)
        // Le dernier bit écrit vaut 1 : c'est aussi le bit d'arrêt du NAL.
        bits.put((low shr 8) and 1)
        bits.put(1)
    }

    companion object {
        // Contextes d'une tranche I (tables 9-5 à 9-37), rangés à la suite.
        const val SPLIT_CU_FLAG = 0 // 3 contextes
        const val CU_TRANSQUANT_BYPASS_FLAG = 3
        const val PART_MODE = 4
        const val PREV_INTRA_LUMA_PRED_FLAG = 5
        const val INTRA_CHROMA_PRED_MODE = 6
        const val SPLIT_TRANSFORM_FLAG = 7 // 3 contextes
        const val CBF_LUMA = 10 // 2 contextes
        const val CBF_CHROMA = 12 // 4 contextes
        const val CTX_COUNT = 16

        private val CTX_INIT = intArrayOf(
            139, 141, 157, // split_cu_flag
            154, // cu_transquant_bypass_flag
            184, // part_mode
            184, // prev_intra_luma_pred_flag
            63, // intra_chroma_pred_mode
            153, 138, 138, // split_transform_flag
            111, 141, // cbf_luma
            94, 138, 182, 154, // cbf_chroma
        )

        private val RANGE_LPS = intArrayOf(
            128, 176, 208, 240, 128, 167, 197, 227, 128, 158, 187, 216, 123, 150, 178, 205,
            116, 142, 169, 195, 111, 135, 160, 185, 105, 128, 152, 175, 100, 122, 144, 166,
            95, 116, 137, 158, 90, 110, 130, 150, 85, 104, 123, 142, 81, 99, 117, 135,
            77, 94, 111, 128, 73, 89, 105, 122, 69, 85, 100, 116, 66, 80, 95, 110,
            62, 76, 90, 104, 59, 72, 86, 99, 56, 69, 81, 94, 53, 65, 77, 89,
            51, 62, 73, 85, 48, 59, 69, 80, 46, 56, 66, 76, 43, 53, 63, 72,
            41, 50, 59, 69, 39, 48, 56, 65, 37, 45, 54, 62, 35, 43, 51, 59,
            33, 41, 48, 56, 32, 39, 46, 53, 30, 37, 43, 50, 29, 35, 41, 48,
            27, 33, 39, 45, 26, 31, 37, 43, 24, 30, 35, 41, 23, 28, 33, 39,
            22, 27, 32, 37, 21, 26, 30, 35, 20, 24, 29, 33, 19, 23, 27, 31,
            18, 22, 26, 30, 17, 21, 25, 28, 16, 20, 23, 27, 15, 19, 22, 25,
            14, 18, 21, 24, 14, 17, 20, 23, 13, 16, 19, 22, 12, 15, 18, 21,
            12, 14, 17, 20, 11, 14, 16, 19, 11, 13, 15, 18, 10, 12, 15, 17,
            10, 12, 14, 16, 9, 11, 13, 15, 9, 11, 12, 14, 8, 10, 12, 14,
            8, 9, 11, 13, 7, 9, 11, 12, 7, 9, 10, 12, 7, 8, 10, 11,
            6, 8, 9, 11, 6, 7, 9, 10, 6, 7, 8, 9, 2, 2, 2, 2,
        )

        private val NEXT_STATE_LPS = intArrayOf(
            0, 0, 1, 2, 2, 4, 4, 5, 6, 7, 8, 9, 9, 11, 11, 12,
            13, 13, 15, 15, 16, 16, 18, 18, 19, 19, 21, 21, 22, 22, 23, 24,
            24, 25, 26, 26, 27, 27, 28, 29, 29, 30, 30, 30, 31, 32, 32, 33,
            33, 33, 34, 34, 35, 35, 35, 36, 36, 36, 37, 37, 37, 38, 38, 63,
        )
    }
}

/** Fabrique l'image clé grise d'un couple SPS/PPS. Le dessin est calculé une fois. */
class GreyKeyframe(spsNal: ByteArray, ppsNal: ByteArray) {
    val sps: Sps = Hevc.parseSps(spsNal)
    val pps: Pps = Hevc.parsePps(ppsNal)
    private val picture: ByteArray

    init {
        checkSupported(sps, pps)
        picture = encodeGreyPicture(sps, pps)
    }

    /** NAL CRA gris portant ce numéro d'image (sans code de début). */
    fun nal(pocLsb: Int): ByteArray {
        val header = craSliceHeader(sps, pps, pocLsb)
        val body = ByteArray(header.size + picture.size)
        header.copyInto(body)
        picture.copyInto(body, header.size)
        val escaped = Hevc.escape(body)
        val out = ByteArray(2 + escaped.size)
        out[0] = (Hevc.NAL_CRA shl 1).toByte()
        out[1] = 1
        escaped.copyInto(out, 2)
        return out
    }

    /** Image clé à placer juste avant une image P qui référence l'image précédente. */
    fun before(firstLivePocLsb: Int): ByteArray = nal(firstLivePocLsb - 1)

    companion object {
        fun checkSupported(sps: Sps, pps: Pps) {
            if (sps.chromaFormatIdc != 1 || sps.separateColourPlane) {
                throw HevcUnsupported("seul le 4:2:0 est géré")
            }
            if (sps.pcm) throw HevcUnsupported("PCM non géré")
            if (pps.tiles || pps.entropySync) throw HevcUnsupported("tuiles / WPP non gérés")
            if (pps.spsId != sps.spsId) throw HevcUnsupported("le PPS ne pointe pas sur ce SPS")
            if (sps.width !in 1..16384 || sps.height !in 1..16384) {
                throw HevcUnsupported("taille d'image invalide")
            }
            if (!(3 <= sps.log2MinCb && sps.log2MinCb <= sps.log2Ctb && sps.log2Ctb <= 6)) {
                throw HevcUnsupported("taille de bloc invalide")
            }
            if (!(2 <= sps.log2MinTb && sps.log2MinTb <= sps.log2MaxTb && sps.log2MaxTb <= 5)) {
                throw HevcUnsupported("taille de transformée invalide")
            }
        }

        /**
         * Données de tranche : chaque bloc est prédit (mode le plus probable), sans résidu.
         *
         * Sans voisin décodé la prédiction vaut le gris moyen ; chaque bloc suivant
         * recopie donc du gris. L'image entière est grise.
         */
        private fun encodeGreyPicture(sps: Sps, pps: Pps): ByteArray {
            val cabac = CabacEncoder(pps.initQp)
            val width = sps.width
            val height = sps.height
            val minCb = sps.log2MinCb
            val unit = 1 shl minCb
            val cols = (width + unit - 1) shr minCb
            val rows = (height + unit - 1) shr minCb
            val depthMap = IntArray(cols * rows) { -1 }

            fun transformTree(log2: Int, depth: Int) {
                if (depth == 0) {
                    cabac.decision(CabacEncoder.CBF_CHROMA, 0)
                    cabac.decision(CabacEncoder.CBF_CHROMA, 0)
                }
                val codedSplit = log2 <= sps.log2MaxTb && log2 > sps.log2MinTb &&
                    depth < sps.maxThDepthIntra
                val split: Boolean
                if (codedSplit) {
                    cabac.decision(CabacEncoder.SPLIT_TRANSFORM_FLAG + (5 - log2), 0)
                    split = false
                } else {
                    split = log2 > sps.log2MaxTb
                }
                if (split) {
                    repeat(4) { transformTree(log2 - 1, depth + 1) }
                    return
                }
                cabac.decision(CabacEncoder.CBF_LUMA + (if (depth == 0) 1 else 0), 0)
            }

            fun codingUnit(x: Int, y: Int, log2: Int, depth: Int) {
                val size = 1 shl log2
                for (yy in (y shr minCb) until minOf(rows, (y + size) shr minCb)) {
                    for (xx in (x shr minCb) until minOf(cols, (x + size) shr minCb)) {
                        depthMap[yy * cols + xx] = depth
                    }
                }
                if (pps.transquantBypass) {
                    cabac.decision(CabacEncoder.CU_TRANSQUANT_BYPASS_FLAG, 0)
                }
                if (log2 == minCb) cabac.decision(CabacEncoder.PART_MODE, 1)
                cabac.decision(CabacEncoder.PREV_INTRA_LUMA_PRED_FLAG, 1)
                cabac.bypass(0)
                cabac.decision(CabacEncoder.INTRA_CHROMA_PRED_MODE, 0)
                transformTree(log2, 0)
            }

            fun quadtree(x: Int, y: Int, log2: Int, depth: Int) {
                val size = 1 shl log2
                val inside = x + size <= width && y + size <= height
                if (inside && log2 > minCb) {
                    var ctx = 0
                    if (x > 0 && depthMap[(y shr minCb) * cols + ((x - 1) shr minCb)] > depth) ctx++
                    if (y > 0 && depthMap[((y - 1) shr minCb) * cols + (x shr minCb)] > depth) ctx++
                    cabac.decision(CabacEncoder.SPLIT_CU_FLAG + ctx, 0)
                    codingUnit(x, y, log2, depth)
                    return
                }
                if (log2 > minCb) {
                    val half = size shr 1
                    for (dy in intArrayOf(0, half)) {
                        for (dx in intArrayOf(0, half)) {
                            if (x + dx < width && y + dy < height) {
                                quadtree(x + dx, y + dy, log2 - 1, depth + 1)
                            }
                        }
                    }
                    return
                }
                codingUnit(x, y, log2, depth)
            }

            val ctb = 1 shl sps.log2Ctb
            val lastX = ((width - 1) shr sps.log2Ctb) shl sps.log2Ctb
            val lastY = ((height - 1) shr sps.log2Ctb) shl sps.log2Ctb
            var y = 0
            while (y < height) {
                var x = 0
                while (x < width) {
                    quadtree(x, y, sps.log2Ctb, 0)
                    cabac.terminate(if (x == lastX && y == lastY) 1 else 0)
                    x += ctb
                }
                y += ctb
            }
            return cabac.bits.toByteArray()
        }

        private fun craSliceHeader(sps: Sps, pps: Pps, pocLsb: Int): ByteArray {
            val w = BitSink()
            w.u(1, 1)
            w.u(1, 0)
            w.ue(pps.ppsId)
            w.u(pps.extraSliceHeaderBits, 0)
            w.ue(Hevc.SLICE_I)
            if (pps.outputFlagPresent) w.u(1, 1)
            w.u(sps.log2MaxPocLsb, pocLsb and ((1 shl sps.log2MaxPocLsb) - 1))
            // Jeu de références vide, écrit dans la tranche : l'image clé ne dépend de rien.
            w.u(1, 0)
            if (sps.numStRps != 0) w.u(1, 0)
            w.ue(0)
            w.ue(0)
            if (sps.longTermRefs) {
                if (sps.numLongTermSps > 0) w.ue(0)
                w.ue(0)
            }
            if (sps.temporalMvp) w.u(1, 0)
            if (sps.sao) {
                w.u(1, 0)
                w.u(1, 0)
            }
            w.se(0)
            if (pps.sliceChromaQpOffsetsPresent) {
                w.se(0)
                w.se(0)
            }
            if (pps.deblockingOverrideEnabled) w.u(1, 0)
            if (pps.loopFilterAcrossSlices && !pps.deblockingDisabled) w.u(1, 1)
            if (pps.sliceHeaderExtension) w.ue(0)
            w.alignWithStopBit()
            return w.toByteArray()
        }
    }
}
