package fr.visorax12.video

import org.junit.Assert.assertEquals
import org.junit.Test

/** Les valeurs attendues ont été calculées à part, avec le même modèle d'objectif. */
class DefishTest {
    private fun check(lens: Defish.Lens, ox: Double, oy: Double, sx: Double, sy: Double) {
        val (x, y) = lens.map(ox, oy)
        assertEquals(sx, x, 0.001)
        assertEquals(sy, y, 0.001)
    }

    @Test
    fun cropMatchesTheReference() {
        val a = Defish.lens(0.4, 1920, 1080)
        assertEquals(listOf(16.0, 10.0, 1886.0, 1060.0), listOf(a.x0, a.y0, a.cw, a.ch))
        val b = Defish.lens(1.0, 1920, 1080)
        assertEquals(listOf(114.0, 64.0, 1690.0, 950.0), listOf(b.x0, b.y0, b.cw, b.ch))
        val c = Defish.lens(0.7, 1832, 1032)
        assertEquals(listOf(62.0, 36.0, 1706.0, 960.0), listOf(c.x0, c.y0, c.cw, c.ch))
        val none = Defish.lens(0.2, 1920, 1080)
        assertEquals(listOf(0.0, 0.0, 1920.0, 1080.0), listOf(none.x0, none.y0, none.cw, none.ch))
    }

    @Test
    fun mapMatchesTheReference() {
        val a = Defish.lens(0.4, 1920, 1080)
        check(a, 0.0, 0.0, 156.5406, 88.8689)
        check(a, 959.5, 539.5, 958.5672, 539.5)
        check(a, 1919.0, 0.0, 1761.026, 88.7178)
        check(a, 300.0, 900.0, 377.8029, 856.719)
        check(a, 1500.0, 200.0, 1440.235, 237.2195)
        val b = Defish.lens(1.0, 1920, 1080)
        check(b, 0.0, 0.0, 344.0457, 193.3559)
        check(b, 959.5, 539.5, 958.6525, 538.6525)
        check(b, 1919.0, 0.0, 1573.884, 193.1386)
        check(b, 300.0, 900.0, 497.89, 790.4348)
        val c = Defish.lens(0.7, 1832, 1032)
        check(c, 0.0, 0.0, 250.7856, 142.0485)
        check(c, 1831.0, 0.0, 1579.0125, 141.8482)
        check(c, 1500.0, 200.0, 1375.5235, 266.9971)
    }

    @Test
    fun strengthIsSteppedAndBounded() {
        assertEquals(0.4, Defish.clampStrength(0.44), 1e-9)
        assertEquals(1.0, Defish.clampStrength(3.0), 1e-9)
        assertEquals(0.0, Defish.clampStrength(-1.0), 1e-9)
    }
}
