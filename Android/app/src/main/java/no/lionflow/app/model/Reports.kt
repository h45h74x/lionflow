package no.lionflow.app.model

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * The Reports tab: everything LionFlow has about the car's trips and charging, worked out into pages of figures,
 * bars and tables (laid out like a printed report). This file only does the sums and the wording; the screens draw
 * the pages. The iPhone app has the same file in Swift (Core/Reports.swift).
 */
object Reports {
    /** How to word and format things: the user's units and language. */
    class Units(val miles: Boolean, val fahrenheit: Boolean, val locale: Locale = Locale.US, val zone: TimeZone = TimeZone.getDefault(), val fuelEconomyUnit: String = "l100", val tr: (String) -> String = { it })

    data class Stat(val value: String, val label: String)

    /** One row of a bar chart: one bar per series ([values] and [texts] go together; a null value draws no bar). */
    data class Bar(val label: String, val sub: String, val values: List<Double?>, val texts: List<String>, val side: String = "")

    sealed class Block
    /** [color]: which of the report's colours a one-series chart uses (0 blue, 1 orange, 2 green). */
    data class Bars(val title: String, val note: String, val legend: List<String>, val rows: List<Bar>, val color: Int = 0) : Block()
    /** Shares of a whole, drawn as one split bar. */
    data class Mix(val title: String, val parts: List<Pair<String, Double>>) : Block()
    data class Facts(val title: String, val rows: List<Pair<String, String>>) : Block()
    /** [heat]: -1 (well under the average, good) to 1 (well over). [weak]: too little driving to say much. */
    data class Cell(val value: String, val sub: String, val heat: Double, val weak: Boolean)
    data class Grid(val title: String, val note: String, val cols: List<String>, val rows: List<Pair<String, List<Cell?>>>) : Block()
    data class Callout(val big: String, val text: String) : Block()

    data class Page(val title: String, val subtitle: String, val stats: List<Stat>, val blocks: List<Block>, val notes: List<String>)
    data class Report(val head: String, val foot: String, val pages: List<Page>)

    /** A charging session with where it happened: [kind] home | known | public, [price] per kWh when known. */
    class Charge(val start: Long, val end: Long, val startPct: Double, val endPct: Double, val kwh: Double, val peakKw: Double?, val dc: Boolean,
                 val kind: String, val place: String, val price: Double?)

    class Input(
        val trips: List<Trip>,
        val charges: List<Charge>,
        /** The outside temperature (°C) at a time, or null when it isn't known. */
        val tempAt: (Long) -> Double?,
        val carName: String,
        val batteryKwh: Double?,
        /** A car that burns fuel: the figures are litres, and there is no charging page. */
        val fuel: Boolean,
        val currency: String,
        /** Battery health in % (LionFlow's estimate), when there is one. */
        val health: Double? = null,
        /** Why there are no temperatures (shown on the temperature page), or empty. */
        val tempNote: String = "",
    )

    private const val MI = 0.621371

    private fun f1(v: Double) = String.format(Locale.US, "%.1f", v)
    private fun n0(v: Double) = String.format(Locale.US, "%,d", Math.round(v))

