package fr.visorax12

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import fr.visorax12.gl.VideoRenderer
import fr.visorax12.net.Arp
import fr.visorax12.net.RndisSession
import fr.visorax12.net.TcpClient
import fr.visorax12.usb.UsbRndisTransport
import fr.visorax12.video.AccessUnit
import fr.visorax12.video.AccessUnitAssembler
import fr.visorax12.video.AnnexBSplitter
import fr.visorax12.video.StartGate
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * L'image du masque en direct, avec reprise automatique.
 *
 * USB → carte réseau RNDIS → TCP vers 192.168.60.2:9100 → découpage du flux
 * → porte de démarrage (image clé grise, sortie masquée jusqu'à l'image
 * complète) → décodeur matériel → écran.
 *
 * Un fil lit l'USB et prépare les images ; un autre nourrit le décodeur.
 * Tant que l'USB tient, toute rupture (connexion fermée, flux muet, format
 * qui change, image jamais complète) se répare par une nouvelle connexion.
 * Si l'USB lui-même lâche, le lecteur s'arrête et l'écran le relance au
 * rebranchement.
 *
 * Ce qui est envoyé au masque : l'ouverture de sa carte réseau, l'ARP, et les
 * paquets TCP de connexion et de confirmation. Rien sur les autres interfaces.
 */
