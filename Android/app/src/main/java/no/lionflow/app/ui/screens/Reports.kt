package no.lionflow.app.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import no.lionflow.app.data.AppSettings
import no.lionflow.app.model.ChargeLog
import no.lionflow.app.model.ChargePower
import no.lionflow.app.model.ChargeSession
import no.lionflow.app.model.Reports
import no.lionflow.app.ui.AppViewModel
import no.lionflow.app.ui.Busy
import no.lionflow.app.ui.Caps
import no.lionflow.app.ui.ScreenColumn
import no.lionflow.app.ui.Tab
import no.lionflow.app.ui.UiState
import no.lionflow.app.ui.components.LfCard
import no.lionflow.app.ui.components.ScreenHeader
import no.lionflow.app.ui.components.SecondaryButton
import no.lionflow.app.ui.l10n.L10n
import no.lionflow.app.ui.l10n.Text
import no.lionflow.app.ui.theme.LocalLf
import no.lionflow.app.ui.theme.Type

// The Reports tab: the pages worked out in model/Reports.kt, drawn like the pages of a report:
// light paper in the light theme, dark paper in the dark theme. Each page lays its charts out in one,
// two or three columns, as many as its width has room for, so it fits a phone, a fold-out and a tablet.

private class PaperColors(
    val bg: Color, val ink: Color, val muted: Color, val line: Color,
    val blue: Color, val orange: Color, val green: Color, val grey: Color,
) {
    val series = listOf(blue, orange, green)
}

private val LightPaper = PaperColors(
    bg = Color(0xFFFAFAF7), ink = Color(0xFF1B2A3A), muted = Color(0xFF5F6B7A), line = Color(0xFFDDE1E6),
    blue = Color(0xFF2A6592), orange = Color(0xFFC06A2B), green = Color(0xFF1F7A6B), grey = Color(0xFFE9ECEF),
)

private val DarkPaper = PaperColors(
    bg = Color(0xFF16191D), ink = Color(0xFFE9EDF2), muted = Color(0xFF9AA3AE), line = Color(0xFF2B3138),
    blue = Color(0xFF6FA8DC), orange = Color(0xFFE59A5C), green = Color(0xFF4DB6A3), grey = Color(0xFF242A31),
)

private val LocalPaper = androidx.compose.runtime.staticCompositionLocalOf { LightPaper }

private val Paper: PaperColors
    @Composable @androidx.compose.runtime.ReadOnlyComposable get() = LocalPaper.current

private fun style(size: Int, weight: FontWeight = FontWeight.Normal) = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = size.sp, fontWeight = weight)

/** Text that is already in the user's language. */
@Composable
private fun P(text: String, size: Int, color: Color = Paper.ink, weight: FontWeight = FontWeight.Normal, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE, align: TextAlign? = null) =
    androidx.compose.material3.Text(text, modifier = modifier, style = style(size, weight), color = color, maxLines = maxLines, overflow = TextOverflow.Ellipsis, textAlign = align)