    private class Ctx(val u: Units, val fuel: Boolean) {
        fun tr(s: String, vararg a: String): String { var t = u.tr(s); a.forEachIndexed { i, v -> t = t.replace("{$i}", v) }; return t }
        val per100 = if (fuel) FuelEconomy.unit(u.fuelEconomyUnit) else "kWh/100 km"
        fun shown(v: Double): Double = if (fuel) FuelEconomy.value(v, u.fuelEconomyUnit) ?: 0.0 else v
        fun consumption(v: Double): String = if (fuel) FuelEconomy.number(v, u.fuelEconomyUnit) else f1(v)
        val unit = if (fuel) "l" else "kWh"
        fun dist(km: Double) = if (u.miles) n0(km * MI) + " mi" else n0(km) + " km"
        fun speed(kmh: Double) = if (u.miles) "${Math.round(kmh * MI)} mph" else "${Math.round(kmh)} km/h"
        fun temp(c: Double) = if (u.fahrenheit) "${Math.round(c * 9 / 5 + 32)}°F" else "${Math.round(c)}°C"
        fun dur(min: Double): String { val m = Math.round(min); return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min" }
        fun energy(t: Trip): Double? = (if (fuel) t.liters else t.kwh)?.takeIf { it > 0 }
        /** Trips whose energy figure can be trusted for an average. */
        fun usable(t: Trip): Boolean {
            val e = energy(t) ?: return false
            if (t.distanceKm < 1.0) return false
            val p = e / t.distanceKm * 100
            return if (fuel) p in 1.0..40.0 else p in 5.0..80.0
        }
        fun avg(list: List<Trip>): Double? {
            val ok = list.filter { usable(it) }
            val km = ok.sumOf { it.distanceKm }
            return if (km > 0) ok.sumOf { energy(it) ?: 0.0 } / km * 100 else null
        }
        private fun fmt(pattern: String) = SimpleDateFormat(pattern, u.locale).apply { timeZone = u.zone }
        fun day(ms: Long): String = fmt("d MMM yyyy").format(Date(ms))
        fun month(ms: Long): String = fmt("MMM yyyy").format(Date(ms))
        fun cal(ms: Long): Calendar = Calendar.getInstance(u.zone).apply { timeInMillis = ms }
        fun monthKey(ms: Long): Int = cal(ms).let { it.get(Calendar.YEAR) * 12 + it.get(Calendar.MONTH) }
        fun dayKey(ms: Long): Int = cal(ms).let { it.get(Calendar.YEAR) * 400 + it.get(Calendar.DAY_OF_YEAR) }
        /** "0–5°C" from Celsius edges; open at either end with null. */
        fun tempRange(lo: Double?, hi: Double?): String {
            fun n(c: Double) = if (u.fahrenheit) Math.round(c * 9 / 5 + 32).toString() else Math.round(c).toString()
            val d = if (u.fahrenheit) "°F" else "°C"
            return when { lo == null -> "< ${n(hi!!)}$d"; hi == null -> "${n(lo)}$d+"; else -> "${n(lo)}–${n(hi)}$d" }
        }
    }

    /** Edges in km/h or km that read as round numbers in the user's unit. */
    private fun speedEdges(miles: Boolean) = if (miles) listOf(25, 45, 60) else listOf(40, 70, 100)
    private fun lengthEdges(miles: Boolean) = if (miles) listOf(3, 6, 12, 30, 60) else listOf(5, 10, 20, 50, 100)
    private fun bin(v: Double, edges: List<Double>): Int { var i = 0; while (i < edges.size && v >= edges[i]) i++; return i }
    private fun rangeLabels(edges: List<Int>, unit: String): List<String> =
        (0..edges.size).map { i -> when (i) { 0 -> "0–${edges[0]} $unit"; edges.size -> "${edges[i - 1]}+ $unit"; else -> "${edges[i - 1]}–${edges[i]} $unit" } }

    private val TEMP_EDGES = listOf(-10.0, -5.0, 0.0, 5.0, 10.0, 15.0, 20.0, 25.0)
    private val TEMP_ROWS = listOf(0.0, 10.0, 20.0)

    fun build(input: Input, u: Units): Report {
        val x = Ctx(u, input.fuel)
        val trips = input.trips.filter { it.startMillis != null && it.distanceKm >= 0.3 }.sortedBy { it.startMillis }
        val battery = input.batteryKwh?.takeIf { !input.fuel }?.let { " / ${Math.round(it)} kWh" } ?: ""
        val head = input.carName.uppercase(u.locale) + battery
        if (trips.isEmpty() && input.charges.isEmpty()) return Report(head, "", emptyList())
        val times = trips.mapNotNull { it.startMillis } + input.charges.map { it.start }
        val foot = x.day(times.min()) + " – " + x.day(times.max()) + " · " + x.tr("{0} trips", trips.size.toString()) + " · LionFlow"
        val pages = ArrayList<Page>()
        if (trips.isNotEmpty()) {
            pages += overview(x, trips, input)
            pages += temperature(x, trips, input)
            pages += speed(x, trips, input)
            pages += lengths(x, trips)
        }
        if (input.charges.isNotEmpty() && !input.fuel) pages += charging(x, trips, input)
        return Report(head, foot, pages)
    }

    // ---------------- 1: overview ----------------

