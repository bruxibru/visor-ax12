package fr.visorax12.video

/**
 * Démarre le décodeur sur un flux sans image clé, sans rien montrer de cassé.
 * H.265 seulement.
 *
 * 1. On donne au décodeur une image clé grise fabriquée, puis le flux réel.
 *    Il décode tout de suite, mais sur du gris : l'image est fausse tant que
 *    l'émetteur n'a pas tout rafraîchi.
 * 2. Chaque image donnée au décodeur porte un numéro. `showFrom` dit à partir
 *    de quel numéro on peut afficher : -1 tant que l'image n'est pas propre.
 * 3. L'émetteur rafraîchit quand un client se connecte. Sans rafraîchissement
 *    complet en `maxWaitMs`, on demande une reconnexion (`reconnect`). Au bout
 *    de REFRESH_ATTEMPTS essais on montre quand même.
 *
 * Un rafraîchissement commence par une image qui porte un SPS (avec le bit
 * 0x10 du SEI 244 s'il est là) et balaie l'image en quelques images. Il est
 * fini quand le bit retombe ou qu'un autre balayage commence.
 *
 * Si le format change en route, `formatChanged` passe à vrai : à l'appelant
 * de tout relancer (décodeur compris) avec une porte neuve.
 *
 * Aucune dépendance Android : testé sur le Mac.
 */
class StartGate(private val maxWaitMs: Long = 3000) {
    var started = false
        private set
    var clean = false
        private set
    var cleanReason = ""
        private set

    /** Numéro de la première image affichable ; -1 = ne rien montrer de neuf. */
    var showFrom = -1L
        private set

    /** Nombre d'images données au décodeur depuis le début ; aussi le numéro de la prochaine. */
    var pushedTotal = 0L
        private set
    var reconnect: String? = null
        private set
    var formatChanged = false
        private set
    var waiting = ""
        private set
    var width = 0
        private set
    var height = 0
        private set
    var sweeps = 0
        private set
    var pocGaps = 0
        private set

    private var vps: ByteArray? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var keyframe: GreyKeyframe? = null
    private var keyframeError = ""
    private var fedWidth = 0
    private var fedHeight = 0
    private var attempts = 0
    private var ausSeen = 0
    private var sweepStart = -1L
    private var t0 = 0L
    private var lastPoc = -1

    /** Nouvelle connexion : on repart d'une image clé. Les paramètres connus restent. */
    fun reset() {
        started = false
        clean = false
        cleanReason = ""
        showFrom = -1
        reconnect = null
        waiting = ""
        ausSeen = 0
        sweepStart = -1
        lastPoc = -1
    }

    /** Une image du flux. `push(numéro, octets)` reçoit ce qui va au décodeur, dans l'ordre. */
    fun feed(au: AccessUnit, nowMs: Long, push: (Long, ByteArray) -> Unit) {
        val firstOfConnection = ausSeen == 0
        ausSeen++
        val changed = noteParams(au)
        if (au.vclCount == 0 || formatChanged) return
        if (started && changed) {
            formatChanged = true
            return
        }
        val index: Long
        if (!started) {
            start(au, nowMs, push)
            if (!started || clean) return
            index = pushedTotal - 1
        } else {
            index = pushedTotal
            emit(push, au.toByteArray())
            trackPoc(au)
        }
        val sweepBegins = au.sps != null && au.refresh != false && !firstOfConnection
        if (sweepBegins) sweeps++
        if (clean) return
        if (au.irap) {
            release(index, "image clé du flux")
        } else if (sweepStart < 0) {
            if (sweepBegins) sweepStart = index
        } else if (sweepBegins || au.refresh == false) {
            release(index, "rafraîchissement complet")
        } else if (au.refresh == null && index - sweepStart >= BLIND_SWEEP_FRAMES) {
            release(index, "rafraîchissement supposé complet")
        }
        if (!clean && nowMs - t0 >= maxWaitMs && reconnect == null) {
            attempts++
            if (attempts >= REFRESH_ATTEMPTS) {
                release(index, "aucun rafraîchissement complet après $attempts essais")
            } else {
                reconnect = "aucun rafraîchissement en ${maxWaitMs / 1000} s"
            }
        }
    }

    private fun noteParams(au: AccessUnit): Boolean {
        var changed = false
        au.vps?.let { vps = it }
        au.sps?.let {
            if (!it.contentEquals(sps)) {
                changed = sps != null
                sps = it
                keyframe = null
                try {
                    val parsed = Hevc.parseSps(it)
                    width = parsed.width
                    height = parsed.height
                } catch (_: RuntimeException) {
                    width = 0
                    height = 0
                }
            }
        }
        au.pps?.let {
            if (!it.contentEquals(pps)) {
                changed = changed || pps != null
                pps = it
                keyframe = null
            }
        }
        return changed
    }

    private fun greyKeyframe(): GreyKeyframe? {
        val s = sps
        val p = pps
        if (keyframe == null && s != null && p != null) {
            try {
                keyframe = GreyKeyframe(s, p)
            } catch (e: RuntimeException) {
                keyframeError = e.message ?: e.javaClass.simpleName
            }
        }
        return keyframe
    }

    private fun pictureNumber(au: AccessUnit): Int? {
        val key = keyframe ?: return null
        val slice = au.firstVcl ?: return null
        return try {
            Hevc.peekSlice(slice, key.sps, key.pps).pocLsb
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun start(au: AccessUnit, nowMs: Long, push: (Long, ByteArray) -> Unit) {
        val v = vps
        val s = sps
        val p = pps
        if (v == null || s == null || p == null) {
            waiting = "VPS/SPS/PPS pas encore reçus"
            return
        }
        if (!au.startsPicture) {
            waiting = "image sans sa première tranche"
            return
        }
        if (fedWidth != 0 && (width != fedWidth || height != fedHeight)) {
            // Le décodeur est ouvert pour une autre taille.
            formatChanged = true
            return
        }
        val params = Hevc.START_CODE + v + Hevc.START_CODE + s + Hevc.START_CODE + p
        if (au.irap) {
            fedWidth = width
            fedHeight = height
            emit(push, if (au.sps != null) au.toByteArray() else params + au.toByteArray())
            started = true
            t0 = nowMs
            release(pushedTotal - 1, "image clé du flux")
            return
        }
        val key = greyKeyframe()
        if (key == null) {
            waiting = "image clé grise impossible : $keyframeError"
            return
        }
        val number = pictureNumber(au)
        if (number == null) {
            waiting = "tranche sans numéro d'image"
            return
        }
        fedWidth = width
        fedHeight = height
        emit(push, params + Hevc.START_CODE + key.before(number))
        emit(push, au.toByteArray())
        started = true
        clean = false
        sweepStart = -1
        t0 = nowMs
        lastPoc = number
        waiting = ""
    }

    private fun emit(push: (Long, ByteArray) -> Unit, data: ByteArray) {
        push(pushedTotal, data)
        pushedTotal++
    }

    private fun release(index: Long, reason: String) {
        clean = true
        cleanReason = reason
        attempts = 0
        showFrom = index
    }

    private fun trackPoc(au: AccessUnit) {
        if (!au.startsPicture) return
        val key = keyframe ?: return
        val number = pictureNumber(au) ?: return
        val modulo = 1 shl key.sps.log2MaxPocLsb
        if (lastPoc >= 0 && number != (lastPoc + 1) % modulo) pocGaps++
        lastPoc = number
    }

    companion object {
        /** Sans SEI 244 on ne voit pas la fin du balayage : on compte large. */
        const val BLIND_SWEEP_FRAMES = 30
        const val REFRESH_ATTEMPTS = 3
    }
}
