package no.lionflow.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Reads trips exported from other apps: LionFlow's own CSV, the official MyPeugeot / MyCitroën / MyDS / MyOpel
 * app's CSV export (columns named in the app's language, ";" or "," between them) and its full ".myp" export (JSON).
 * Returns LionFlow's stored form: one JSON object per trip (id, start, end, km, min, kwh, avg, speed, and liters for a
 * .myp trip with fuel data) and the tag name, if the file had one.
 */
object TripImport {
    data class Row(val json: JSONObject, val tag: String?)

    /** "myp-<id>": a trip in a Bluetooth car's own list. An imported one is "myp-<last 6 of VIN>-<id>". */
    fun fromSnapshot(id: String) = id.startsWith("myp-") && id.indexOf('-', 4) < 0

    /**
     * One trip per id (the first wins), without the official app's trips (myp-, csv-) that the server has too, so a
     * drive counts once. Server trip and imported trip are the same drive when they share more than half of the shorter
     * one's time: times that only touch (files without seconds) don't count. A long imported row can cover several
     * server trips; it is left out only when those hold at least half its distance.
     *
     * [edits] are used to match only (the caller applies them to the list): a deleted server trip is no copy, a
     * corrected one counts as corrected. Imported trips the user edited or tagged by hand always stay. A myp- id names
     * its car ([vin]'s last 6 characters), so another car's trip stays; a csv- id names none and matches any car.
     */
    fun oneCopyPerDrive(trips: List<Trip>, vin: String, edits: TripEdits, tags: TagData): List<Trip> {
        val once = trips.distinctBy { it.id }
        val server = edits.apply(once)
            .filter { t -> (fromSnapshot(t.id) || listOf("myp-", "csv-", "imp-", "car-").none { t.id.startsWith(it) }) && t.startMillis != null && t.endMillis != null }
            .sortedBy { it.startMillis }
        if (server.isEmpty()) return once
        // reach[i]: the latest end among the first i + 1 server trips, where the search backwards can stop.
        var latest = Long.MIN_VALUE
        val reach = LongArray(server.size) { i -> latest = maxOf(latest, server[i].endMillis!!); latest }
        val byHand = edits.edits.keys + tags.marks.filterValues { !it.auto && it.tag.isNotEmpty() }.keys
        fun thisCar(id: String) = !id.startsWith("myp-") ||
            id.removePrefix("myp-").substringBefore('-').let { it.isEmpty() || it.equals(vin.takeLast(6), ignoreCase = true) }
        return once.filterNot { t ->
            if (!(t.id.startsWith("myp-") || t.id.startsWith("csv-")) || t.id in byHand || !thisCar(t.id)) return@filterNot false
            val start = t.startMillis ?: return@filterNot false
            val end = t.endMillis ?: return@filterNot false
            // The server trips that begin before this one ends.
            var i = -server.binarySearch { if (it.startMillis!! < end) -1 else 1 } - 2
            var km = 0.0
            while (i >= 0 && reach[i] > start) {
                val s = server[i--]
                val shared = minOf(end, s.endMillis!!) - maxOf(start, s.startMillis!!)
                if (shared * 2 > minOf(end - start, s.endMillis - s.startMillis)) km += s.distanceKm
            }
            km > 0 && km * 2 >= t.distanceKm
        }
    }

    /** Gives [stored] the litres of [again], the same trip read once more, if it has none yet. */
    fun fillFuel(stored: JSONObject, again: JSONObject) {
        if (!stored.has("liters") && again.has("liters")) stored.put("liters", again.getDouble("liters"))
    }

    fun parse(text: String): List<Row> {
        val t = text.trimStart('﻿', ' ', '\n', '\r', '\t')
        return merged(if (t.startsWith("[") || t.startsWith("{")) parseMyp(t) else parseCsv(t))
    }

    /** True for an export of the official app that is valid but lists no trips at all: it exported an empty list. */
    fun holdsNoTrips(text: String): Boolean {
        val t = text.trim('\uFEFF', ' ', '\n', '\r', '\t')
        val root = try {
            when {
                t.startsWith("[") -> JSONArray(t)
                t.startsWith("{") -> JSONArray().put(JSONObject(t))
                else -> return false
            }
        } catch (_: Exception) { return false }
        for (i in 0 until root.length()) {
            val trips = root.optJSONObject(i)?.optJSONArray("trips") ?: return false
            if (trips.length() != 0) return false
        }
        return true
    }