    private fun overview(x: Ctx, trips: List<Trip>, input: Input): Page {
        val km = trips.sumOf { it.distanceKm }
        val avg = x.avg(trips)
        val first = trips.first().startMillis!!
        val last = trips.last().startMillis!!
        val sec = trips.sumOf { it.durationSec ?: 0.0 }
        val timedKm = trips.filter { (it.durationSec ?: 0.0) > 0 }.sumOf { it.distanceKm }
        val energy = trips.sumOf { x.energy(it) ?: 0.0 }
        val days = trips.map { x.dayKey(it.startMillis!!) }.distinct().size
        val span = ((last - first) / 86_400_000L).toInt() + 1
        val facts = ArrayList<Pair<String, String>>()
        if (sec > 0) facts += x.tr("Time driving") to x.dur(sec / 60)
        if (energy > 0) facts += x.tr(if (x.fuel) "Fuel used" else "Energy used") to "${n0(energy)} ${x.unit}"
        if (sec > 0 && timedKm > 0) facts += x.tr("Average speed") to x.speed(timedKm / (sec / 3600))
        facts += x.tr("Average trip") to (x.dist(km / trips.size) + if (sec > 0) " · " + x.dur(sec / 60 / trips.size) else "")
        facts += x.tr("Days with driving") to x.tr("{0} of {1}", days.toString(), span.toString())
        facts += x.tr("Average per driving day") to (x.dist(km / days) + " · " + x.tr("{0} trips", f1(trips.size.toDouble() / days)))

        // Month by month (the last 24 with driving).
        val byMonth = trips.groupBy { x.monthKey(it.startMillis!!) }.toSortedMap().entries.toList().takeLast(24)
        val monthKm = byMonth.map { m ->
            val d = m.value.sumOf { it.distanceKm }
            Bar(x.month(m.value.first().startMillis!!), x.tr("{0} trips", m.value.size.toString()), listOf(d), listOf(x.dist(d)))
        }
        val monthAvg = byMonth.mapNotNull { m ->
            val a = x.avg(m.value) ?: return@mapNotNull null
            Bar(x.month(m.value.first().startMillis!!), x.dist(m.value.filter { x.usable(it) }.sumOf { it.distanceKm }), listOf(x.shown(a)), listOf(x.consumption(a)))
        }

        // Weekdays, Monday first.
        val names = SimpleDateFormat("EEEE", x.u.locale).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val byDay = trips.groupBy { (x.cal(it.startMillis!!).get(Calendar.DAY_OF_WEEK) + 5) % 7 }
        val weekdays = (0..6).map { d ->
            val list = byDay[d].orEmpty()
            val dk = list.sumOf { it.distanceKm }
            // 5 January 1970 was a Monday.
            val name = names.format(Date((4 + d) * 86_400_000L + 43_200_000L)).replaceFirstChar { it.uppercase(x.u.locale) }
            Bar(name, x.tr("{0} trips", list.size.toString()), listOf(dk), listOf(x.dist(dk) + " · " + Math.round(dk / km * 100) + " %"))
        }

        // When the trips start.
        val hours = listOf(0, 6, 9, 12, 15, 18, 21, 24)
        val byHour = trips.groupBy { t -> val h = x.cal(t.startMillis!!).get(Calendar.HOUR_OF_DAY); (0 until hours.size - 1).first { h < hours[it + 1] } }
        val clock = (0 until hours.size - 1).map { i ->
            val n = byHour[i]?.size ?: 0
            Bar(String.format(Locale.US, "%02d–%02d", hours[i], hours[i + 1]), "", listOf(n.toDouble()), listOf(x.tr("{0} trips", n.toString())))
        }

        val blocks = arrayListOf<Block>(Facts(x.tr("Totals"), facts), Bars(x.tr("Distance per month"), "", emptyList(), monthKm))
        if (monthAvg.isNotEmpty()) blocks += Bars(x.tr("Consumption per month"), x.per100, emptyList(), monthAvg, color = 1)
        blocks += Bars(x.tr("Distance by weekday"), "", emptyList(), weekdays, color = 2)
        blocks += Bars(x.tr("When trips start"), "", emptyList(), clock)
        val notes = ArrayList<String>()
        val estimated = trips.count { it.energyEstimated }
        if (estimated > 0) notes += x.tr("The car reported no energy for {0} trips; LionFlow worked it out from the battery level.", estimated.toString())
        return Page(
            x.tr("Driving overview"), x.tr("Everything LionFlow has about your trips, {0} – {1}", x.day(first), x.day(last)),
            listOf(Stat(x.dist(km), x.tr("Total distance")), Stat(avg?.let { x.consumption(it) } ?: "—", x.per100), Stat(n0(trips.size.toDouble()), x.tr("Trips"))),
            blocks, notes,
        )
    }

