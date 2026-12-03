package no.lionflow.app.ui.screens

import androidx.compose.foundation.background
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

// The Reports tab: the pages worked out in model/Reports.kt, drawn like the pages of a printed report
// (light paper and the same colours in the light and the dark theme).

private object Paper {
    val bg = Color(0xFFFAFAF7)
    val ink = Color(0xFF1B2A3A)
    val muted = Color(0xFF5F6B7A)
    val line = Color(0xFFDDE1E6)
    val blue = Color(0xFF2A6592)
    val orange = Color(0xFFC06A2B)
    val green = Color(0xFF1F7A6B)
    val grey = Color(0xFFE9ECEF)
    val series = listOf(blue, orange, green)
}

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

    val st = ui.status
    val temps = vm.reportTemps
    val tempsState = vm.reportTempsState
    val lang = L10n.locale
    val report = remember(ui.trips, sessions, places, temps, tempsState, s.distanceUnit, s.tempUnit, s.carName, s.keepTrips, lang, st?.energyType) {
        val fuel = st?.energyType == "Fuel" || st?.isMildHybrid == true ||
            (Caps.fuel(st) && ui.trips.none { (it.kwh ?: 0.0) > 0 } && ui.trips.any { (it.liters ?: 0.0) > 0 })
        val charges = sessions.map { x ->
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
                trips = ui.trips, charges = charges, tempAt = { temps[it / 3_600_000L] }, carName = s.carName,
                batteryKwh = st?.takeIf { Caps.battery(it) && !fuel }?.let { ChargePower.usableKwh(it) }, fuel = fuel, currency = places.currency,
                health = if (st?.residualKwh != null) ChargeSession.healthEstimate(sessions, newKwh)?.first else null,
                tempNote = tempNote,
            ),
            Reports.Units(miles = s.distanceUnit == "mi", fahrenheit = s.tempUnit == "f", locale = lang, tr = { L10n.tr(it) }),
        )
    }

    ScreenColumn(wide, maxWidth = 1180) {
        if (!wide) BackLink("Home") { vm.setTab(Tab.Home) }
        ScreenHeader("All your history", "Reports")
        if (ui.tripsLoading) Row(verticalAlignment = Alignment.CenterVertically) { Busy(); Text("  Loading trips…", style = Type.small, color = c.muted) }
        if (report.pages.isEmpty() && !ui.tripsLoading) Text("No trips or charging sessions yet. The reports fill in as you drive.", style = Type.small, color = c.muted)
        // The server only keeps about two months: offer to build a longer history on this phone.
        if (!s.keepTrips && !vm.isDemo) LfCard {
            Text("Build a longer history", style = Type.label, color = c.text)
            Text("Peugeot keeps only about the last 2 months of trips. LionFlow can save every trip it downloads on this phone, so the reports grow month by month from now on.", style = Type.small, color = c.muted)
            SecondaryButton("Keep trip history on this phone") { vm.settings.update { it.copy(keepTrips = true) }; vm.loadTrips() }
        }
        val total = report.pages.size
        if (wide) {
            // Two pages side by side, like an open report.
            report.pages.withIndex().chunked(2).forEach { pair ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Top) {
                    pair.forEach { (i, page) -> ReportPage(report, page, i + 1, total, Modifier.weight(1f)) }
                    if (pair.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        } else {
            report.pages.forEachIndexed { i, page -> ReportPage(report, page, i + 1, total, Modifier.fillMaxWidth()) }
        }
    }
}

@Composable
private fun ReportPage(report: Reports.Report, page: Reports.Page, n: Int, total: Int, modifier: Modifier) {
    Column(
        modifier.clip(RoundedCornerShape(6.dp)).background(Paper.bg).border(1.dp, Paper.line, RoundedCornerShape(6.dp)).padding(horizontal = 18.dp, vertical = 20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 4.dp, height = 14.dp).background(Paper.blue))
            P(report.head, 12, Paper.blue, FontWeight.Bold, Modifier.weight(1f).padding(start = 8.dp), maxLines = 1)
            P(String.format(java.util.Locale.US, "%02d / %02d", n, total), 12, Paper.muted, FontWeight.SemiBold)
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            P(page.title, 24, weight = FontWeight.Bold)
            P(page.subtitle, 13, Paper.muted)
        }
        if (page.stats.isNotEmpty()) {
            Rule()
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                page.stats.forEach { stat ->
                    Column(Modifier.weight(1f)) {
                        P(stat.value, 22, weight = FontWeight.Bold, maxLines = 1)
                        P(stat.label, 11, Paper.muted, maxLines = 2)
                    }
                }
            }
        }
        page.blocks.forEach { block ->
            Rule()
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
        if (page.notes.isNotEmpty()) {
            Rule()
            page.notes.forEach { P(it, 11, Paper.muted) }
        }
        P(report.foot.uppercase(L10n.locale), 10, Paper.blue, FontWeight.SemiBold)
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
