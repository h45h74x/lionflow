package no.lionflow.app.car.ui

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Bitmap
import android.graphics.LinearGradient
import android.graphics.Path
import android.graphics.Shader
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * The start screen: the car's photo over the whole screen (if chosen), the car's name and the time at the top, the
 * battery in large type on the left, the speed on the right, and the tiles along the bottom.
 */
class HomeModel(
    val title: String,
    val status: String,
    val statusTone: Int,
    /** Null until the car's status has come. */
    val gauge: Gauge?,
    val waiting: String,
    val tiles: List<Tile>,
    /** The speed in large type on the right (null: not shown). */
    val speed: Speed? = null,
    /** The photo of the car from the phone app, as the background (null: none, or not shown). */
    val photo: android.graphics.Bitmap? = null,
    /** The time, at the top right (null: not shown). */
    val clock: String? = null,
) {
    /** [value] in whole km/h or mph (null: not known yet); [top] is the top of the scale (kept for other layouts). */
    class Speed(val value: Int?, val unit: String, val top: Float)
    class Gauge(
        /** Battery (or fuel) level, 0–100. */
        val pct: Double?,
        val range: String,
        val lines: List<Line>,
        /** A car that only burns fuel: a pump in front of the range instead of a battery. */
        val fuel: Boolean = false,
    )
    class Line(val icon: Int, val text: String, val tone: Int)
    class Tile(val key: String, val title: String, val sub: String, val icon: Int, val primary: Boolean = false)
}

object HomePaint {
    /** Key of the battery (tapping it opens the car's details). */
    const val GAUGE = "gauge"
    /** Key of the part of the photo between the battery and the speed (opens the car's details too). */
    const val PHOTO = "photo"

    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val BLACK = 0xFF000000.toInt()

    /** The photo made ready for one screen size: filling it, shaded, and a blurred copy for behind the tiles. */
    private class Backdrop(val photo: Bitmap, val w: Int, val h: Int, val full: Bitmap, val blur: Bitmap)

    /** Made once per photo and screen size: the screen is redrawn every second. */
    @Volatile private var cache: Backdrop? = null

