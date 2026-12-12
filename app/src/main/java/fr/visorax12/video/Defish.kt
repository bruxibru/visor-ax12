package fr.visorax12.video

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Le redressement d'objectif (« loupe » / defish) de l'O4 :
 * focale, coefficients d'objectif et recadrage.
 *
 * Un seul réglage, la force, de 0 (coupé) à 1, par pas de 0,1.
 * Pour chaque pixel de l'image affichée, `map` donne le pixel source à lire.
 * Le même calcul est fait par la puce graphique (VideoRenderer) ; cette version
 * sert de référence et se teste hors de la radio contre des valeurs de référence.
 */
object Defish {
    private val O4_K = doubleArrayOf(-0.35, -0.08, 0.02)
    private const val MAX_BORDER_CROP = 0.12
    private const val CROP_START = 0.30

    class Lens(
        val w: Double, val h: Double, val baseF: Double, val loupeF: Double,
        val k0: Double, val k1: Double, val k2: Double,
        val cx: Double, val cy: Double,
        val x0: Double, val y0: Double, val cw: Double, val ch: Double,
    ) {
        /** Pixel de sortie → pixel source (peut tomber hors de l'image). */
        fun map(ox: Double, oy: Double): Pair<Double, Double> {
            val u = x0 + (ox + 0.5) * (cw / w) - 0.5
            val v = y0 + (oy + 0.5) * (ch / h) - 0.5
            val xn = (u - cx) / loupeF
            val yn = (v - cy) / loupeF
            val r2 = xn * xn + yn * yn
            val radial = 1.0 + k0 * r2 + k1 * r2 * r2 + k2 * r2 * r2 * r2
            return Pair(cx + baseF * xn * radial, cy + baseF * yn * radial)
        }
    }

    fun clampStrength(value: Double): Double = max(0.0, min(1.0, (value * 10).roundToInt() / 10.0))

    /** 1 = pas de recadrage. Recadrage progressif seulement au-delà de 30 %. */
    fun keepFrac(strength: Double): Double {
        val s = clampStrength(strength)
        if (s <= CROP_START) return 1.0
        val t = (s - CROP_START) / (1.0 - CROP_START)
        return max(1.0 - MAX_BORDER_CROP, 1.0 - MAX_BORDER_CROP * t)
    }

    fun lens(strength: Double, width: Int, height: Int): Lens {
        val s = clampStrength(strength)
        val w = max(16, width)
        val h = max(16, height)
        val baseF = w * 0.70
        var x0 = 0
        var y0 = 0
        var cw = w
        var ch = h
        val kf = keepFrac(s)
        if (kf < 0.995) {
            // Arrondis de Python : à l'entier pair le plus proche (round), puis pair inférieur.
            cw = max(16, Math.rint(w * kf).toInt()) and 1.inv()
            ch = max(16, Math.rint(h * kf).toInt()) and 1.inv()
            x0 = max(0, (w - cw) / 2) and 1.inv()
            y0 = max(0, (h - ch) / 2) and 1.inv()
            if (x0 + cw > w) cw = (w - x0) and 1.inv()
            if (y0 + ch > h) ch = (h - y0) and 1.inv()
        }
        return Lens(
            w.toDouble(), h.toDouble(), baseF, baseF * (1.0 + 0.18 * s),
            O4_K[0] * s, O4_K[1] * s, O4_K[2] * s,
            (w - 1) / 2.0, (h - 1) / 2.0,
            x0.toDouble(), y0.toDouble(), cw.toDouble(), ch.toDouble(),
        )
    }
}
