package fr.visorax12

import android.content.SharedPreferences

/**
 * Les réglages d'image, avec leurs plages et leurs pas. Gardés d'un lancement à
 * l'autre. Lus à chaque image par la puce graphique.
 */
class ImageSettings(private val store: SharedPreferences) {
    /** Un réglage : valeur = min + cran × pas. */
    class Knob(val key: String, val label: String, val min: Float, val step: Float, val steps: Int, val neutral: Int, val digits: Int)

    @Volatile var defish = 0f
        private set
    @Volatile var midDetail = 0f
        private set
    @Volatile var saturation = 1f
        private set
    @Volatile var contrast = 1f
        private set

    /** Débruitage temporel, un interrupteur : oui ou non. */
    @Volatile var denoise = false
        private set

    fun setDenoise(on: Boolean) {
        denoise = on
        store.edit().putBoolean("denoise", on).apply()
    }

    private val notches = HashMap<String, Int>()

    init {
        denoise = store.getBoolean("denoise", false)
        for (knob in KNOBS) apply(knob, store.getInt(knob.key, knob.neutral))
    }

    fun notch(knob: Knob): Int = notches[knob.key] ?: knob.neutral

    fun value(knob: Knob): Float = knob.min + notch(knob) * knob.step

    fun text(knob: Knob): String = "%s  %.${knob.digits}f".format(knob.label, value(knob))

    fun set(knob: Knob, notch: Int) {
        apply(knob, notch)
        store.edit().putInt(knob.key, notch(knob)).apply()
    }

    fun reset() {
        for (knob in KNOBS) set(knob, knob.neutral)
        setDenoise(false)
    }

    private fun apply(knob: Knob, notch: Int) {
        val n = notch.coerceIn(0, knob.steps)
        notches[knob.key] = n
        val v = knob.min + n * knob.step
        when (knob.key) {
            DEFISH.key -> defish = v
            MID.key -> midDetail = v
            SATURATION.key -> saturation = v
            CONTRAST.key -> contrast = v
        }
    }

    companion object {
        val DEFISH = Knob("defish", "Defish", 0f, 0.1f, 10, 0, 1)
        val MID = Knob("mid", "Mid detail", 0f, 5f, 16, 0, 0)
        val SATURATION = Knob("saturation", "Saturation", 0f, 0.1f, 20, 10, 1)
        val CONTRAST = Knob("contrast", "Contraste", 0.5f, 0.1f, 15, 5, 1)
        val KNOBS = listOf(DEFISH, MID, SATURATION, CONTRAST)
    }
}
