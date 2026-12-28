package no.lionflow.app.car.ui

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/** What the driver's display shows. Texts are ready to draw. */
class ClusterModel(
    /** Where the needle is: −1 to 0 = charge, 0 to 1 = eco, 1 to 2 = power. Null: not known now, the needle rests. */
    val place: Float?,
    /** "23", without the unit; null when not known. */
    val kw: String?,
    /** The range and its unit, and what it builds on ("Your driving"). */
    val range: String?, val unit: String, val rangeFrom: String,
    /** The battery (or the tank) in %. */
    val pct: Double?, val charging: Boolean = false,
    val clock: String = "",
    /** While navigating: when the car arrives and how far it is. */
    val arrival: String? = null,
    /** False for a car that can't charge itself as it slows down. */
    val regen: Boolean = true,
)

/**
 * The driver's display behind the steering wheel: a power gauge in the manner of the car's own dials (charge, eco and
 * power), with the range from the owner's own driving and the battery. One dial where there is room for one, two side by
 * side on a wide display. Always dark, as everything there.
 */
object ClusterPaint {
    private const val START = 135f      // full charge, at the bottom left
    private const val ZERO = 212f       // where charge meets eco
    private const val HARD = 328f       // where eco meets power
    private const val END = 405f        // full power, at the bottom right
    /** The middle of the lit ring, and of the words outside it, as a share of the dial. */
    private const val RING = 0.765f
    private const val WORDS = 0.918f

    private val CHARGE = 0xFF8BE04E.toInt()
    private val ECO = 0xFF4FC3FF.toInt()
    private val POWER = 0xFFFF8A3D.toInt()
    private val POWER_END = 0xFFFF4B4B.toInt()
    private val STEEL = 0xFF7FA6E0.toInt()
    private val WHITE = 0xFFF4F7FC.toInt()
    private val SOFT = 0xFFA9B6CB.toInt()

    /** The needle's angle for a place on the gauge. */
    fun angle(place: Float): Float = when {
        place < 0 -> ZERO + (ZERO - START) * max(-1f, place)
        place < 1 -> ZERO + (HARD - ZERO) * place
        else -> HARD + (END - HARD) * min(1f, place - 1)
    }

    private fun color(place: Float): Int = when {
        place < 0 -> CHARGE
        place < 1 -> ECO
        else -> Kit.mix(POWER, POWER_END, min(1f, place - 1))
    }

    /** [area] is the part of the display the car leaves free. */
    fun draw(c: Canvas, k: Kit, area: RectF, m: ClusterModel) {
        val w = area.width(); val h = area.height()
        if (w < 40f || h < 40f) return
        if (w / h >= 1.75f) wide(c, k, area, m) else one(c, k, area, m)
    }

    /** One dial: the power around, the range in the middle and the battery in the opening at the bottom. */
    private fun one(c: Canvas, k: Kit, a: RectF, m: ClusterModel) {
        val r = min(a.height() / 2f, a.width() / 2f) * 0.94f
        val cx = a.centerX(); val cy = a.centerY() + r * 0.02f
        horizon(c, k, a.left, cx - r, cy, true); horizon(c, k, a.right, cx + r, cy, false)
        power(c, k, cx, cy, r, m)
        range(c, k, cx, cy - r * 0.05f, r, m)
        m.kw?.let { center(c, k, plus(m) + it + " kW", cx, cy + r * 0.40f, r * 0.155f, color(m.place ?: 0f), Kit.bold) }
        battery(c, k, cx, cy, r, m)
        // The corners beside the dial are free when the display is a little wider than it is tall.
        if (a.width() > r * 2.35f && m.clock.isNotEmpty()) {
            val p = pen(k, r * 0.15f, SOFT, Kit.medium, Paint.Align.LEFT)
            c.drawText(m.clock, a.left + r * 0.04f, a.top + r * 0.2f, p)
        }
    }

