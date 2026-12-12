package no.lionflow.app.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AccentColorTest {
    private fun luminance(c: Long): Double {
        fun ch(s: Int): Double { val v = ((c shr s) and 0xFF) / 255.0; return if (v <= 0.03928) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4) }
        return 0.2126 * ch(16) + 0.7152 * ch(8) + 0.0722 * ch(0)
    }

    @Test fun everySliderColourIsLight() {
        for (h in 0 until 360) {
            val a = AccentColor.fromHue(h)
            // Dark text (#0D0E10) on the colour stays well readable: a contrast of at least 7 (AAA).
            val contrast = (luminance(a.color) + 0.05) / (luminance(0xFF0D0E10) + 0.05)
            assertTrue("hue $h contrast $contrast", contrast >= 7)
            // The light theme's ink is dark enough to read on the light page.
            assertTrue("hue $h ink", luminance(a.inkLight) < 0.18)
            // The light theme's dark tone takes white text.
            assertTrue("hue $h dark tone", 1.05 / (luminance(a.colorLight) + 0.05) >= 4.8)
        }
    }

    @Test fun settings() {
        assertEquals(AccentColor.LIME.color, AccentColor.of("lime").color)
        assertEquals(AccentColor.LIME.color, AccentColor.of("nonsense").color)
        assertEquals("hue:200", AccentColor.setting(200))
        assertEquals("hue:10", AccentColor.setting(370))
        assertEquals(200, AccentColor.hueOf("hue:200"))
        assertEquals(213, AccentColor.hueOf("blue"))
        assertEquals(AccentColor.fromHue(200).color, AccentColor.of("hue:200").color)
        assertEquals(0xFFFF0000, AccentColor.hsl(0.0, 1.0, 0.5))
    }
}