    /**
     * The official app's exports can hold the same trip twice: once as logged by the car with its addresses, once
     * from the car's trip computer with the energy (a minute or two apart, same distance). Such a pair becomes one
     * trip: the first one listed, with the energy from the other. Rows with fuel and no energy are merged only when
     * start, end and distance are exactly the same: rows that are merely close could be two short drives.
     */
    private fun merged(rows: List<Row>): List<Row> {
        val out = ArrayList<Row>()
        // Where each row of [out] is, by its start in steps of [apart]: a twin is in the same step or one beside it.
        // Comparing with every row instead takes half a minute for a file of some thousand trips on a phone.
        val apart = 4 * 60_000L
        val near = HashMap<Long, MutableList<Int>>()
        for (r in rows) {
            val j = r.json
            val start = j.optLong("start"); val km = j.optDouble("km"); val kwh = j.optDouble("kwh")
            fun isTwin(a: JSONObject): Boolean {
                val gap = a.optLong("start") - start
                if (Math.abs(gap) > apart) return false
                val energyPair = Math.abs(a.optDouble("km") - km) <= maxOf(1.0, 0.15 * maxOf(a.optDouble("km"), km)) &&
                    ((a.optDouble("kwh") > 0) != (kwh > 0))
                val fuelRepeat = a.has("liters") && j.has("liters") && a.optDouble("kwh") <= 0 && kwh <= 0 &&
                    gap == 0L && a.optLong("end") == j.optLong("end") && a.optDouble("km") == km
                return energyPair || fuelRepeat
            }
            val step = Math.floorDiv(start, apart)
            // The first listed of all that match: each step holds its rows in the order of [out].
            val twin = (step - 1..step + 1).mapNotNull { s -> near[s]?.firstOrNull { isTwin(out[it].json) } }.minOrNull()
            if (twin == null) { near.getOrPut(step) { ArrayList() } += out.size; out += r; continue }
            val a = out[twin].json
            fillFuel(a, j)
            if (a.optDouble("kwh") <= 0) {
                val k = a.optDouble("km")
                a.put("kwh", kwh).put("avg", if (k > 0) kwh / k * 100 else 0.0)
            }
        }
        return out
    }

    // ---- .myp (JSON): [{ "vin": …, "trips": [ { "id", "startDateTime" (s), "endDateTime", "startMileage", "endMileage", … } ] }]
    private fun parseMyp(t: String): List<Row> {
        val root = if (t.startsWith("[")) JSONArray(t) else JSONArray().put(JSONObject(t))
        val out = ArrayList<Row>()
        for (i in 0 until root.length()) {
            val car = root.optJSONObject(i) ?: continue
            val trips = car.optJSONArray("trips") ?: continue
            val vin = car.optString("vin").takeLast(6)
            for (k in 0 until trips.length()) {
                val o = trips.optJSONObject(k) ?: continue
                val start = secOrMs(o, "startDateTime", "startDate", "start") ?: continue
                // Newer exports: "start" and "end" are objects with the date, the mileage and the address.
                val mileage = (o.optJSONObject("end")?.optDouble("mileage", Double.NaN) ?: Double.NaN) -
                    (o.optJSONObject("start")?.optDouble("mileage", Double.NaN) ?: Double.NaN)
                val km = o.optDouble("distance", Double.NaN).takeIf { !it.isNaN() }
                    ?: (o.optDouble("endMileage", Double.NaN) - o.optDouble("startMileage", Double.NaN)).takeIf { !it.isNaN() && it >= 0 }
                    ?: mileage.takeIf { !it.isNaN() && it >= 0 }
                    ?: continue
                val end = secOrMs(o, "endDateTime", "endDate", "end")
                    ?: o.optDouble("duration", Double.NaN).takeIf { !it.isNaN() }?.let { start + (it * 1000).toLong() }
                    ?: o.optDouble("travelTime", Double.NaN).takeIf { !it.isNaN() }?.let { start + (it * 1000).toLong() }
                    ?: start
                // "otherEnergyConsumption": the electric energy in Wh (when the other energy is electricity).
                val otherWh = o.optDouble("otherEnergyConsumption", Double.NaN).takeIf { !it.isNaN() && it >= 0 && o.optInt("otherEnergyType", 1) == 1 }
                val kwh = listOf("electricConsumption", "consumptionElectric", "energyConsumption").firstNotNullOfOrNull { key -> o.optDouble(key, Double.NaN).takeIf { !it.isNaN() } }
                    ?: otherWh?.let { it / 1000 } ?: 0.0
                val json = store("myp-$vin-${o.opt("id") ?: start}", start, end, km, kwh)
                // Fuel used, in microlitres. Zero (as for a server trip driven on electricity) or 2e9 and up is "no data".
                val fuel = o.optDouble("fuelConsumption", 0.0)
                if (fuel > 0 && fuel < 2_000_000_000) json.put("liters", fuel / 1_000_000)
                out += Row(json, null)
            }
        }
        return out
    }

