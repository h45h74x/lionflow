package no.lionflow.app.model

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The accent colour chosen in Settings, as ARGB numbers for every place it is used (phone, watch, Android Auto).
 *
 * The setting is "lime" (LionFlow's own) or one of the older named colours, or "hue:N" from the colour slider:
 * N is 0–359 around the colour wheel. Slider colours are always light, so dark text on them stays readable.
 * The same sums are done in iOS/Core/AccentColor.swift: keep the two alike.
 */
class AccentColor(
    /** The colour itself: buttons, fills, and the accent on the dark theme. */
    val color: Long,
    /** Darker forms for text and meters on the light theme. */
    val inkLight: Long, val meterLight: Long,
    /** The soft "all good" colours on the dark and the light theme. */
    val okBgDark: Long, val okLineDark: Long, val okTextDark: Long,
    val okBgLight: Long, val okLineLight: Long, val okTextLight: Long,
    /** The colour on the light theme: the same colour in a dark tone, with white text on it. */
    val colorLight: Long = darkTone(80),
) {
    private fun withLight(c: Long) = AccentColor(color, inkLight, meterLight, okBgDark, okLineDark, okTextDark, okBgLight, okLineLight, okTextLight, c)

    companion object {
        val LIME = AccentColor(0xFFC6F36B, 0xFF3F6600, 0xFF558F00, 0xFF1A1E12, 0xFF2F3A1A, 0xFFE4F7C2, 0xFFEEF5D8, 0xFFD0E39C, 0xFF2A4300)
        private val NAMED = mapOf(
            "lime" to LIME,
            "blue" to AccentColor(0xFF7DB7FF, 0xFF1F5FBF, 0xFF2B6FD6, 0xFF121A26, 0xFF1E2C40, 0xFFD6E6FF, 0xFFE3EEFC, 0xFFB9D3F7, 0xFF123A73),
            "teal" to AccentColor(0xFF5EEAD4, 0xFF0F6E62, 0xFF13897A, 0xFF0F1F1D, 0xFF1B3833, 0xFFCFF7F0, 0xFFDDF6F2, 0xFFA9E6DC, 0xFF0B4A42),
            "violet" to AccentColor(0xFFB9A6FF, 0xFF5A3FC0, 0xFF6A4FD6, 0xFF19162A, 0xFF2B2547, 0xFFE5DEFF, 0xFFECE7FD, 0xFFCFC4F7, 0xFF35237A),
            "pink" to AccentColor(0xFFFF8FC7, 0xFFA3245F, 0xFFC2367A, 0xFF24141C, 0xFF3D2230, 0xFFFFD9EC, 0xFFFCE6F1, 0xFFF2BFD9, 0xFF6B1840),
        )
        /** Where the older named colours sit on the slider. */
        private val NAMED_HUE = mapOf("lime" to 80, "blue" to 213, "teal" to 171, "violet" to 253, "pink" to 330)

        /** The colours for a setting; anything not understood is lime. */
        fun of(setting: String?): AccentColor {
            NAMED[setting ?: "lime"]?.let { return it.withLight(darkTone(NAMED_HUE[setting ?: "lime"] ?: 80)) }
            return hue(setting)?.let { fromHue(it) } ?: LIME
        }

        /**
         * A dark tone of the colour at this point of the wheel, dark enough for white text on it (contrast 4.8 or more).
         * Yellow and green look brighter than blue at the same lightness, so the lightness is lowered until it is.
         */
        fun darkTone(h: Int): Long {
            for (step in 0..25) {
                val c = hsl(h.toDouble(), 0.85, 0.40 - step * 0.01)
                if (1.05 / (luminance(c) + 0.05) >= 4.8) return c
            }
            return hsl(h.toDouble(), 0.85, 0.15)
        }

        /** Relative luminance (WCAG) of an ARGB colour. */
        fun luminance(c: Long): Double {
            fun ch(s: Int): Double { val v = ((c shr s) and 0xFF) / 255.0; return if (v <= 0.03928) v / 12.92 else Math.pow((v + 0.055) / 1.055, 2.4) }
            return 0.2126 * ch(16) + 0.7152 * ch(8) + 0.0722 * ch(0)
        }

        /** The slider position (0–359) for a setting. */
        fun hueOf(setting: String?): Int = hue(setting) ?: NAMED_HUE[setting] ?: 80

        fun setting(hue: Int): String = "hue:${((hue % 360) + 360) % 360}"

        private fun hue(setting: String?): Int? =
            setting?.takeIf { it.startsWith("hue:") }?.removePrefix("hue:")?.toIntOrNull()?.let { ((it % 360) + 360) % 360 }

        /** A light colour at this point of the wheel, with its darker and softer forms. */
        fun fromHue(h: Int): AccentColor {
            val hd = h.toDouble()
            // Blue and violet look darker than yellow and green at the same strength: make them paler, so all stay light.
            val bluish = maxOf(0.0, 1 - abs(hd - 240) / 60)
            val light = 0.72 + 0.06 * bluish
            return AccentColor(
                color = hsl(hd, 0.92 - 0.12 * bluish, light),
                inkLight = hsl(hd, 0.95, 0.24), meterLight = hsl(hd, 0.85, 0.32),
                okBgDark = hsl(hd, 0.25, 0.09), okLineDark = hsl(hd, 0.30, 0.16), okTextDark = hsl(hd, 0.80, 0.90),
                okBgLight = hsl(hd, 0.60, 0.92), okLineLight = hsl(hd, 0.55, 0.78), okTextLight = hsl(hd, 0.85, 0.15),
                colorLight = darkTone(h),
            )
        }

        /** Hue in degrees, saturation and lightness 0–1, to an opaque ARGB number. */
        fun hsl(h: Double, s: Double, l: Double): Long {
            val c = (1 - abs(2 * l - 1)) * s
            val hp = (h % 360) / 60
            val x = c * (1 - abs(hp % 2 - 1))
            val (r, g, b) = when (hp.toInt()) {
                0 -> Triple(c, x, 0.0); 1 -> Triple(x, c, 0.0); 2 -> Triple(0.0, c, x)
                3 -> Triple(0.0, x, c); 4 -> Triple(x, 0.0, c); else -> Triple(c, 0.0, x)
            }
            val m = l - c / 2
            fun ch(v: Double) = ((v + m) * 255).roundToInt().coerceIn(0, 255).toLong()
            return (0xFFL shl 24) or (ch(r) shl 16) or (ch(g) shl 8) or ch(b)
        }
    }
}