@Composable
fun ReportsScreen(vm: AppViewModel, ui: UiState, s: AppSettings, wide: Boolean) {
    val c = LocalLf.current
    val sessions by ChargeLog.sessions.collectAsState()
    val places by ChargeLog.places.collectAsState()
    // Everything there is: what the server still has, and the history kept on this phone.
    // (The server keeps about two months; half a year is asked for to be sure to get all of it.)
    LaunchedEffect(ui.tripsLoading) { if (!ui.tripsLoading) vm.ensureTrips(180) }
    val oldest = ui.trips.mapNotNull { it.startMillis }.minOrNull()
    LaunchedEffect(oldest, ui.status?.lat != null) { if (oldest != null) vm.loadReportTemps(oldest) }

    // The span the reports cover, picked at the top.
    var period by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(no.lionflow.app.model.ReportPeriod.ALL) }
    var from by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(System.currentTimeMillis() - 30 * 86_400_000L) }
    var to by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableStateOf(System.currentTimeMillis()) }
    val span = no.lionflow.app.model.ReportPeriod.range(period, System.currentTimeMillis(), from, to)

    val st = ui.status
    val temps = vm.reportTemps
    val tempsState = vm.reportTempsState
    val lang = L10n.locale
    val report = remember(ui.trips, sessions, places, temps, tempsState, s.distanceUnit, s.tempUnit, s.fuelEconomyUnit, s.carName, s.keepTrips, lang, st?.energyType, span) {
        val trips = ui.trips.filter { no.lionflow.app.model.ReportPeriod.contains(span, it.startMillis) }
        val fuel = st?.energyType == "Fuel" || st?.isMildHybrid == true ||
            (Caps.fuel(st) && ui.trips.none { (it.kwh ?: 0.0) > 0 } && ui.trips.any { (it.liters ?: 0.0) > 0 })
        val charges = sessions.filter { no.lionflow.app.model.ReportPeriod.contains(span, it.start) }.map { x ->
            val m = ChargeLog.match(x, places)
            Reports.Charge(x.start, x.end, x.startPct, x.endPct, x.kwh, x.peakKw, x.mode == "Quick", m.kind, m.label, m.price)
        }
        val newKwh = s.batteryKwh.takeIf { it > 0 } ?: st?.capacityKwh
        val tempNote = when (tempsState) {
            "loading" -> L10n.tr("Getting the temperature history…")
            "nopos" -> L10n.tr("The temperature history needs the car's position, which isn't known yet.")
            "failed" -> L10n.tr("Couldn't get the temperature history. It is tried again the next time you open Reports.")
            else -> ""
        }
        Reports.build(
            Reports.Input(
                trips = trips, charges = charges, tempAt = { temps[it / 3_600_000L] }, carName = s.carName,
                batteryKwh = st?.takeIf { Caps.battery(it) && !fuel }?.let { ChargePower.usableKwh(it) }, fuel = fuel, currency = places.currency,
                health = if (st?.residualKwh != null) ChargeSession.healthEstimate(no.lionflow.app.model.ChargeLog.healthSessions(newKwh), newKwh)?.first else null,
                tempNote = tempNote,
            ),
            Reports.Units(miles = s.distanceUnit == "mi", fahrenheit = s.tempUnit == "f", locale = lang, fuelEconomyUnit = s.fuelEconomyUnit, tr = { L10n.tr(it) }),
        )
    }

    androidx.compose.runtime.CompositionLocalProvider(LocalPaper provides if (c.isDark) DarkPaper else LightPaper) {
    ScreenColumn(wide, maxWidth = 1400) {
        if (!wide) BackLink("Home") { vm.setTab(Tab.Home) }
        ScreenHeader("All your history", "Reports")
        PeriodPicker(period, from, to, { period = it }, { from = it }, { to = it })
        if (ui.tripsLoading) Row(verticalAlignment = Alignment.CenterVertically) { Busy(); Text("  Loading trips…", style = Type.small, color = c.muted) }
        if (report.pages.isEmpty() && !ui.tripsLoading) Text("No trips or charging sessions yet. The reports fill in as you drive.", style = Type.small, color = c.muted)
        // The server only keeps about two months: offer to build a longer history on this phone.
        if (!s.keepTrips && !vm.isDemo) LfCard {
            Text("Build a longer history", style = Type.label, color = c.text)
            Text("Peugeot keeps only about the last 2 months of trips. LionFlow can save every trip it downloads on this phone, so the reports grow month by month from now on.", style = Type.small, color = c.muted)
            SecondaryButton("Keep trip history on this phone") { vm.settings.update { it.copy(keepTrips = true) }; vm.loadTrips() }
        }
        val total = report.pages.size
        report.pages.forEachIndexed { i, page -> ReportPage(report, page, i + 1, total, Modifier.fillMaxWidth()) }
    }
    }
}

/** The span of time: a row of choices, and the two dates when the user picks them. */
@Composable
private fun PeriodPicker(period: String, from: Long, to: Long, onPeriod: (String) -> Unit, onFrom: (Long) -> Unit, onTo: (Long) -> Unit) {
    val c = LocalLf.current
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Row(Modifier.fillMaxWidth().horizontalScroll(androidx.compose.foundation.rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        no.lionflow.app.model.ReportPeriod.choices.forEach { (key, label) ->
            val on = key == period
            Text(label, style = Type.label, color = if (on) c.onAccent else c.text,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(if (on) c.accent else c.raised)
                    .clickable { onPeriod(key) }.padding(horizontal = 14.dp, vertical = 8.dp))
        }
    }
    if (period == no.lionflow.app.model.ReportPeriod.CUSTOM) {
        fun pick(at: Long, set: (Long) -> Unit) {
            val cal = java.util.Calendar.getInstance().apply { timeInMillis = at }
            android.app.DatePickerDialog(ctx, { _, y, m, d ->
                set(java.util.Calendar.getInstance().apply { set(y, m, d, 12, 0, 0); set(java.util.Calendar.MILLISECOND, 0) }.timeInMillis)
            }, cal.get(java.util.Calendar.YEAR), cal.get(java.util.Calendar.MONTH), cal.get(java.util.Calendar.DAY_OF_MONTH)).show()
        }
        val fmt = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM, L10n.locale)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            listOf(Triple("From", from, onFrom), Triple("To", to, onTo)).forEach { (label, at, set) ->
                Column(Modifier.weight(1f).clip(RoundedCornerShape(14.dp)).background(c.raised).clickable { pick(at) { set(it) } }.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(label, style = Type.tiny, color = c.muted)
                    androidx.compose.material3.Text(fmt.format(java.util.Date(at)), style = Type.label, color = c.text)
                }
            }
        }
        if (to < from) Text("The end is before the start.", style = Type.small, color = c.orangeInk)
    }
}

