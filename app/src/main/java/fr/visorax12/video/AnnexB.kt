package fr.visorax12.video

/** Octets du flux → NAL complets. Un NAL est complet quand le code de début suivant arrive. */
class AnnexBSplitter {
    private var buf = ByteArray(1 shl 16)
    private var len = 0
    private var nalStart = -1
    private var scan = 0

    fun reset() {
        len = 0
        nalStart = -1
        scan = 0
    }

    /** Premier octet du NAL en cours de réception, dès qu'il est là (-1 sinon). */
    val pendingByte: Int
        get() = if (nalStart < 0 || nalStart >= len) -1 else buf[nalStart].toInt() and 0xFF

    fun feed(data: ByteArray, offset: Int = 0, count: Int = data.size): List<ByteArray> {
        if (len + count > buf.size) buf = buf.copyOf(maxOf(buf.size * 2, len + count))
        System.arraycopy(data, offset, buf, len, count)
        len += count
        val out = ArrayList<ByteArray>()
        while (true) {
            val pos = findStartCode(scan)
            if (pos < 0) {
                scan = maxOf(scan, len - 2)
                break
            }
            if (nalStart >= 0) {
                var end = pos
                while (end > nalStart && buf[end - 1].toInt() == 0) end--
                if (end > nalStart) out.add(buf.copyOfRange(nalStart, end))
            }
            nalStart = pos + 3
            scan = pos + 3
        }
        if (nalStart > 0) {
            System.arraycopy(buf, nalStart, buf, 0, len - nalStart)
            len -= nalStart
            scan -= nalStart
            nalStart = 0
        } else if (nalStart < 0 && len > 2) {
            System.arraycopy(buf, len - 2, buf, 0, 2)
            len = 2
            scan = 0
        }
        if (len > MAX_PENDING) reset()
        return out
    }

    private fun findStartCode(from: Int): Int {
        var i = maxOf(from, 0)
        val last = len - 3
        while (i <= last) {
            if (buf[i + 2].toInt() == 1) {
                if (buf[i].toInt() == 0 && buf[i + 1].toInt() == 0) return i
                i += 3
            } else if (buf[i + 2].toInt() != 0) {
                i += 3
            } else {
                i++
            }
        }
        return -1
    }

    companion object {
        const val MAX_PENDING = 8 * 1024 * 1024
    }
}

/** Une image : ses NAL utiles au décodeur et ce qu'on a lu dedans. */
class AccessUnit {
    val nals = ArrayList<ByteArray>()
    var vps: ByteArray? = null
    var sps: ByteArray? = null
    var pps: ByteArray? = null
    var firstVcl: ByteArray? = null
    var vclCount = 0
    var irap = false

    /** true/false = bit de rafraîchissement du SEI 244 ; null = SEI absent. */
    var refresh: Boolean? = null

    /** H.265 : first_slice_segment_in_pic_flag de la première tranche. */
    val startsPicture: Boolean
        get() = firstVcl.let { it != null && it.size > 2 && (it[2].toInt() and 0x80) != 0 }

    val size: Int
        get() = nals.sumOf { it.size + 4 }

    fun toByteArray(): ByteArray {
        val out = ByteArray(size)
        var at = 0
        for (nal in nals) {
            Hevc.START_CODE.copyInto(out, at)
            nal.copyInto(out, at + 4)
            at += nal.size + 4
        }
        return out
    }
}

/**
 * NAL → images (H.265).
 *
 * Une image part dès que ses tranches sont toutes là, sans attendre l'image
 * suivante : le premier NAL qui n'est pas une tranche suffit à le savoir.
 * Les SEI de fin ne servent pas au décodeur : jetés.
 */
class AccessUnitAssembler {
    private var cur = AccessUnit()

    fun reset() {
        cur = AccessUnit()
    }

    private fun emit(): AccessUnit {
        val au = cur
        cur = AccessUnit()
        return au
    }

    fun closeIfNextIsNotSlice(pendingByte: Int): AccessUnit? {
        if (pendingByte < 0 || cur.vclCount == 0) return null
        if (Hevc.isVcl((pendingByte shr 1) and 0x3F)) return null
        return emit()
    }

    fun push(nal: ByteArray): AccessUnit? {
        if (nal.isEmpty()) return null
        val type = Hevc.nalType(nal)
        var done: AccessUnit? = null
        if (Hevc.isVcl(type)) {
            if (cur.vclCount > 0 && nal.size > 2 && (nal[2].toInt() and 0x80) != 0) done = emit()
            if (cur.firstVcl == null) {
                cur.firstVcl = nal
                cur.irap = Hevc.isIrap(type)
            }
            cur.vclCount++
            cur.nals.add(nal)
            return done
        }
        if (cur.vclCount > 0) done = emit()
        when (type) {
            Hevc.NAL_SEI_SUFFIX, Hevc.NAL_END_OF_SEQ, Hevc.NAL_END_OF_BITSTREAM, Hevc.NAL_FILLER ->
                return done
            Hevc.NAL_VPS -> cur.vps = nal
            Hevc.NAL_SPS -> cur.sps = nal
            Hevc.NAL_PPS -> cur.pps = nal
            Hevc.NAL_SEI_PREFIX -> if (cur.refresh == null) {
                try {
                    for ((ptype, payload) in Hevc.seiMessages(nal)) {
                        if (ptype == SEI_DJI_FRAME_INFO && payload.isNotEmpty()) {
                            cur.refresh = (payload[0].toInt() and SEI_REFRESH_BIT) != 0
                            break
                        }
                    }
                } catch (_: RuntimeException) {
                }
            }
        }
        cur.nals.add(nal)
        return done
    }

    companion object {
        // Message SEI propre au flux DJI, présent sur chaque image. Le bit 0x10 de son
        // premier octet est levé pendant un rafraîchissement par bandes.
        const val SEI_DJI_FRAME_INFO = 244
        const val SEI_REFRESH_BIT = 0x10
    }
}