    /** Two dials, as the car's own: the power to the left; the range and the battery to the right. */
    private fun wide(c: Canvas, k: Kit, a: RectF, m: ClusterModel) {
        val r = min(a.height() / 2f * 0.94f, a.width() / 4f * 0.94f)
        val cy = a.centerY() + r * 0.02f
        val gap = min(a.width() / 4f, r * 1.62f)
        val lx = a.centerX() - gap; val rx = a.centerX() + gap
        horizon(c, k, a.left, lx - r, cy, true); horizon(c, k, a.right, rx + r, cy, false)
        if (rx - lx > 2.2f * r) c.drawLine(lx + r, cy, rx - r, cy, line(Kit.alpha(STEEL, 0.55f), max(1f, r * 0.012f)))
        power(c, k, lx, cy, r, m)
        val tint = color(m.place ?: 0f)
        center(c, k, m.kw?.let { plus(m) + it } ?: "–", lx, cy + r * 0.14f, r * 0.56f, WHITE, Kit.bold)
        center(c, k, "kW", lx, cy + r * 0.38f, r * 0.17f, if (m.kw != null) tint else SOFT, Kit.bold)

        // The battery as a whole ring around the range.
        rim(c, rx, cy, r)
        val pct = m.pct
        val rr = r * RING; val rw = r * 0.15f
        val oval = RectF(rx - rr, cy - rr, rx + rr, cy + rr)
        c.drawArc(oval, START, END - START, false, butt(Kit.alpha(STEEL, 0.20f), rw))
        if (pct != null) {
            val col = if (pct < 20) k.level(pct) else k.pal.accent
            glow(c, oval, START, ((END - START) * pct / 100).toFloat(), col, rw)
        }
        for (i in 1..3) notch(c, rx, cy, rr - rw / 2, rr + rw / 2, START + (END - START) * i / 4f, r)
        range(c, k, rx, cy - r * 0.02f, r, m)
        pct?.let { center(c, k, (if (m.charging) "⚡ " else "") + "${it.toInt()} %", rx, cy + r * 0.80f, r * 0.22f, if (it < 20) k.level(it) else WHITE, Kit.bold) }

        val mid = rx - lx - 2 * r
        if (mid > r * 0.5f) {
            if (m.clock.isNotEmpty()) center(c, k, m.clock, a.centerX(), cy - r * 0.62f, min(r * 0.26f, mid * 0.3f), WHITE, Kit.medium)
            m.arrival?.let { val p = pen(k, r * 0.14f, SOFT, Kit.medium); c.drawText(k.fit(it, p, mid * 0.95f, 0.7f), a.centerX(), cy + r * 0.7f, p) }
        }
    }

    /** Energy that comes back is shown with a plus. */
    private fun plus(m: ClusterModel) = if (m.place != null && m.place < 0 && m.kw != "0") "+" else ""

    // ---------------- the parts ----------------

    private fun range(c: Canvas, k: Kit, cx: Float, cy: Float, r: Float, m: ClusterModel) {
        val room = r * 1.10f
        val n = pen(k, r * 0.50f, WHITE, Kit.bold, Paint.Align.LEFT); val s = m.range ?: "–"
        val u = pen(k, r * 0.18f, SOFT, Kit.medium, Paint.Align.LEFT)
        val g = r * 0.05f
        var w = n.measureText(s) + g + u.measureText(m.unit)
        if (w > room) { val f = room / w; n.textSize *= f; u.textSize *= f; w = room }
        val x = cx - w / 2f; val y = cy + n.textSize * 0.355f
        c.drawText(s, x, y, n)
        c.drawText(m.unit, x + n.measureText(s) + g, y, u)
        val l = pen(k, r * 0.125f, SOFT, Kit.medium)
        c.drawText(k.fit(m.rangeFrom, l, room * 0.92f, 0.72f), cx, cy - r * 0.29f, l)
    }

    /** The battery in the opening at the bottom of the dial: ten small blocks along the ring, and the % above them. */
    private fun battery(c: Canvas, k: Kit, cx: Float, cy: Float, r: Float, m: ClusterModel) {
        val pct = m.pct ?: return
        val col = if (pct < 20) k.level(pct) else k.pal.accent
        val rr = r * RING
        val oval = RectF(cx - rr, cy - rr, cx + rr, cy + rr)
        val from = 126f; val step = (from - 54f) / 10f
        for (i in 0 until 10) {
            val full = ((pct - i * 10) / 10.0).coerceIn(0.0, 1.0).toFloat()
            val at = from - i * step - 0.8f; val len = step - 1.6f
            c.drawArc(oval, at, -len, false, butt(Kit.alpha(STEEL, 0.22f), r * 0.10f))
            if (full > 0.05f) c.drawArc(oval, at, -len * full, false, butt(col, r * 0.10f))
        }
        center(c, k, (if (m.charging) "⚡ " else "") + "${pct.toInt()} %", cx, cy + r * 0.630f, r * 0.17f, if (pct < 20) col else WHITE, Kit.bold)
    }