    // ---------------- 2: temperature ----------------

    private fun temperature(x: Ctx, trips: List<Trip>, input: Input): Page {
        val title = x.tr("Consumption & temperature")
        val sub = x.tr("How the outside temperature changes what the car uses")
        val withTemp = trips.filter { x.usable(it) }.mapNotNull { t -> input.tempAt(t.startMillis!!)?.let { t to it } }
        if (withTemp.size < 5) {
            return Page(title, sub, emptyList(), emptyList(), listOf(input.tempNote.ifEmpty { x.tr("Not enough trips with a known temperature yet.") }))
        }
        val groups = withTemp.groupBy { bin(it.second, TEMP_EDGES) }
        class Row(val i: Int, val km: Double, val avg: Double)
        val rows = groups.mapNotNull { (i, list) ->
            val km = list.sumOf { it.first.distanceKm }
            val a = x.avg(list.map { it.first }) ?: return@mapNotNull null
            if (km < 20) null else Row(i, km, a)
        }.sortedBy { it.i }
        fun label(i: Int) = x.tempRange(TEMP_EDGES.getOrNull(i - 1), TEMP_EDGES.getOrNull(i))
        val bars = rows.map { Bar(label(it.i), x.dist(it.km), listOf(x.shown(it.avg)), listOf(x.consumption(it.avg))) }
        val blocks = arrayListOf<Block>(Bars(x.tr("Consumption by temperature"), x.per100, emptyList(), bars))
        // The coldest range against the range where the car uses least.
        val solid = rows.filter { it.km >= 50 }
        val best = solid.minByOrNull { it.avg }
        val cold = solid.firstOrNull()
        if (best != null && cold != null && cold.i < best.i && best.avg > 0) {
            val pct = Math.round((cold.avg / best.avg - 1) * 100)
            if (pct > 0) blocks += Callout("+$pct %", x.tr("Consumption at {0} compared with {1}.", label(cold.i), label(best.i)))
        }
        val temps = withTemp.map { it.second }
        val kmAll = withTemp.sumOf { it.first.distanceKm }
        val mean = withTemp.sumOf { it.second * it.first.distanceKm } / kmAll
        return Page(
            title, sub,
            listOf(Stat(x.temp(temps.min()), x.tr("Coldest trip")), Stat(x.temp(mean), x.tr("Average while driving")), Stat(x.temp(temps.max()), x.tr("Warmest trip"))),
            blocks,
            listOf(
                x.tr("Temperature: the weather history (Open-Meteo) for the place the car is at now, at the hour each trip started. Ranges with little driving are left out."),
                x.tr("Cold weather costs range: the cabin and the battery are heated, and cold air and winter tyres give more drag."),
            ),
        )
    }

    // ---------------- 3: speed ----------------