/** A rough height of a block, to share the blocks out evenly between columns. */
private fun weightOf(b: Reports.Block): Int = when (b) {
    is Reports.Bars -> 40 + (if (b.legend.size > 1) 20 else 0) + b.rows.sumOf { 10 + 16 * it.values.size }
    is Reports.Mix -> 70
    is Reports.Facts -> 30 + 22 * b.rows.size
    is Reports.Grid -> 60 + 44 * b.rows.size
    is Reports.Callout -> 50
}

/** The blocks shared out between [n] columns, in reading order: each column takes the next blocks until it has its share. */
private fun columns(blocks: List<Reports.Block>, n: Int): List<List<Reports.Block>> {
    if (n <= 1 || blocks.size <= 1) return listOf(blocks)
    val total = blocks.sumOf { weightOf(it) }.toDouble()
    val out = List(n) { mutableListOf<Reports.Block>() }
    var col = 0; var acc = 0.0
    blocks.forEachIndexed { i, b ->
        val left = blocks.size - i
        if (col < n - 1 && out[col].isNotEmpty() && (acc + weightOf(b) / 2.0 > total * (col + 1) / n || left < n - col)) col++
        out[col].add(b); acc += weightOf(b)
    }
    return out.filter { it.isNotEmpty() }
}

@Composable
private fun ReportPage(report: Reports.Report, page: Reports.Page, n: Int, total: Int, modifier: Modifier) {
    androidx.compose.foundation.layout.BoxWithConstraints(modifier) {
    val w = maxWidth
    val pad = if (w < 400.dp) 14.dp else if (w < 900.dp) 20.dp else 28.dp
    val inner = w - pad * 2
    // Room for charts about 300 dp wide or more: one column on a phone, two on a fold-out, three on a big tablet.
    val nCols = when { inner >= 1000.dp -> 3; inner >= 600.dp -> 2; else -> 1 }
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(Paper.bg).border(1.dp, Paper.line, RoundedCornerShape(8.dp)).padding(horizontal = pad, vertical = pad + 2.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 4.dp, height = 14.dp).background(Paper.blue))
            P(report.head, 12, Paper.blue, FontWeight.Bold, Modifier.weight(1f).padding(start = 8.dp), maxLines = 1)
            P(String.format(java.util.Locale.US, "%02d / %02d", n, total), 12, Paper.muted, FontWeight.SemiBold)
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            P(page.title, if (nCols > 1) 28 else 24, weight = FontWeight.Bold)
            P(page.subtitle, 13, Paper.muted)
        }
        if (page.stats.isNotEmpty()) {
            Rule()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                page.stats.forEach { stat ->
                    Column(Modifier.weight(1f)) {
                        P(stat.value, if (nCols > 1) 28 else 22, weight = FontWeight.Bold, maxLines = 1)
                        P(stat.label, 11, Paper.muted, maxLines = 2)
                    }
                }
            }
        }
        val cols = columns(page.blocks, nCols)
        if (page.blocks.isNotEmpty()) Rule()
        if (page.blocks.isNotEmpty()) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(28.dp), verticalAlignment = Alignment.Top) {
            cols.forEach { list ->
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    list.forEachIndexed { k, block ->
                        if (k > 0) Rule()
                        Block(block)
                    }
                }
            }
            repeat(nCols - cols.size) { Spacer(Modifier.weight(1f)) }
        }
        if (page.notes.isNotEmpty()) {
            Rule()
            page.notes.forEach { P(it, 11, Paper.muted) }
        }
        P(report.foot.uppercase(L10n.locale), 10, Paper.blue, FontWeight.SemiBold)
    }
    }
}