    private fun backdrop(photo: Bitmap, w: Int, h: Int): Backdrop? {
        cache?.let { if (it.photo === photo && it.w == w && it.h == h) return it }
        if (w <= 0 || h <= 0 || photo.width <= 0 || photo.height <= 0) return null
        val full = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(full)
        // The middle of the photo, filling the screen.
        val cover = max(w.toFloat() / photo.width, h.toFloat() / photo.height)
        val sw = w / cover; val sh = h / cover
        val sx = (photo.width - sw) / 2f; val sy = (photo.height - sh) / 2f
        c.drawBitmap(photo, android.graphics.Rect(sx.toInt(), sy.toInt(), (sx + sw).toInt(), (sy + sh).toInt()), RectF(0f, 0f, w.toFloat(), h.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
        val p = Paint()
        // Clear in the middle, smoothly darker towards the bottom (where the tiles are), a little darker at the top
        // (the name and the time) and at the sides (the battery and the speed).
        p.shader = LinearGradient(0f, 0f, 0f, h.toFloat(),
            intArrayOf(Kit.alpha(BLACK, 0.55f), Kit.alpha(BLACK, 0.12f), Kit.alpha(BLACK, 0f), Kit.alpha(BLACK, 0.4f), Kit.alpha(BLACK, 0.86f)),
            floatArrayOf(0f, 0.24f, 0.42f, 0.7f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        p.shader = LinearGradient(0f, 0f, w.toFloat(), 0f,
            intArrayOf(Kit.alpha(BLACK, 0.5f), Kit.alpha(BLACK, 0f), Kit.alpha(BLACK, 0f), Kit.alpha(BLACK, 0.4f)),
            floatArrayOf(0f, 0.38f, 0.72f, 1f), Shader.TileMode.CLAMP)
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        // The blur: shrunk to a 27th in steps and back up to a 9th, drawn stretched with smoothing.
        var b = full
        repeat(3) { b = Bitmap.createScaledBitmap(b, max(1, b.width / 3), max(1, b.height / 3), true) }
        b = Bitmap.createScaledBitmap(b, b.width * 3, b.height * 3, true)
        return Backdrop(photo, w, h, full, b).also { cache = it }
    }

    /** The colours on top of the photo: always light text, whatever the theme. */
    private fun onPhoto(pal: Palette): Palette = if (pal.dark) pal else Palette.DARK.let { d ->
        val a = Kit.mix(pal.accent, WHITE, 0.45f)
        Palette(true, d.bg, d.card, d.raised, d.line, d.text, Kit.alpha(WHITE, 0.78f), a, a, d.onAccent, d.orange, d.red, d.driven)
    }

    fun draw(c: Canvas, k0: Kit, m: HomeModel, pressed: String?, hits: MutableList<Hit>) {
        // The photo fills the part of the screen that shows (not what a media card beside it covers).
        val screen = RectF(k0.st.header.left, 0f, k0.st.header.right, k0.st.height.toFloat())
        val bd = m.photo?.let { backdrop(it, screen.width().toInt(), screen.height().toInt()) }
        val k = if (bd != null && !k0.pal.dark) k0.with(onPhoto(k0.pal)) else k0
        val u = k.u; val pal = k.pal
        c.drawColor(pal.bg)
        if (bd != null) c.drawBitmap(bd.full, null, screen, Paint(Paint.FILTER_BITMAP_FLAG))
        val shadow = bd != null
        drawHeader(c, k, m, shadow)

        val body = k.st.body
        if (body.width() < 20f * u || body.height() < 20f * u) return
        val gap = 2.2f * u

        // The tiles along the bottom: one row on a wide screen, two or three on narrower ones, and fewer tiles
        // when even three rows have no room for all of them.
        val maxCols = max(1, ((body.width() + gap) / (38f * u + gap)).toInt())
        var n = m.tiles.size
        var rows = if (n == 0) 0 else min(3, (n + maxCols - 1) / maxCols)
        n = min(n, rows * maxCols)
        val heroMin = 34f * u
        fun rowH(r: Int) = ((body.height() - heroMin - gap * r) / r).coerceAtMost(if (r == 1) 25f * u else 22f * u)
        while (rows > 1 && rowH(rows) < 15f * u) { rows--; n = min(n, rows * maxCols) }
        val th = if (rows > 0) rowH(rows).coerceAtLeast(12f * u) else 0f
        val tilesTop = body.bottom - rows * th - max(0, rows - 1) * gap
        if (rows > 0) {
            var i = 0
            for (r in 0 until rows) {
                val inRow = (n - i + (rows - r) - 1) / (rows - r)
                val tw = (body.width() - gap * (inRow - 1)) / inRow
                val y = tilesTop + r * (th + gap)
                for (j in 0 until inRow) {
                    val t = m.tiles[i++]
                    val x = body.left + j * (tw + gap)
                    val rect = RectF(x, y, x + tw, y + th)
                    drawTile(c, k, rect, t, pressed == t.key, bd, screen)
                    hits += Hit(rect, t.key)
                }
            }
        }

        val hero = RectF(body.left, body.top, body.right, (if (rows > 0) tilesTop - gap else body.bottom))
        if (hero.height() < 10f * u) return
        // The type size of the battery and the speed: large, as much as the space allows.
        val big = (hero.height() * 0.42f).coerceIn(9f * u, 27f * u).coerceAtMost(hero.width() * 0.17f)
        val sp = m.speed
        val speedW = if (sp != null) speedWidth(k, big) else 0f
        // With a photo some of it stays free between the battery and the speed: tapping it opens the car's details.
        val leftMax = hero.right - (if (sp != null) speedW + 4f * u else 0f) - (if (bd != null) 8f * u else 0f)
        val gaugeRight = drawBattery(c, k, RectF(hero.left + 0.6f * u, hero.top, leftMax, hero.bottom), m, big, shadow)
        hits += Hit(RectF(hero.left, hero.top, gaugeRight, hero.bottom), GAUGE)
        if (sp != null) drawSpeed(c, k, RectF(hero.right - speedW, hero.top, hero.right - 0.6f * u, hero.bottom), sp, big, shadow)
        if (bd != null) {
            val r = RectF(gaugeRight + 1f * u, hero.top, (if (sp != null) hero.right - speedW - 1f * u else hero.right), hero.bottom)
            if (r.width() > 4f * u) hits += Hit(r, PHOTO)
        }
    }

    private fun shadowed(p: Paint, k: Kit, on: Boolean): Paint {
        if (on) p.setShadowLayer(1.2f * k.u, 0f, 0.25f * k.u, Kit.alpha(BLACK, 0.55f))
        return p
    }

    /** The car's name with a dot in the colour of how fresh the status is, the line under it, and the time at the right. */
    private fun drawHeader(c: Canvas, k: Kit, m: HomeModel, shadow: Boolean) {
        val u = k.u; val pal = k.pal
        val h = k.st.header
        val cy = h.centerY()
        val x = h.left + 3.2f * u
        var right = k.st.titleRight
        m.clock?.let { t ->
            // Kept well clear of the car's own buttons, which can be a little wider than reserved for them.
            val cr = right - h.height() * 0.8f
            val cp = shadowed(k.text(0f, pal.text, Kit.bold, Paint.Align.RIGHT).apply { textSize = min(h.height() * 0.6f, 9.5f * u) }, k, shadow)
            val w = cp.measureText(t)
            if (cr - x > w + 24f * u) {
                c.drawText(t, cr, k.mid(cp, cy), cp)
                right = cr - w - 4f * u
            }
        }
        val room = right - x
        if (room <= 6f * u) return
        val sub = m.status.takeIf { it.isNotBlank() }
        val tp = shadowed(k.text(if (sub != null) 6.2f else 6.6f, pal.text, Kit.bold), k, shadow)
        val title = k.fit(m.title, tp, room, 0.72f)
        if (sub == null) { c.drawText(title, x, k.mid(tp, cy), tp); return }
        c.drawText(title, x, cy + 0.4f * u, tp)
        val dot = 1.1f * u
        val tone = if (m.statusTone == Tone.MUTED) pal.accent else k.tone(m.statusTone)
        val sy = cy + 5.4f * u
        c.drawCircle(x + dot, sy - 1.25f * u, dot, k.fill(tone))
        val sp = shadowed(k.text(3.6f, Kit.alpha(pal.text, 0.86f), Kit.medium), k, shadow)
        c.drawText(k.ellipsize(sub, sp, room - dot * 2 - 1.8f * u), x + dot * 2 + 1.8f * u, sy, sp)
    }

    private fun speedWidth(k: Kit, big: Float): Float {
        val p = k.text(0f, k.pal.text, Kit.bold).apply { textSize = big * 1.05f }
        return p.measureText("188")
    }

    /** The speed in large type, right-aligned, with the unit under it. */
    private fun drawSpeed(c: Canvas, k: Kit, r: RectF, sp: HomeModel.Speed, big: Float, shadow: Boolean) {
        val pal = k.pal
        val np = shadowed(k.text(0f, pal.text, Kit.bold, Paint.Align.CENTER).apply { textSize = big * 1.05f }, k, shadow)
        val up = shadowed(k.text(0f, pal.text, Kit.bold, Paint.Align.CENTER).apply { textSize = big * 0.3f }, k, shadow)
        val cap = np.textSize * 0.72f
        val block = cap + big * 0.2f + up.textSize * 0.72f
        val top = r.centerY() - block / 2f
        val cx = r.right - k.text(0f, 0, Kit.bold).apply { textSize = big * 1.05f }.measureText("188") / 2f
        c.drawText(sp.value?.toString() ?: "–", cx, top + cap, np)
        c.drawText(sp.unit, cx, top + block, up)
    }

    /** The battery: the level in large type, a bar under it, the range, and what the car is doing in one row. Returns its right edge. */
    private fun drawBattery(c: Canvas, k: Kit, r: RectF, m: HomeModel, big0: Float, shadow: Boolean): Float {
        val u = k.u; val pal = k.pal
        val g = m.gauge
        if (g == null) {
            val box = RectF(r.left, r.top, min(r.right, r.left + max(60f * u, r.width() * 0.5f)), r.bottom)
            k.message(c, box, m.waiting)
            return box.right
        }
        val lp = k.text(3.9f, pal.text, Kit.medium)
        val lineH = 6f * u
        var big = big0
        var lines = g.lines.isNotEmpty()
        fun height(b: Float) = b * 0.72f + b * 0.2f + max(1.4f * u, b * 0.075f) + b * 0.24f + b * 0.34f * 0.72f + (if (lines) b * 0.3f + lineH else 0f)
        while (height(big) > r.height() && big > 9f * u) big *= 0.94f
        if (height(big) > r.height()) lines = false

        val pct = g.pct
        val level = if (pct != null) k.level(pct) else pal.raised
        val np = shadowed(k.text(0f, pal.text, Kit.bold).apply { textSize = big }, k, shadow)
        val pp = shadowed(k.text(0f, pal.accentInk, Kit.bold).apply { textSize = big * 0.44f }, k, shadow)
        val num = pct?.let { "${it.coerceIn(0.0, 100.0).roundToInt()}" } ?: "–"
        val numW = np.measureText(num)
        val pctW = if (pct != null) pp.measureText("%") + big * 0.05f else 0f
        var y = r.centerY() - height(big) / 2f
        y += big * 0.72f
        c.drawText(num, r.left, y, np)
        if (pct != null) c.drawText("%", r.left + numW + big * 0.05f, y, pp)

        // The bar, as wide as the number at least, glowing a little in its colour.
        val barH = max(1.4f * u, big * 0.075f)
        val barW = max(numW + pctW, (r.width() * 0.26f).coerceIn(30f * u, 62f * u)).coerceAtMost(r.width())
        y += big * 0.2f
        val bar = RectF(r.left, y, r.left + barW, y + barH)
        c.drawRoundRect(bar, barH / 2f, barH / 2f, k.fill(Kit.alpha(if (shadow) WHITE else pal.text, 0.22f)))
        val f = ((pct ?: 0.0) / 100.0).toFloat().coerceIn(0f, 1f)
        if (f > 0.01f) {
            val fill = k.fill(level).apply { setShadowLayer(1.8f * u, 0f, 0f, Kit.alpha(level, 0.75f)) }
            c.drawRoundRect(RectF(bar.left, bar.top, bar.left + max(barH, barW * f), bar.bottom), barH / 2f, barH / 2f, fill)
        }
        y += barH + big * 0.24f

        // The range, with a battery (or a pump) in front.
        val rs = big * 0.34f
        val rp = shadowed(k.text(0f, pal.text, Kit.bold).apply { textSize = rs }, k, shadow)
        val ic = rs * 1.45f
        val capR = rs * 0.72f
        k.icon(c, if (g.fuel) no.lionflow.app.R.drawable.ic_car_fuel else no.lionflow.app.R.drawable.ic_car_battery, r.left + ic / 2f, y + capR / 2f, ic, pal.accentInk)
        val rx = r.left + ic + rs * 0.35f
        c.drawText(k.fit(g.range, rp, r.right - rx, 0.8f), rx, y + capR, rp)
        var right = max(bar.right, rx + rp.measureText(g.range))
        y += capR

        // What the car is doing, side by side with a line between them; as many as fit.
        if (lines) {
            val cy = y + big * 0.3f + lineH / 2f
            val icon = 4.4f * u
            var x = r.left
            val sep = 2.6f * u
            for ((i, ln) in g.lines.withIndex()) {
                val col = when (ln.tone) { Tone.TEXT -> pal.text; Tone.MUTED -> pal.muted; else -> k.tone(ln.tone) }
                val tp = shadowed(k.text(3.9f, col, Kit.medium), k, shadow)
                val w = (if (i > 0) sep * 2 else 0f) + icon + 1.6f * u + tp.measureText(ln.text)
                if (x + w > r.right) break
                if (i > 0) {
                    c.drawLine(x + sep, cy - 2.2f * u, x + sep, cy + 2.2f * u, k.stroke(Kit.alpha(pal.text, 0.35f), max(1f, 0.2f * u)))
                    x += sep * 2
                }
                k.icon(c, ln.icon, x + icon / 2f, cy, icon, if (ln.tone == Tone.TEXT) pal.text else col)
                x += icon + 1.6f * u
                c.drawText(ln.text, x, k.mid(lp, cy), tp)
                x += tp.measureText(ln.text)
                right = max(right, x)
            }
        }
        return min(r.right, right + 2f * u)
    }

    /** A rounded square with smooth corners (a squircle): the corners as a superellipse. */
    private fun squircle(r: RectF, size: Float): Path {
        val s = min(size, min(r.width(), r.height()) / 2f)
        val p = Path()
        val n = 4.0
        fun pw(v: Double) = Math.signum(v) * abs(v).pow(2.0 / n)
        val corners = listOf(
            Triple(r.right - s, r.top + s, -90.0), Triple(r.right - s, r.bottom - s, 0.0),
            Triple(r.left + s, r.bottom - s, 90.0), Triple(r.left + s, r.top + s, 180.0),
        )
        var first = true
        for ((cx, cy, from) in corners) {
            for (i in 0..12) {
                val a = Math.toRadians(from + 90.0 * i / 12)
                val x = cx + s * pw(cos(a)).toFloat(); val y = cy + s * pw(sin(a)).toFloat()
                if (first) { p.moveTo(x, y); first = false } else p.lineTo(x, y)
            }
        }
        p.close()
        return p
    }

    /** A tile: see-through black over a blurred photo (or a plain card without one), the icon above the text. */
    private fun drawTile(c: Canvas, k: Kit, r: RectF, t: HomeModel.Tile, pressed: Boolean, bd: Backdrop?, screen: RectF) {
        val u = k.u; val pal = k.pal
        val shape = squircle(r, min(r.height() * 0.4f, 9f * u))
        if (bd != null) {
            val save = c.save()
            c.clipPath(shape)
            c.drawBitmap(bd.blur, null, screen, Paint(Paint.FILTER_BITMAP_FLAG))
            c.drawColor(Kit.alpha(BLACK, 0.34f))
            c.restoreToCount(save)
        } else c.drawPath(shape, k.fill(pal.card))
        if (pressed) c.drawPath(shape, k.fill(Kit.alpha(if (pal.dark) WHITE else BLACK, 0.12f)))
        c.drawPath(shape, k.stroke(if (bd != null) Kit.alpha(WHITE, 0.16f) else pal.line, max(1f, 0.18f * u)))

        val ink = if (t.primary) pal.accentInk else pal.text
        val soft = if (bd != null) Kit.alpha(WHITE, 0.75f) else pal.muted
        val tp = k.text(4.8f, ink, Kit.bold)
        val sp = k.text(3.5f, soft, Kit.medium)
        val pad = 2.4f * u
        val stacked = r.height() >= 17f * u && r.width() < r.height() * 3.4f
        if (stacked) {
            // Icon, name and the line under it, in the middle of the tile.
            val icon = min(r.height() * 0.3f, 8f * u)
            val block = icon + 2f * u + tp.textSize * 0.72f + 1.6f * u + sp.textSize * 0.72f
            var y = r.centerY() - block / 2f
            k.icon(c, t.icon, r.centerX(), y + icon / 2f, icon, if (t.primary) pal.accentInk else pal.text)
            y += icon + 2f * u + tp.textSize * 0.72f
            tp.textAlign = Paint.Align.CENTER; sp.textAlign = Paint.Align.CENTER
            c.drawText(k.fit(t.title, tp, r.width() - pad * 2, 0.74f), r.centerX(), y, tp)
            y += 1.6f * u + sp.textSize * 0.72f
            c.drawText(k.fit(t.sub, sp, r.width() - pad * 2, 0.8f), r.centerX(), y, sp)
        } else {
            // A low tile: the icon to the left of the text.
            val icon = min(r.height() * 0.42f, 6.4f * u)
            k.icon(c, t.icon, r.left + pad + icon / 2f, r.centerY(), icon, if (t.primary) pal.accentInk else pal.text)
            val tx = r.left + pad + icon + 2.2f * u
            val maxW = r.right - pad - tx
            c.drawText(k.fit(t.title, tp, maxW, 0.74f), tx, r.centerY() - 0.6f * u, tp)
            c.drawText(k.fit(t.sub, sp, maxW, 0.8f), tx, r.centerY() + 4.4f * u, sp)
        }
    }
}