    private fun speed(x: Ctx, trips: List<Trip>, input: Input): Page {
        val edgesUnit = speedEdges(x.u.miles)
        val edges = edgesUnit.map { if (x.u.miles) it / MI else it.toDouble() }
        val labels = rangeLabels(edgesUnit, if (x.u.miles) "mph" else "km/h")
        val ok = trips.filter { x.usable(it) && (it.avgSpeedKmh ?: 0.0) > 0 }
        val bySpeed = ok.groupBy { bin(it.avgSpeedKmh!!, edges) }
        val bars = labels.indices.mapNotNull { i ->
            val list = bySpeed[i].orEmpty()
            val a = x.avg(list) ?: return@mapNotNull null
            Bar(labels[i], "", listOf(x.shown(a)), listOf(x.consumption(a)), side = x.dist(list.sumOf { it.distanceKm }))
        }
        val blocks = arrayListOf<Block>(Bars(x.tr("Consumption by average speed"), x.per100, emptyList(), bars))
        // Temperature against speed.
        val all = x.avg(ok)
        val withTemp = ok.mapNotNull { t -> input.tempAt(t.startMillis!!)?.let { t to it } }
        if (withTemp.size >= 5 && all != null) {
            val cells = withTemp.groupBy { bin(it.second, TEMP_ROWS) to bin(it.first.avgSpeedKmh!!, edges) }
            val rows = (0..TEMP_ROWS.size).mapNotNull { r ->
                val row = labels.indices.map { cIdx ->
                    val list = cells[r to cIdx]?.map { it.first }.orEmpty()
                    val a = x.avg(list) ?: return@map null
                    val km = list.sumOf { it.distanceKm }
                    Cell(x.consumption(a), x.dist(km), ((a - all) / all / 0.3).coerceIn(-1.0, 1.0), km < 50)
                }
                if (row.all { it == null }) null else x.tempRange(TEMP_ROWS.getOrNull(r - 1), TEMP_ROWS.getOrNull(r)) to row
            }
            if (rows.isNotEmpty()) blocks += Grid(x.tr("Temperature × average speed"), x.per100 + " · " + x.tr("distance below"), labels.map { it.substringBeforeLast(" ") }, rows)
        }
        val fastest = ok.maxByOrNull { it.avgSpeedKmh!! }
        val sec = ok.sumOf { it.durationSec ?: 0.0 }
        val stats = ArrayList<Stat>()
        if (sec > 0) stats += Stat(x.speed(ok.filter { (it.durationSec ?: 0.0) > 0 }.sumOf { it.distanceKm } / (sec / 3600)), x.tr("Average speed"))
        if (fastest != null) stats += Stat(x.speed(fastest.avgSpeedKmh!!), x.tr("Fastest trip (average)"))
        if (all != null) stats += Stat(x.consumption(all), x.per100)
        return Page(
            x.tr("Speed & temperature"), x.tr("What the car uses at different average speeds"), stats, blocks,
            listOf(x.tr("Speed is the average over a whole trip, stops included, so a motorway trip with queues counts as slower. Grey cells: little driving, so the figure says less.")),
        )
    }

    // ---------------- 4: trip length and records ----------------