    /** The gauge: a dim ring in three parts, lit from where charge meets eco to the needle. */
    private fun power(c: Canvas, k: Kit, cx: Float, cy: Float, r: Float, m: ClusterModel) {
        rim(c, cx, cy, r)
        val rr = r * RING; val rw = r * 0.15f
        val oval = RectF(cx - rr, cy - rr, cx + rr, cy + rr)
        val place = m.place ?: 0f
        val now = angle(place); val tint = color(place)
        val gap = 1.3f
        c.drawArc(oval, START, ZERO - START - gap, false, butt(Kit.alpha(if (m.regen) CHARGE else STEEL, if (place < 0) 0.24f else 0.15f), rw))
        c.drawArc(oval, ZERO + gap, HARD - ZERO - 2 * gap, false, butt(Kit.alpha(ECO, if (place >= 0 && place < 1) 0.24f else 0.15f), rw))
        c.drawArc(oval, HARD + gap, END - HARD - gap, false, butt(Kit.alpha(POWER, if (place >= 1) 0.28f else 0.15f), rw))

        if (m.place != null) {
            // The light from the middle to the needle.
            val half = 7f
            val beam = Path()
            fun x(a: Float, d: Float) = cx + d * cos(a * PI / 180).toFloat()
            fun y(a: Float, d: Float) = cy + d * sin(a * PI / 180).toFloat()
            val inner = r * 0.60f; val outer = r * 0.99f
            beam.moveTo(x(now - half * 0.5f, inner), y(now - half * 0.5f, inner))
            beam.lineTo(x(now - half, outer), y(now - half, outer)); beam.lineTo(x(now, outer * 1.005f), y(now, outer * 1.005f)); beam.lineTo(x(now + half, outer), y(now + half, outer))
            beam.lineTo(x(now + half * 0.5f, inner), y(now + half * 0.5f, inner)); beam.close()
            c.drawPath(beam, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(cx, cy, outer, intArrayOf(Kit.alpha(tint, 0f), Kit.alpha(tint, 0f), Kit.alpha(tint, 0.50f)), floatArrayOf(0f, 0.6f, 1f), Shader.TileMode.CLAMP)
            })

            if (place < 0) glow(c, oval, ZERO - gap, now - ZERO + gap, CHARGE, rw)
            else {
                glow(c, oval, ZERO + gap, min(now, HARD - gap) - ZERO - gap, ECO, rw)
                if (place > 1) glow(c, oval, HARD + gap, now - HARD - gap, tint, rw)
            }
            // The needle itself, across the ring.
            val np = line(WHITE, max(2f, r * 0.030f))
            c.drawLine(x(now, r * 0.665f), y(now, r * 0.665f), x(now, r * 0.85f), y(now, r * 0.85f), np)
        }
        label(c, k, "CHARGE", cx, cy, r * WORDS, (START + ZERO) / 2f, r * 0.100f, if (!m.regen) 0f else if (m.place != null && place < -0.02f) 1f else 0.55f, CHARGE)
        label(c, k, "ECO", cx, cy, r * WORDS, 270f, r * 0.100f, if (m.place != null && place >= -0.02f && place < 1) 1f else 0.55f, ECO)
        label(c, k, "POWER", cx, cy, r * WORDS, (HARD + END) / 2f, r * 0.100f, if (m.place != null && place >= 1) 1f else 0.55f, POWER)
    }

    /** A lit part of a ring: a soft light around it and stronger towards its end. */
    private fun glow(c: Canvas, oval: RectF, from: Float, sweep: Float, color: Int, width: Float) {
        if (abs(sweep) < 0.6f) return
        c.drawArc(oval, from, sweep, false, butt(Kit.alpha(color, 0.10f), width * 1.9f))
        c.drawArc(oval, from, sweep, false, butt(Kit.alpha(color, 0.16f), width * 1.4f))
        // From half as strong where it starts to full strength at its end, whichever way it goes.
        val part = abs(sweep) / 360f; val dim = Kit.mix(0xFF0B1220.toInt(), color, 0.45f)
        val first = min(from, from + sweep)
        c.drawArc(oval, from, sweep, false, butt(color, width).apply {
            shader = SweepGradient(oval.centerX(), oval.centerY(),
                if (sweep > 0) intArrayOf(dim, color, color, dim) else intArrayOf(color, dim, dim, color), floatArrayOf(0f, part, min(1f, part + 0.05f), 1f))
                .apply { setLocalMatrix(Matrix().apply { setRotate(first, oval.centerX(), oval.centerY()) }) }
        })
    }

    /** The thin circle around a dial, brighter at the top and the bottom, with a mark at every eighth. */
    private fun rim(c: Canvas, cx: Float, cy: Float, r: Float) {
        c.drawCircle(cx, cy, r, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(cx, cy, r, intArrayOf(0xFF16233C.toInt(), 0xFF0B1220.toInt(), 0xFF070B14.toInt()), floatArrayOf(0f, 0.62f, 1f), Shader.TileMode.CLAMP)
        })
        val p = line(0, max(1.5f, r * 0.014f))
        p.color = WHITE
        p.shader = LinearGradient(cx, cy - r, cx, cy + r, intArrayOf(Kit.alpha(STEEL, 0.95f), Kit.alpha(STEEL, 0.30f), Kit.alpha(STEEL, 0.75f)), floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        c.drawCircle(cx, cy, r, p)
        c.drawCircle(cx, cy, r * 0.665f, line(Kit.alpha(STEEL, 0.16f), max(1f, r * 0.008f)))
    }

    private fun notch(c: Canvas, cx: Float, cy: Float, from: Float, to: Float, at: Float, r: Float) {
        val x = cos(at * PI / 180).toFloat(); val y = sin(at * PI / 180).toFloat()
        c.drawLine(cx + from * x, cy + from * y, cx + to * x, cy + to * y, line(0xFF0B1220.toInt(), r * 0.022f))
    }

    /** The line that runs out from a dial and fades away, as on the car's own dials. */
    private fun horizon(c: Canvas, k: Kit, edge: Float, dial: Float, y: Float, left: Boolean) {
        if (abs(edge - dial) < 6f || (left && edge > dial) || (!left && edge < dial)) return
        c.drawRect(min(edge, dial), y - max(1f, 0.25f * k.u), max(edge, dial), y + max(1f, 0.25f * k.u), Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(edge, 0f, dial, 0f, Kit.alpha(STEEL, 0f), Kit.alpha(STEEL, 0.8f), Shader.TileMode.CLAMP)
        })
    }

    /** Small capitals along the ring, each letter turned to follow it. */
    private fun label(c: Canvas, k: Kit, s: String, cx: Float, cy: Float, r: Float, at: Float, size: Float, strength: Float, color: Int) {
        if (strength <= 0f) return
        val p = pen(k, size, Kit.alpha(Kit.mix(color, WHITE, 0.35f), strength), Kit.bold)
        val air = size * 0.16f
        val widths = s.map { p.measureText(it.toString()) + air }
        val deg = (180 / PI / r).toFloat()
        var a = at - widths.sum() * deg / 2f
        for ((i, ch) in s.withIndex()) {
            val mid = a + widths[i] * deg / 2f
            c.save(); c.rotate(mid + 90f, cx, cy)
            c.drawText(ch.toString(), cx, cy - r + size * 0.34f, p)
            c.restore()
            a += widths[i] * deg
        }
    }

    private fun pen(k: Kit, size: Float, color: Int, face: android.graphics.Typeface, align: Paint.Align = Paint.Align.CENTER) =
        k.text(1f, color, face, align).apply { textSize = size }
    private fun center(c: Canvas, k: Kit, s: String, x: Float, y: Float, size: Float, color: Int, face: android.graphics.Typeface) = c.drawText(s, x, y, pen(k, size, color, face))
    private fun line(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; this.color = color; strokeWidth = width; strokeCap = Paint.Cap.ROUND }
    private fun butt(color: Int, width: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; this.color = color; strokeWidth = width; strokeCap = Paint.Cap.BUTT }
}