    private fun secOrMs(o: JSONObject, vararg keys: String): Long? {
        for (k in keys) {
            if (!o.has(k)) continue
            val raw = o.opt(k)
            // { "date": "2026-05-07T06:41:14.000Z", "mileage": …, … }
            val v = if (raw is JSONObject) raw.opt("date") ?: continue else raw
            val n = (v as? Number)?.toLong() ?: v?.toString()?.toLongOrNull()
            if (n != null && n > 0) return if (n < 10_000_000_000L) n * 1000 else n
            v?.toString()?.let { date(it) }?.let { return it }
        }
        return null
    }

    // ---- CSV
    private fun parseCsv(t: String): List<Row> {
        val lines = t.lines().filter { it.isNotBlank() }
        if (lines.size < 2) return emptyList()
        val head = lines[0]
        val sep = listOf(';', '\t', ',').maxByOrNull { c -> head.count { it == c } } ?: ','
        val cols = split(head, sep).map { norm(it) }
        // LionFlow's own export.
        if (cols.firstOrNull() == "id" && cols.getOrNull(1) == "start") return lines.drop(1).mapNotNull { own(split(it, sep)) }

        fun find(vararg words: String, not: List<String> = emptyList()) = cols.indexOfFirst { c -> words.any { c.contains(it) } && not.none { c.contains(it) } }
        // The headings in the official app's languages (Polish, Italian, Portuguese, Dutch, Danish, Finnish … too).
        var iStart = find("start", "debut", "départ", "depart", "beginn", "inicio", "partenza", "begin", "dato", "date",
            "rozpocz", "począt", "poczat", "inizio", "início", "alka", "aloit", "vertrek",
            not = listOf("km", "mileage", "kilom", "odom", "lieu", "adresse", "address", "posit", "place", "lat", "lon"))
        var iEnd = find("end", "fin", "arrivee", "arrivée", "ende", "llegada", "arrivo", "slutt",
            "zakoń", "zakon", "koniec", "fim", "eind", "slut", "loppu", "päätty", "paatty", "aankomst",
            not = listOf("km", "mileage", "kilom", "odom", "lieu", "adresse", "address", "posit", "place", "lat", "lon"))
        val iKm = find("distance", "km", "kilom", "afstand", "strecke", "lengde", "dystans", "odległ", "odleg", "entfernung")
        val iDur = find("duree", "durée", "duration", "dauer", "duracion", "durata", "varighet", "tid", "time",
            "trwan", "kesto", "varighed", "duur", "duração", "duracao")
        val iKwh = find("kwh", "energ", "electri", not = listOf("/100", "100 km", "100km", "moy", "avg", "average"))
        // Litres per 100 km (a petrol car) is not energy from the battery.
        val iAvg = find("/100", "100 km", "100km", "moyen", "average", "durchschn", "media", "snitt",
            "średn", "sredn", "médi", "gemidd", "gennems", "keskim", not = listOf("l/100"))
        // A heading that says when, over cells that hold only a time of day ("Uhrzeit des Fahrbeginns"): the day is
        // in another column, found below.
        val clockOnly = Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$")
        val firstRows = lines.drop(1).take(20).map { split(it, sep) }
        fun onlyTimes(i: Int) = i >= 0 && firstRows.count { r -> r.getOrNull(i)?.trim()?.let { clockOnly.matches(it) } == true } * 2 > firstRows.size
        if (onlyTimes(iStart)) iStart = -1
        if (onlyTimes(iEnd)) iEnd = -1
        // No heading that says when: the first column whose cells read as dates is the start, the next one the end.
        if (iStart < 0) {
            val sample = lines.drop(1).take(20).map { split(it, sep) }
            val dated = cols.indices.filter { i -> sample.count { r -> r.getOrNull(i)?.let { looksLikeDate(it) } == true } * 2 > sample.size }
            iStart = dated.getOrElse(0) { -1 }
            if (iEnd < 0 || iEnd == iStart) iEnd = dated.getOrElse(1) { -1 }
        }
        if (iStart < 0 || iKm < 0) return emptyList()
        // The day in one column and the times in others ("07/05/26" · "10:17" · "10:43"): the first two columns
        // that hold only a time of day are when the trip started and ended.
        val sample = lines.drop(1).take(20).map { split(it, sep) }
        val clock = Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$")
        val times = cols.indices.filter { i ->
            i != iDur && i != iStart && i != iEnd && sample.count { r -> r.getOrNull(i)?.trim()?.let { clock.matches(it) } == true } * 2 > sample.size
        }
        val out = ArrayList<Row>()
        for (line in lines.drop(1)) {
            val c = split(line, sep)
            val day = c.getOrNull(iStart)
            val atStart = times.getOrNull(0)?.let { c.getOrNull(it) }?.trim()?.takeIf { clock.matches(it) }
            val start = (if (day != null && atStart != null && !day.contains(':')) date(fullYear(day) + " " + atStart) else null)
                ?: day?.let { date(fullYear(it)) } ?: continue
            val km = num(c.getOrNull(iKm)) ?: continue
            val dur = c.getOrNull(iDur)?.let { minutes(it) }
            val atEnd = times.getOrNull(1)?.let { c.getOrNull(it) }?.trim()?.takeIf { clock.matches(it) }
            val endByClock = if (iEnd < 0 && day != null && atStart != null && atEnd != null && !day.contains(':'))
                date(fullYear(day) + " " + atEnd)?.let { if (it < start) it + 86_400_000L else it } else null
            val end = c.getOrNull(iEnd)?.let { date(it) } ?: endByClock ?: dur?.let { start + (it * 60_000).toLong() } ?: start
            val kwh = num(c.getOrNull(iKwh)) ?: num(c.getOrNull(iAvg))?.let { it * km / 100 } ?: 0.0
            out += Row(store("csv-$start-${(km * 10).toLong()}", start, end, km, kwh), null)
        }
        return out
    }

