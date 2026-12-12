package fr.visorax12

import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import fr.visorax12.video.AccessUnit
import fr.visorax12.video.AccessUnitAssembler
import fr.visorax12.video.AnnexBSplitter
import fr.visorax12.video.GreyKeyframe
import fr.visorax12.video.Hevc
import java.io.File
import java.nio.ByteBuffer

/**
 * Étape 2 : le décodeur matériel de la radio, nourri sans masque.
 *
 * - Sans fichier : les vrais paramètres du flux Visor (1920x1080) puis notre image
 *   clé grise, répétée. Ça répond à « le décodeur accepte-t-il l'image fabriquée ? ».
 * - Avec un flux enregistré (visor.h265 dans le dossier de l'appli) : image clé grise
 *   puis le flux réel, au rythme de 60 images par seconde. Ça répond à « tient-il le débit ? ».
 */
class DecoderTest(
    private val surface: Surface,
    private val file: File?,
    private val lowLatency: Boolean,
    private val render: Boolean,
    private val status: (String) -> Unit,
) : Thread("decoder-test") {

    @Volatile
    private var running = true

    fun shutdown() {
        running = false
        interrupt()
    }

    private fun hex(s: String) =
        ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    // Paramètres relevés sur le flux Visor des Goggles 3, 1920x1080.
    private val vps = hex("40010c01ffff21600000030000030000030000030096ac0c0000030004000003007940")
    private val sps = hex("42010121600000030000030000030000030096a003c08010e7f96bbb726bb13501010104000003000400000300f020")
    private val pps = hex("4401c07312240890")

    private fun withStartCodes(vararg nals: ByteArray): ByteArray {
        var out = ByteArray(0)
        for (nal in nals) out += Hevc.START_CODE + nal
        return out
    }

    /** Images à donner au décodeur, dans l'ordre. */
    private fun pictures(): Sequence<ByteArray> {
        val f = file
        if (f == null) {
            val key = GreyKeyframe(sps, pps)
            return sequence {
                yield(withStartCodes(vps, sps, pps, key.nal(0)))
                var poc = 1
                while (true) {
                    yield(withStartCodes(key.nal(poc)))
                    poc = (poc + 1) and 0xFF
                }
            }
        }
        return sequence {
            while (true) {
                yieldAll(fromFile(f))
            }
        }
    }

    private fun fromFile(f: File): Sequence<ByteArray> = sequence {
        val splitter = AnnexBSplitter()
        val assembler = AccessUnitAssembler()
        var vpsNal: ByteArray? = null
        var spsNal: ByteArray? = null
        var ppsNal: ByteArray? = null
        var started = false
        val chunk = ByteArray(64 * 1024)
        f.inputStream().use { input ->
            while (true) {
                val n = input.read(chunk)
                if (n <= 0) break
                val done = ArrayList<AccessUnit>()
                for (nal in splitter.feed(chunk, 0, n)) assembler.push(nal)?.let { done += it }
                assembler.closeIfNextIsNotSlice(splitter.pendingByte)?.let { done += it }
                for (au in done) {
                    au.vps?.let { vpsNal = it }
                    au.sps?.let { spsNal = it }
                    au.pps?.let { ppsNal = it }
                    if (au.vclCount == 0) continue
                    if (started) {
                        yield(au.toByteArray())
                        continue
                    }
                    val v = vpsNal
                    val s = spsNal
                    val p = ppsNal
                    if (v == null || s == null || p == null || !au.startsPicture) continue
                    if (au.irap) {
                        yield(withStartCodes(v, s, p) + au.toByteArray())
                    } else {
                        val key = GreyKeyframe(s, p)
                        val poc = Hevc.peekSlice(au.firstVcl!!, key.sps, key.pps).pocLsb ?: continue
                        Log.i(TAG, "image clé grise ${key.sps.width}x${key.sps.height} avant l'image $poc")
                        yield(withStartCodes(v, s, p, key.before(poc)))
                        yield(au.toByteArray())
                    }
                    started = true
                }
            }
        }
    }

    override fun run() {
        var codec: MediaCodec? = null
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
            if (lowLatency) {
                // Réglages « faible retard » : le premier est propre à MediaTek, ignoré ailleurs.
                format.setInteger("vdec-lowlatency", 1)
                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
            }
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            codec = MediaCodec.createByCodecName(name ?: throw IllegalStateException("aucun décodeur H.265"))
            Log.i(TAG, "décodeur : $name")
            codec.configure(format, surface, null, 0)
            codec.start()
            loop(codec, name)
        } catch (e: InterruptedException) {
            // arrêt demandé
        } catch (e: Exception) {
            Log.e(TAG, "échec", e)
            status("ÉCHEC : ${e.javaClass.simpleName} ${e.message}")
        } finally {
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            codec?.release()
        }
    }

    private fun loop(codec: MediaCodec, name: String) {
        val info = MediaCodec.BufferInfo()
        val source = pictures().iterator()
        var pending: ByteArray? = null
        var fed = 0L
        var out = 0L
        var bytes = 0L
        var outSize = ""
        val t0 = SystemClock.elapsedRealtimeNanos()
        var lastReport = t0
        var lastOut = 0L
        var lastBytes = 0L
        var worstGapMs = 0L
        var lastOutT = 0L
        val periodNs = 1_000_000_000L / 60
        while (running) {
            // Une image toutes les 1/60 s, comme le masque.
            val due = t0 + fed * periodNs
            val now = SystemClock.elapsedRealtimeNanos()
            if (now >= due) {
                if (pending == null && source.hasNext()) pending = source.next()
                val data = pending
                if (data != null) {
                    val index = codec.dequeueInputBuffer(0)
                    if (index >= 0) {
                        val buffer: ByteBuffer = codec.getInputBuffer(index)!!
                        buffer.clear()
                        buffer.put(data)
                        codec.queueInputBuffer(index, 0, data.size, fed * 1_000_000L / 60, 0)
                        fed++
                        bytes += data.size
                        pending = null
                    }
                }
            }
            val outIndex = codec.dequeueOutputBuffer(info, 2_000)
            if (outIndex >= 0) {
                codec.releaseOutputBuffer(outIndex, render)
                out++
                val t = SystemClock.elapsedRealtimeNanos()
                if (lastOutT != 0L) worstGapMs = maxOf(worstGapMs, (t - lastOutT) / 1_000_000)
                lastOutT = t
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = codec.outputFormat
                outSize = "${f.getInteger(MediaFormat.KEY_WIDTH)}x${f.getInteger(MediaFormat.KEY_HEIGHT)}"
                Log.i(TAG, "format de sortie : $f")
            }
            val t = SystemClock.elapsedRealtimeNanos()
            if (t - lastReport >= 1_000_000_000L) {
                val seconds = (t - lastReport) / 1e9
                val fps = (out - lastOut) / seconds
                val mbit = (bytes - lastBytes) * 8 / seconds / 1e6
                val line = "%s %s | entrées %d sorties %d | %.1f img/s | %.1f Mbit/s | retard %d img | pire écart %d ms | %s".format(
                    name, outSize, fed, out, fps, mbit, fed - out, worstGapMs,
                    (if (file == null) "image clé grise seule" else file.name) + (if (lowLatency) " | faible retard" else "") + (if (render) "" else " | sans affichage"),
                )
                Log.i(TAG, line)
                status(line)
                lastReport = t
                lastOut = out
                lastBytes = bytes
                worstGapMs = 0
            }
        }
    }

    companion object {
        const val TAG = "VisorAX12"
    }
}