class LivePlayer(
    private val manager: UsbManager,
    private val device: UsbDevice,
    private val surface: Surface,
    private val renderer: VideoRenderer,
    /** (ligne d'état, image affichée) — appelé une fois par seconde et à chaque changement. */
    private val status: (String, Boolean) -> Unit,
) {
    private class Picture(val index: Long, val data: ByteArray)

    @Volatile
    private var running = false
    private var usbThread: Thread? = null

    @Volatile
    private var decoderThread: Thread? = null

    @Volatile
    private var decoderRunning = false

    // Images prêtes pour le décodeur. Deux secondes de marge, jamais remplie en temps normal.
    private val pictures = ArrayBlockingQueue<Picture>(120)

    /** Numéro de la première image à montrer ; -1 = garder l'écran tel quel. */
    @Volatile
    private var showFrom = -1L

    @Volatile private var stage = "démarrage"
    @Volatile private var size = ""
    @Volatile private var bytes = 0L
    @Volatile private var received = 0L
    @Volatile private var shown = 0L
    @Volatile private var skipped = 0L
    @Volatile private var overflow = false
    @Volatile private var showing = false
    private var connections = 0
    private var outOfOrder = 0L
    private var pocGaps = 0

    val isRunning: Boolean get() = running

    fun start() {
        if (running) return
        running = true
        usbThread = Thread({ usbLoop() }, "visor-usb").also { it.start() }
    }

    fun stop() {
        running = false
        usbThread?.join(3000)
        usbThread = null
    }

    private fun say(text: String) {
        if (text == stage) return
        stage = text
        Log.i(TAG, text)
        status(text, showing)
    }

    // --- USB et reprises --------------------------------------------------------

    private fun usbLoop() {
        val transport = try {
            UsbRndisTransport.open(manager, device)
        } catch (e: Exception) {
            say("ÉCHEC à l'ouverture USB : ${e.message}")
            running = false
            return
        }
        try {
            val session = RndisSession(transport)
            session.open()
            say("carte réseau ouverte")
            var gate = StartGate()
            while (running) {
                connections++
                val pause = oneConnection(session, gate)
                showFrom = -1 // l'écran garde la dernière image pendant la reprise
                showing = false
                if (gate.formatChanged) {
                    stopDecoder()
                    gate = StartGate()
                } else {
                    gate.reset()
                }
                // On laisse le masque libérer sa place, en vidant ce qui traîne sur l'USB.
                val until = SystemClock.elapsedRealtime() + pause
                while (running && SystemClock.elapsedRealtime() < until) session.receive(20)
            }
        } catch (e: Exception) {
            Log.e(TAG, "échec", e)
            say("USB perdu : ${e.message ?: e.javaClass.simpleName}")
        } finally {
            stopDecoder()
            try {
                transport.close()
            } catch (_: Exception) {
            }
            running = false
            showing = false
            status(stage, false)
        }
    }

    /** Une connexion au port 9100, jusqu'à sa fin. Renvoie la pause avant la suivante, en ms. */
    private fun oneConnection(session: RndisSession, gate: StartGate): Long {
        val splitter = AnnexBSplitter()
        val assembler = AccessUnitAssembler()
        var h264 = false
        var nowMs = SystemClock.elapsedRealtime()
        fun take(au: AccessUnit) {
            if (au.nals.any { isH264(it) }) h264 = true
            if (h264) return
            if (au.vclCount > 0) received++
            gate.feed(au, nowMs) { index, data ->
                if (decoderThread == null) {
                    renderer.setVideoSize(gate.width, gate.height)
                    startDecoder(gate.width, gate.height)
                }
                if (!pictures.offer(Picture(index, data))) overflow = true
            }
            if (showFrom < 0 && gate.showFrom >= 0) {
                showFrom = gate.showFrom
                Log.i(TAG, "image montrée : ${gate.cleanReason}")
            }
        }
        val client = TcpClient(
            session.mac, Arp.ip(OUR_IP), Arp.ip(GOGGLES_IP), VISOR_PORT,
            ourPort = 40000 + Random.nextInt(20000),
            initialSequence = Random.nextInt(),
            send = { session.send(it) },
            onData = { buffer, offset, length ->
                bytes += length
                for (nal in splitter.feed(buffer, offset, length)) assembler.push(nal)?.let { take(it) }
                assembler.closeIfNextIsNotSlice(splitter.pendingByte)?.let { take(it) }
            },
        )
        overflow = false
        client.start(nowMs)
        var lastReport = nowMs
        var lastData = nowMs
        var seenBytes = bytes
        var why = ""
        var pause = RETRY_PAUSE_MS
        try {
            while (running && why.isEmpty()) {
                val frames = session.receive(10)
                nowMs = SystemClock.elapsedRealtime()
                for (frame in frames) client.onFrame(frame, nowMs)
                client.tick(nowMs)
                if (bytes != seenBytes) {
                    seenBytes = bytes
                    lastData = nowMs
                }
                outOfOrder = client.segmentsOutOfOrder
                pocGaps = gate.pocGaps
                size = if (gate.width > 0) "${gate.width}x${gate.height}" else ""
                showing = showFrom >= 0
                when {
                    client.state == TcpClient.State.CLOSED -> why = client.closeReason
                    h264 -> {
                        why = "flux H.264 (D-Log M) : pas encore géré, repasser le masque en couleur normale"
                        pause = 2000
                    }
                    gate.formatChanged -> {
                        why = "le flux change de format"
                        pause = SHORT_PAUSE_MS
                    }
                    gate.reconnect != null -> {
                        why = gate.reconnect!!
                        pause = SHORT_PAUSE_MS
                    }
                    overflow -> {
                        why = "le décodeur ne suit plus"
                        pause = SHORT_PAUSE_MS
                    }
                    !decoderRunning && decoderThread != null -> why = "décodeur arrêté"
                    client.state == TcpClient.State.CONNECTED && nowMs - lastData >= SILENCE_MS ->
                        why = "plus rien reçu depuis ${SILENCE_MS / 1000} s"
                }
                if (why.isEmpty()) {
                    say(
                        when {
                            client.state != TcpClient.State.CONNECTED -> "recherche du masque"
                            !gate.started -> "connecté, attente du flux" +
                                if (gate.waiting.isEmpty()) "" else " (${gate.waiting})"
                            !gate.clean -> "flux reçu, attente d'une image complète"
                            else -> "en direct"
                        },
                    )
                }
                if (nowMs - lastReport >= 1000) {
                    report((nowMs - lastReport) / 1000.0)
                    lastReport = nowMs
                }
            }
        } finally {
            try {
                client.abort()
            } catch (_: Exception) {
            }
        }
        if (why.isNotEmpty()) {
            if (!decoderRunning && decoderThread != null) stopDecoder()
            pictures.clear()
            say("reprise : $why")
        }
        return pause
    }

    private fun isH264(nal: ByteArray): Boolean {
        if (nal.size < 2) return false
        val head = nal[0].toInt() and 0xFF
        return head == 0x67 || head == 0x68 || (head == 0x09 && nal.size == 2)
    }

    // --- décodeur ---------------------------------------------------------------

    private fun startDecoder(width: Int, height: Int) {
        pictures.clear()
        decoderRunning = true
        decoderThread = Thread({ decoderLoop(width, height) }, "visor-decodeur").also { it.start() }
    }

    private fun stopDecoder() {
        decoderRunning = false
        decoderThread?.join(3000)
        decoderThread = null
        pictures.clear()
    }

    private fun decoderLoop(width: Int, height: Int) {
        var codec: MediaCodec? = null
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, width, height)
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024)
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
                ?: throw IllegalStateException("aucun décodeur H.265")
            codec = MediaCodec.createByCodecName(name)
            codec.configure(format, surface, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            while (decoderRunning) {
                val picture = pictures.poll(4, TimeUnit.MILLISECONDS)
                if (picture != null) {
                    var index = -1
                    while (decoderRunning && index < 0) {
                        index = codec.dequeueInputBuffer(5_000)
                        if (index < 0) drain(codec, info)
                    }
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index)!!
                        buffer.clear()
                        buffer.put(picture.data)
                        // Le « temps » de l'image est son numéro : il ressort tel quel du décodeur.
                        codec.queueInputBuffer(index, 0, picture.data.size, picture.index, 0)
                    }
                }
                drain(codec, info)
            }
        } catch (e: Exception) {
            Log.e(TAG, "décodeur", e)
        } finally {
            decoderRunning = false
            try {
                codec?.stop()
            } catch (_: Exception) {
            }
            codec?.release()
        }
    }

    /**
     * Sort ce que le décodeur a fini.
     * - Les images d'avant `showFrom` (démarrage sur fond gris) ne sont jamais montrées.
     * - L'écran de la radio tourne à 56 Hz pour un flux à 60 : parmi les images
     *   prêtes, seule la dernière est affichée.
     */
    private fun drain(codec: MediaCodec, info: MediaCodec.BufferInfo) {
        var last = -1
        while (true) {
            val index = codec.dequeueOutputBuffer(info, 0)
            if (index >= 0) {
                val from = showFrom
                if (from < 0 || info.presentationTimeUs < from) {
                    codec.releaseOutputBuffer(index, false)
                    continue
                }
                if (last >= 0) {
                    codec.releaseOutputBuffer(last, false)
                    skipped++
                }
                last = index
            } else if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED || index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                continue
            } else {
                break
            }
        }
        if (last >= 0) {
            codec.releaseOutputBuffer(last, true)
            shown++
        }
    }

    // --- compte rendu -----------------------------------------------------------

    private var lastBytes = 0L
    private var lastReceived = 0L
    private var lastShown = 0L
    private var lastDrawn = 0L

    private fun report(seconds: Double) {
        val line = "%s | %s | %.1f Mbit/s | reçues %.0f img/s | affichées %.0f img/s | écran %.0f img/s | file %d | jetées %d | connexions %d | désordre %d | sauts %d".format(
            stage, size, (bytes - lastBytes) * 8 / seconds / 1e6,
            (received - lastReceived) / seconds, (shown - lastShown) / seconds,
            (renderer.drawn - lastDrawn) / seconds, pictures.size, skipped, connections, outOfOrder, pocGaps,
        )
        lastBytes = bytes
        lastReceived = received
        lastShown = shown
        lastDrawn = renderer.drawn
        Log.i(TAG, line)
        status(line, showing)
    }

    companion object {
        const val TAG = "VisorAX12"
        const val OUR_IP = "192.168.60.1"
        const val GOGGLES_IP = "192.168.60.2"
        const val VISOR_PORT = 9100
        const val RETRY_PAUSE_MS = 1000L
        const val SHORT_PAUSE_MS = 300L
        const val SILENCE_MS = 3000L
    }
}