    private fun lengths(x: Ctx, trips: List<Trip>): Page {
        val edgesUnit = lengthEdges(x.u.miles)
        val edges = edgesUnit.map { if (x.u.miles) it / MI else it.toDouble() }
        val labels = rangeLabels(edgesUnit, if (x.u.miles) "mi" else "km")
        val byLen = trips.groupBy { bin(it.distanceKm, edges) }
        val use = labels.indices.mapNotNull { i ->
            val list = byLen[i].orEmpty()
            val a = x.avg(list) ?: return@mapNotNull null
            Bar(labels[i], "", listOf(x.shown(a)), listOf(x.consumption(a)), side = x.dist(list.filter { x.usable(it) }.sumOf { it.distanceKm }))
        }
        val counts = labels.indices.map { i ->
            val n = byLen[i]?.size ?: 0
            Bar(labels[i], "", listOf(n.toDouble()), listOf(x.tr("{0} trips", n.toString()) + " · " + Math.round(n * 100.0 / trips.size) + " %"), side = x.dist(byLen[i].orEmpty().sumOf { it.distanceKm }))
        }
        // Records.
        val rec = ArrayList<Pair<String, String>>()
        fun on(t: Trip) = x.day(t.startMillis!!)
        trips.maxByOrNull { it.distanceKm }?.let { rec += x.tr("Longest trip") to (x.dist(it.distanceKm) + " · " + on(it)) }
        trips.filter { (it.durationSec ?: 0.0) > 0 }.maxByOrNull { it.durationSec!! }?.let { rec += x.tr("Longest time at the wheel") to (x.dur(it.durationSec!! / 60) + " · " + on(it)) }
        trips.groupBy { x.dayKey(it.startMillis!!) }.values.maxByOrNull { d -> d.sumOf { it.distanceKm } }?.let { d ->
            rec += x.tr("Longest day") to (x.dist(d.sumOf { it.distanceKm }) + " · " + x.tr("{0} trips", d.size.toString()) + " · " + on(d.first()))
        }
        trips.groupBy { x.monthKey(it.startMillis!!) }.values.maxByOrNull { m -> m.sumOf { it.distanceKm } }?.let { m ->
            rec += x.tr("Busiest month") to (x.month(m.first().startMillis!!) + " · " + x.dist(m.sumOf { it.distanceKm }))
        }
        val fair = trips.filter { x.usable(it) && it.distanceKm >= 10 }
        fun per(t: Trip) = x.energy(t)!! / t.distanceKm * 100
        fair.minByOrNull { per(it) }?.let { rec += x.tr("Most efficient trip") to (x.consumption(per(it)) + " " + x.per100 + " · " + x.dist(it.distanceKm) + " · " + on(it)) }
        fair.maxByOrNull { per(it) }?.let { rec += x.tr("Thirstiest trip") to (x.consumption(per(it)) + " " + x.per100 + " · " + x.dist(it.distanceKm) + " · " + on(it)) }
        trips.filter { (it.avgSpeedKmh ?: 0.0) > 0 && it.distanceKm >= 10 }.maxByOrNull { it.avgSpeedKmh!! }?.let {
            rec += x.tr("Highest average speed") to (x.speed(it.avgSpeedKmh!!) + " · " + x.dist(it.distanceKm) + " · " + on(it))
        }
        val sorted = trips.map { it.distanceKm }.sorted()
        val median = sorted[sorted.size / 2]
        val shortShare = Math.round(trips.count { it.distanceKm < edges[1] } * 100.0 / trips.size)
        val blocks = ArrayList<Block>()
        if (use.isNotEmpty()) blocks += Bars(x.tr("Consumption by trip length"), x.per100, emptyList(), use, color = 2)
        blocks += Bars(x.tr("How long the trips are"), "", emptyList(), counts)
        blocks += Facts(x.tr("Records"), rec)
        return Page(
            x.tr("Trip length & records"), x.tr("Short trips, long trips and the ones that stand out"),
            listOf(Stat(x.dist(median), x.tr("Typical trip (median)")), Stat("$shortShare %", x.tr("Trips under {0}", labels[1].substringAfter("–"))), Stat(x.dist(sorted.last()), x.tr("Longest trip"))),
            blocks,
            listOf(x.tr("Short trips use more per km: the cabin and the battery are warmed up first, and that energy is spread over few kilometres. Most efficient and thirstiest count trips of {0} or more.", x.dist(10.0))),
        )
    }

    // ---------------- 5: charging ----------------