    private fun own(c: List<String>): Row? {
        if (c.size < 4) return null
        val iso = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        val start = c.getOrNull(1)?.let { try { iso.parse(it)?.time } catch (_: Exception) { null } } ?: 0L
        val end = c.getOrNull(2)?.let { try { iso.parse(it)?.time } catch (_: Exception) { null } } ?: 0L
        val j = JSONObject().put("id", c[0].ifEmpty { "imp-" + System.nanoTime() }).put("start", start).put("end", end)
            .put("km", c.getOrNull(3)?.toDoubleOrNull() ?: 0.0).put("min", c.getOrNull(4)?.toDoubleOrNull() ?: 0.0)
            .put("kwh", c.getOrNull(5)?.toDoubleOrNull() ?: 0.0).put("avg", c.getOrNull(6)?.toDoubleOrNull() ?: 0.0)
            .put("speed", c.getOrNull(7)?.toDoubleOrNull() ?: 0.0)
        return Row(j, c.getOrNull(8)?.trim()?.takeIf { it.isNotEmpty() })
    }

    private fun store(id: String, start: Long, end: Long, km: Double, kwh: Double): JSONObject {
        val min = ((end - start) / 60_000.0).coerceAtLeast(0.0)
        return JSONObject().put("id", id).put("start", start).put("end", end).put("km", km).put("min", min)
            .put("kwh", kwh).put("avg", if (km > 0 && kwh > 0) kwh / km * 100 else 0.0)
            .put("speed", if (min > 0) km / (min / 60) else 0.0)
    }

    private fun split(line: String, sep: Char): List<String> {
        val out = ArrayList<String>(); val sb = StringBuilder(); var q = false
        for (ch in line) {
            when {
                ch == '"' -> q = !q
                ch == sep && !q -> { out += sb.toString().trim(); sb.clear() }
                else -> sb.append(ch)
            }
        }
        out += sb.toString().trim()
        return out
    }

    private fun norm(s: String) = s.trim().trim('"').lowercase(Locale.ROOT)