@Composable
private fun Block(block: Reports.Block) {
    when (block) {
        is Reports.Bars -> BarsBlock(block)
        is Reports.Mix -> MixBlock(block)
        is Reports.Facts -> FactsBlock(block)
        is Reports.Grid -> GridBlock(block)
        is Reports.Callout -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            P(block.big, 30, Paper.blue, FontWeight.Bold)
            P(block.text, 14, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun Rule() = Box(Modifier.fillMaxWidth().height(1.dp).background(Paper.line))

@Composable
private fun BlockTitle(title: String, note: String) {
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        P(title, 15, weight = FontWeight.SemiBold)
        if (note.isNotEmpty()) P(note, 11, Paper.muted)
    }
}

@Composable
private fun BarsBlock(b: Reports.Bars) {
    val max = b.rows.flatMap { it.values }.filterNotNull().maxOrNull()?.takeIf { it > 0 } ?: 1.0
    val hasSide = b.rows.any { it.side.isNotEmpty() }
    val sideChars = b.rows.maxOfOrNull { it.side.length } ?: 0
    val textChars = b.rows.maxOfOrNull { r -> r.texts.maxOfOrNull { it.length } ?: 0 } ?: 0
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth()) {
    val labelW = if (maxWidth < 330.dp) 84.dp else 96.dp
    val sideW = if (hasSide) (sideChars * 6 + 10).dp else 0.dp
    // The longest bar leaves room for the longest figure after it.
    val area = (maxWidth - labelW - sideW).value.coerceAtLeast(60f)
    val scale = ((area - textChars * 7f - 10f) / area).coerceIn(0.25f, 0.85f)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        BlockTitle(b.title, b.note)
        if (b.legend.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            b.legend.forEachIndexed { i, name ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(10.dp).background(Paper.series[i % 3]))
                    P(name, 12, Paper.muted)
                }
            }
        }
        b.rows.forEach { row ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.width(labelW)) {
                    P(row.label, 13, weight = FontWeight.SemiBold, maxLines = 1)
                    if (row.sub.isNotEmpty()) P(row.sub, 10, Paper.muted, maxLines = 1)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    row.values.forEachIndexed { i, v ->
                        val color = if (row.values.size > 1) Paper.series[i % 3] else Paper.series[b.color % 3]
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val f = ((v ?: 0.0) / max).toFloat().coerceIn(0f, 1f) * scale
                            if (f > 0.004f) Box(Modifier.fillMaxWidth(f).height(13.dp).background(color))
                            P(row.texts.getOrElse(i) { "" }, 12, weight = FontWeight.SemiBold, modifier = Modifier.padding(start = if (f > 0.004f) 6.dp else 0.dp), maxLines = 1)
                        }
                    }
                }
                if (hasSide) P(row.side, 10, Paper.muted, modifier = Modifier.width(sideW), maxLines = 1, align = TextAlign.End)
            }
        }
    }
    }
}

@Composable
private fun MixBlock(b: Reports.Mix) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        BlockTitle(b.title, "")
        Row(Modifier.fillMaxWidth().height(18.dp)) {
            b.parts.forEachIndexed { i, (_, share) ->
                if (share > 0.001) Box(Modifier.weight(share.toFloat()).height(18.dp).background(Paper.series[i % 3]))
            }
        }
        // The names stand under the bar: a small part has no room for its own name.
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            b.parts.forEachIndexed { i, (label, share) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(10.dp).background(Paper.series[i % 3]))
                    P("$label ${Math.round(share * 100)} %", 13, weight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun FactsBlock(b: Reports.Facts) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BlockTitle(b.title, "")
        b.rows.forEach { (label, value) ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                P(label, 13, Paper.muted, modifier = Modifier.weight(0.9f))
                P(value, 13, weight = FontWeight.SemiBold, modifier = Modifier.weight(1.1f), align = TextAlign.End)
            }
        }
    }
}

@Composable
private fun GridBlock(b: Reports.Grid) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        BlockTitle(b.title, b.note)
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            Spacer(Modifier.width(62.dp))
            b.cols.forEach { P(it, 11, weight = FontWeight.SemiBold, modifier = Modifier.weight(1f), maxLines = 1, align = TextAlign.Center) }
        }
        b.rows.forEach { (label, cells) ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalAlignment = Alignment.CenterVertically) {
                P(label, 12, weight = FontWeight.SemiBold, modifier = Modifier.width(62.dp), maxLines = 1)
                cells.forEach { cell ->
                    // Over the average: orange. Under: green. Little driving: grey.
                    val bg = when {
                        cell == null || cell.weak -> Paper.grey
                        cell.heat >= 0 -> Paper.orange.copy(alpha = (0.12 + 0.5 * cell.heat).toFloat())
                        else -> Paper.green.copy(alpha = (0.12 - 0.4 * cell.heat).toFloat())
                    }
                    Column(Modifier.weight(1f).background(bg).padding(vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        P(cell?.value ?: "—", 15, if (cell?.weak == true) Paper.muted else Paper.ink, FontWeight.Bold, maxLines = 1)
                        P(cell?.sub ?: " ", 10, Paper.muted, maxLines = 1)
                    }
                }
            }
        }
    }
}