    private fun charging(x: Ctx, trips: List<Trip>, input: Input): Page {
        val all = input.charges.sortedBy { it.start }
        val kwh = all.sumOf { it.kwh }
        val ac = all.filter { !it.dc }
        val dc = all.filter { it.dc }
        fun money(v: Double) = (if (v >= 100) n0(v) else String.format(Locale.US, "%.2f", v)) + " " + input.currency
        fun pw(list: List<Charge>): String {
            val h = list.sumOf { (it.end - it.start) / 3_600_000.0 }
            return if (h > 0.05) f1(list.sumOf { it.kwh } / h) + " kW" else "—"
        }
        val priced = all.filter { it.price != null }
        val cost = priced.sumOf { it.kwh * it.price!! }
        val facts = ArrayList<Pair<String, String>>()
        facts += x.tr("Sessions AC / DC") to "${ac.size} / ${dc.size}"
        facts += x.tr("Energy AC / DC") to "${n0(ac.sumOf { it.kwh })} / ${n0(dc.sumOf { it.kwh })} kWh"
        facts += x.tr("Average power AC / DC") to "${pw(ac)} / ${pw(dc)}"
        all.mapNotNull { it.peakKw }.maxOrNull()?.let { facts += x.tr("Highest power seen") to (f1(it) + " kW") }
        facts += x.tr("Average start → end") to "${Math.round(all.sumOf { it.startPct } / all.size)} % → ${Math.round(all.sumOf { it.endPct } / all.size)} %"
        facts += x.tr("Average session") to (f1(kwh / all.size) + " kWh · " + x.dur(all.sumOf { (it.end - it.start) / 60_000.0 } / all.size))
        all.maxByOrNull { it.kwh }?.let { facts += x.tr("Biggest session") to (f1(it.kwh) + " kWh · " + x.day(it.start)) }
        val days = ((all.last().start - all.first().start) / 86_400_000.0).coerceAtLeast(1.0)
        if (all.size > 1) facts += x.tr("Days between charges") to f1(days / (all.size - 1))
        if (priced.isNotEmpty() && kwh > 0) {
            val pricedKwh = priced.sumOf { it.kwh }
            if (pricedKwh > 0) facts += x.tr("Average price") to (String.format(Locale.US, "%.2f", cost / pricedKwh) + " ${input.currency}/kWh")
            // What a distance costs: the price of the energy, and what the car uses per km.
            val use = x.avg(trips)
            if (use != null && pricedKwh > 0) {
                val per = cost / pricedKwh * use
                facts += x.tr(if (x.u.miles) "Cost per 100 mi" else "Cost per 100 km") to money(if (x.u.miles) per / MI else per)
            }
        }
        input.health?.let { facts += x.tr("Battery health (estimate)") to "${Math.round(it)} %" }

        val byMonth = all.groupBy { x.monthKey(it.start) }.toSortedMap().entries.toList().takeLast(24).map { m ->
            val e = m.value.sumOf { it.kwh }
            val c = m.value.filter { it.price != null }.sumOf { it.kwh * it.price!! }
            Bar(x.month(m.value.first().start), x.tr("{0} sessions", m.value.size.toString()), listOf(e), listOf("${n0(e)} kWh"), side = if (c > 0) "≈ " + money(c) else "")
        }
        // Where: home, the places the user named, and everything else by kind of charger.
        fun where(c: Charge) = when (c.kind) { "home" -> x.tr("Home"); "known" -> c.place; else -> x.tr(if (c.dc) "Fast chargers away" else "Other chargers away") }
        val places = all.groupBy { where(it) }.entries.sortedByDescending { e -> e.value.sumOf { it.kwh } }.take(8).map { p ->
            val e = p.value.sumOf { it.kwh }
            val c = p.value.filter { it.price != null }.sumOf { it.kwh * it.price!! }
            Bar(p.key, x.tr("{0} sessions", p.value.size.toString()), listOf(e), listOf("${n0(e)} kWh · ${Math.round(e / kwh * 100)} %"), side = if (c > 0) "≈ " + money(c) else "")
        }
        // How full the battery was when charging started.
        val startBins = listOf(0, 20, 40, 60, 80, 101)
        val starts = (0 until startBins.size - 1).map { i ->
            val n = all.count { it.startPct >= startBins[i] && it.startPct < startBins[i + 1] }
            Bar("${startBins[i]}–${minOf(startBins[i + 1], 100)} %", "", listOf(n.toDouble()), listOf(x.tr("{0} sessions", n.toString())))
        }
        val blocks = ArrayList<Block>()
        if (ac.isNotEmpty() && dc.isNotEmpty() && kwh > 0) blocks += Mix(x.tr("Charging energy mix"), listOf("AC" to ac.sumOf { it.kwh } / kwh, "DC" to dc.sumOf { it.kwh } / kwh))
        blocks += Facts(x.tr("Charging in figures"), facts)
        blocks += Bars(x.tr("Energy charged per month"), "", emptyList(), byMonth)
        blocks += Bars(x.tr("Where you charge"), "", emptyList(), places, color = 1)
        blocks += Bars(x.tr("Battery level when charging starts"), "", emptyList(), starts, color = 2)
        val notes = arrayListOf(x.tr("Energy is what went into the battery: measured by the car when it reports it, otherwise worked out from the % charged and the battery size. Losses in the charger and cable are not counted."))
        notes += if (priced.isEmpty()) x.tr("Set your prices in the charging log on the Charging tab to see costs here.")
        else if (priced.size < all.size) x.tr("Costs use the prices set in the charging log; {0} of {1} sessions have a price.", priced.size.toString(), all.size.toString())
        else x.tr("Costs use the prices set in the charging log.")
        return Page(
            x.tr("Charging"), x.tr("Every charging session LionFlow has seen, {0} – {1}", x.day(all.first().start), x.day(all.last().start)),
            listOf(Stat(all.size.toString(), x.tr("Charging sessions")), Stat("${n0(kwh)} kWh", x.tr("Energy charged")),
                if (priced.isNotEmpty()) Stat("≈ " + money(cost), x.tr("Estimated cost")) else Stat(pw(all), x.tr("Average power"))),
            blocks, notes,
        )
    }
}