    /** "07/05/26" → "07/05/2026": a day written with a two-digit year. Anything else is left as it is. */
    private fun fullYear(s: String): String {
        val t = s.trim().trim('"')
        val m = Regex("^(\\d{1,2})([./-])(\\d{1,2})([./-])(\\d{2})$").find(t) ?: return t
        val (d, a, mo, b, y) = m.destructured
        return "$d$a$mo${b}20$y"
    }

    /** A cell written as a date ("12.07.2026 08:15", "2026-07-12", "07/12/2026"), not just a number. */
    private fun looksLikeDate(s: String) = Regex("\\d{1,4}[-./]\\d{1,2}[-./]\\d{1,4}").containsMatchIn(s) && date(fullYear(s)) != null

    /**
     * The file's bytes as text: UTF-8, or UTF-16 (with or without the mark that says so, as spreadsheet programs
     * write it), or a one-byte Windows encoding when the bytes aren't UTF-8.
     */
    fun decode(b: ByteArray): String {
        fun at(i: Int) = b[i].toInt() and 0xFF
        if (b.size >= 2 && at(0) == 0xFF && at(1) == 0xFE) return String(b, 2, b.size - 2, Charsets.UTF_16LE)
        if (b.size >= 2 && at(0) == 0xFE && at(1) == 0xFF) return String(b, 2, b.size - 2, Charsets.UTF_16BE)
        val head = minOf(b.size, 200)
        var oddZeros = 0; var evenZeros = 0
        for (i in 0 until head) if (b[i].toInt() == 0) { if (i % 2 == 1) oddZeros++ else evenZeros++ }
        if (oddZeros > head / 5) return String(b, Charsets.UTF_16LE)
        if (evenZeros > head / 5) return String(b, Charsets.UTF_16BE)
        val utf8 = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
        return try { utf8.decode(java.nio.ByteBuffer.wrap(b)).toString() } catch (_: java.nio.charset.CharacterCodingException) { String(b, Charsets.ISO_8859_1) }
    }

    /** "12,5" / "12.5" / "12.5 km" → 12.5 */
    private fun num(s: String?): Double? = s?.replace(Regex("[^0-9,.\\-]"), "")?.let {
        val t = if (it.count { c -> c == ',' } == 1 && !it.contains('.')) it.replace(',', '.') else it.replace(",", "")
        t.toDoubleOrNull()
    }

    /** "1:05", "01:05:30", "65", "65 min", "1h05" → minutes */
    private fun minutes(s: String): Double? {
        val t = s.trim()
        Regex("^(\\d+):(\\d{1,2})(?::(\\d{1,2}))?$").find(t)?.let { m ->
            val (a, b, c) = m.destructured
            return if (c.isNotEmpty()) a.toDouble() * 60 + b.toDouble() + c.toDouble() / 60 else a.toDouble() * 60 + b.toDouble()
        }
        Regex("(\\d+)\\s*h\\s*(\\d+)?").find(t)?.let { m -> return m.groupValues[1].toDouble() * 60 + (m.groupValues[2].toDoubleOrNull() ?: 0.0) }
        return num(t)
    }

    private val formats = listOf(
        "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm", "dd/MM/yyyy HH:mm:ss", "dd/MM/yyyy HH:mm",
        "dd.MM.yyyy HH:mm:ss", "dd.MM.yyyy HH:mm", "dd-MM-yyyy HH:mm:ss", "dd-MM-yyyy HH:mm", "MM/dd/yyyy HH:mm:ss", "MM/dd/yyyy HH:mm",
        "MM/dd/yyyy hh:mm a", "dd/MM/yyyy", "dd.MM.yyyy", "yyyy-MM-dd",
    )

    fun date(s: String): Long? {
        val t = s.trim().trim('"').replace(" - ", " ").replace(Regex("\\s+"), " ")
        if (t.isEmpty()) return null
        t.toLongOrNull()?.let { return if (it < 10_000_000_000L) it * 1000 else it }
        try { return java.time.OffsetDateTime.parse(t).toInstant().toEpochMilli() } catch (_: Exception) { }
        for (f in formats) {
            try {
                val p = java.text.ParsePosition(0)
                val d = SimpleDateFormat(f, Locale.US).apply { isLenient = false }.parse(t, p)
                if (d != null && p.index >= t.length - 1) return d.time
            } catch (_: Exception) { }
        }
        return null
    }
}
