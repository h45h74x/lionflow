package no.lionflow.app.api

import okhttp3.HttpUrl.Companion.toHttpUrl
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

// ---------------- Weather: MET Norway Locationforecast (free, no key) ----------------

data class WeatherHour(val timeMillis: Long, val tempC: Double, val symbol: String)
data class Weather(
    val tempC: Double,
    val windMs: Double,
    val symbol: String,
    val hours: List<WeatherHour>,
    val tomorrowMorningC: Double?,
) {
    val feelsLikeC: Double
        get() {
            // Wind chill (valid for t <= 10 °C and wind > 1.3 m/s), otherwise the air temperature.
            val v = windMs * 3.6
            return if (tempC <= 10 && v > 4.8) {
                13.12 + 0.6215 * tempC - 11.37 * Math.pow(v, 0.16) + 0.3965 * tempC * Math.pow(v, 0.16)
            } else tempC
        }
}

object WeatherApi {
    suspend fun forecast(lat: Double, lon: Double): Weather {
        val url = "https://api.met.no/weatherapi/locationforecast/2.0/compact".toHttpUrl().newBuilder()
            .addQueryParameter("lat", String.format(Locale.US, "%.4f", lat))
            .addQueryParameter("lon", String.format(Locale.US, "%.4f", lon))
            .build()
        val req = Request.Builder().url(url).header("User-Agent", Http.CONTACT_AGENT).get().build()
        val j = Http.json(req) as JSONObject
        val series = j.obj("properties")?.optJSONArray("timeseries") ?: JSONArray()
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val hours = series.objects().mapNotNull { t ->
            val time = try { iso.parse(t.getString("time"))?.time } catch (_: Exception) { null } ?: return@mapNotNull null
            val details = t.obj("data", "instant", "details") ?: return@mapNotNull null
            val sym = t.obj("data", "next_1_hours", "summary")?.str("symbol_code")
                ?: t.obj("data", "next_6_hours", "summary")?.str("symbol_code") ?: "cloudy"
            WeatherHour(time, details.optDouble("air_temperature"), sym) to details.optDouble("wind_speed", 0.0)
        }
        if (hours.isEmpty()) throw ApiException(0, "No forecast data")
        val now = System.currentTimeMillis()
        val upcoming = hours.filter { it.first.timeMillis >= now - 3600_000 }
        val first = upcoming.firstOrNull() ?: hours.first()
        val cal = java.util.Calendar.getInstance().apply {
            add(java.util.Calendar.DAY_OF_YEAR, 1)
            set(java.util.Calendar.HOUR_OF_DAY, 7); set(java.util.Calendar.MINUTE, 0)
        }
        val tomorrow = hours.minByOrNull { kotlin.math.abs(it.first.timeMillis - cal.timeInMillis) }
            ?.takeIf { kotlin.math.abs(it.first.timeMillis - cal.timeInMillis) < 3 * 3600_000 }
        return Weather(
            tempC = first.first.tempC,
            windMs = first.second,
            symbol = first.first.symbol,
            hours = upcoming.map { it.first }.take(12),
            tomorrowMorningC = tomorrow?.first?.tempC,
        )
    }

    fun describe(symbol: String): String = when {
        symbol.startsWith("clearsky") -> "Clear"
        symbol.startsWith("fair") -> "Fair"
        symbol.startsWith("partlycloudy") -> "Partly cloudy"
        symbol.startsWith("cloudy") -> "Cloudy"
        symbol.startsWith("fog") -> "Fog"
        symbol.contains("thunder") -> "Thunder"
        symbol.contains("sleet") -> "Sleet"
        symbol.contains("snow") -> "Snow"
        symbol.contains("rain") -> "Rain"
        else -> "Cloudy"
    }

    fun kind(symbol: String): String = when {
        symbol.contains("snow") || symbol.contains("sleet") -> "snow"
        symbol.contains("rain") || symbol.contains("thunder") -> "rain"
        symbol.startsWith("clearsky") || symbol.startsWith("fair") -> "sun"
        else -> "cloud"
    }
}

// ---------------- Chargers: NOBIL (free API key from info.nobil.no/api) ----------------

data class Charger(
    val id: String,
    val name: String,
    val lat: Double,
    val lon: Double,
    val maxKw: Double,
    val points: Int,
    val address: String,
    val distanceM: Int?,
)

object NobilApi {
    /** Fast chargers (50 kW and up) inside a box, with how many charge points are free right now when NOBIL knows. */
    suspend fun box(apiKey: String, south: Double, west: Double, north: Double, east: Double): List<no.lionflow.app.plan.RawCharger> {
        val url = "https://nobil.no/api/server/search.php".toHttpUrl().newBuilder()
            .addQueryParameter("apikey", apiKey)
            .addQueryParameter("apiversion", "3")
            .addQueryParameter("action", "search")
            .addQueryParameter("type", "rectangle")
            .addQueryParameter("northeast", "($north,$east)")
            .addQueryParameter("southwest", "($south,$west)")
            .addQueryParameter("limit", "500")
            .addQueryParameter("format", "json")
            .build()
        val j = Http.json(Request.Builder().url(url).header("User-Agent", Http.USER_AGENT).get().build()) as? JSONObject ?: return emptyList()
        val stations = j.optJSONArray("chargerstations") ?: return emptyList()
        return stations.objects().mapNotNull { s ->
            val c = s.optJSONObject("csmd") ?: return@mapNotNull null
            val pos = c.optString("Position").trim('(', ')').split(",")
            val la = pos.getOrNull(0)?.trim()?.toDoubleOrNull() ?: return@mapNotNull null
            val lo = pos.getOrNull(1)?.trim()?.toDoubleOrNull() ?: return@mapNotNull null
            var maxKw = 0.0
            s.optJSONObject("attr")?.optJSONObject("conn")?.let { conn ->
                for (key in conn.keys()) {
                    val cap = conn.optJSONObject(key)?.optJSONObject("5")?.optString("trans").orEmpty()
                    val kw = Regex("([0-9]+(?:[.,][0-9]+)?)\\s*kW").find(cap)?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
                    if (kw != null && kw > maxKw) maxKw = kw
                }
            }
            if (maxKw < 50.0) return@mapNotNull null
            // Only stations open to the public (NOBIL "Availability": 1 = public); bus depots and private ones are left out.
            val avail = s.optJSONObject("attr")?.optJSONObject("st")?.optJSONObject("2")?.optString("attrvalid").orEmpty()
            if (avail.isNotEmpty() && avail != "1") return@mapNotNull null
            if (no.lionflow.app.plan.PlanParse.notForCars(c.optString("name") + " " + c.optString("Owned_by"))) return@mapNotNull null
            // Real-time: only trust a count when NOBIL says this station reports live status.
            var free: Int? = null
            val live = c.optString("Real_time_information").trim().lowercase()
            if (live !in setOf("2", "no", "false", "0")) {
                for (k in c.keys()) if (k.contains("avail", ignoreCase = true)) c.optString(k).trim().toIntOrNull()?.let { free = it }
            }
            val owner = c.optString("Owned_by").trim()
            no.lionflow.app.plan.RawCharger(
                "nobil-${c.optString("id")}", c.optString("name").ifBlank { owner }.ifBlank { "Charging station" }, owner,
                la, lo, maxKw, c.optInt("Number_charging_points", 0), "", free,
            )
        }
    }

    suspend fun near(apiKey: String, lat: Double, lon: Double, limit: Int = 40, distanceM: Int = 15000): List<Charger> {
        val url = "https://nobil.no/api/server/search.php".toHttpUrl().newBuilder()
            .addQueryParameter("apikey", apiKey)
            .addQueryParameter("apiversion", "3")
            .addQueryParameter("action", "search")
            .addQueryParameter("type", "near")
            .addQueryParameter("lat", lat.toString())
            .addQueryParameter("long", lon.toString())
            .addQueryParameter("distance", distanceM.toString())
            .addQueryParameter("limit", limit.toString())
            .addQueryParameter("format", "json")
            .build()
        val req = Request.Builder().url(url).header("User-Agent", Http.USER_AGENT).get().build()
        val j = Http.json(req) as? JSONObject ?: return emptyList()
        val stations = j.optJSONArray("chargerstations") ?: return emptyList()
        return stations.objects().mapNotNull { s ->
            val c = s.optJSONObject("csmd") ?: return@mapNotNull null
            val pos = c.optString("Position").trim('(', ')').split(",")
            val la = pos.getOrNull(0)?.trim()?.toDoubleOrNull() ?: return@mapNotNull null
            val lo = pos.getOrNull(1)?.trim()?.toDoubleOrNull() ?: return@mapNotNull null
            var maxKw = 0.0
            // attr.conn holds the connectors; attribute "5" is the charging capacity, e.g. "50 kW - 400VDC max 125A"
            s.optJSONObject("attr")?.optJSONObject("conn")?.let { conn ->
                for (key in conn.keys()) {
                    val connector = conn.optJSONObject(key) ?: continue
                    val cap = connector.optJSONObject("5")?.optString("trans").orEmpty()
                    val kw = Regex("([0-9]+(?:[.,][0-9]+)?)\\s*kW").find(cap)?.groupValues?.get(1)?.replace(',', '.')?.toDoubleOrNull()
                    if (kw != null && kw > maxKw) maxKw = kw
                }
            }
            Charger(
                id = c.optString("id"),
                name = c.optString("name"),
                lat = la, lon = lo,
                maxKw = maxKw,
                points = c.optInt("Number_charging_points", 0),
                address = listOf(c.optString("Street"), c.optString("House_number"), c.optString("City")).filter { it.isNotBlank() }.joinToString(" "),
                distanceM = null,
            )
        }
    }
}


// ---------------- Chargers: OpenStreetMap via Overpass (free, no key) ----------------

object OsmChargers {
    /** Free public Overpass servers, tried in order — the main one is often busy (HTTP 429). */
    private val ENDPOINTS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://maps.mail.ru/osm/tools/overpass/api/interpreter",
    )

    class BusyException : Exception("The free charger servers are busy right now")

    /**
     * Places of one kind near a point. Goes through [raw]: the servers are checked first and asked side by side, and
     * it gives up after about 45 s, instead of asking one slow server after the other for minutes.
     */
    suspend fun near(lat: Double, lon: Double, radiusM: Int = 12000, limit: Int = 80, amenity: String = "charging_station"): List<Charger> {
        // In France the national charger list (IRVE) is asked first; when it fails or finds nothing, OpenStreetMap.
        if (amenity == "charging_station" && IrveChargers.covers(lat, lon)) {
            try {
                val list = IrveChargers.near(lat, lon, radiusM, limit)
                if (list.isNotEmpty()) return list
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
        }
        val q = "[out:json][timeout:25];(" +
            "node[\"amenity\"=\"$amenity\"](around:$radiusM,$lat,$lon);" +
            "way[\"amenity\"=\"$amenity\"](around:$radiusM,$lat,$lon);" +
            ");out center $limit;"
        return parse(raw(q), amenity)
    }

    /** Places of one kind inside a box of the map (south, west, north, east), for the part of the map on show. */
    suspend fun inBox(south: Double, west: Double, north: Double, east: Double, limit: Int = 500, amenity: String = "charging_station"): List<Charger> {
        // In France the national charger list (IRVE) is asked first, as in [near].
        if (amenity == "charging_station" && IrveChargers.covers((south + north) / 2, (west + east) / 2)) {
            try {
                val list = IrveChargers.inBox(south, west, north, east, limit)
                if (list.isNotEmpty()) return list
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
        }
        val b = String.format(Locale.US, "%.5f,%.5f,%.5f,%.5f", south, west, north, east)
        val q = "[out:json][timeout:25];(" +
            "node[\"amenity\"=\"$amenity\"]($b);" +
            "way[\"amenity\"=\"$amenity\"]($b);" +
            ");out center $limit;"
        return parse(raw(q), amenity)
    }

    /**
     * Asks a server whether it has room right now: seconds to wait (0 = free), or null when it doesn't answer at all.
     * Takes at most 3 s, so a dead or busy server is known before any real search is started.
     */
    private suspend fun probe(url: String): Int? = withContext(kotlinx.coroutines.Dispatchers.IO) {
        try {
            val c = Http.client.newBuilder().callTimeout(3, java.util.concurrent.TimeUnit.SECONDS).build()
            val req = Request.Builder().url(url.replace("/interpreter", "/status")).header("User-Agent", Http.CONTACT_AGENT).get().build()
            c.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use 5
                val t = resp.body?.string().orEmpty()
                when {
                    t.contains("available now") -> 0
                    else -> Regex("in (\\d+) seconds").find(t)?.groupValues?.get(1)?.toIntOrNull()?.coerceIn(1, 20) ?: 5
                }
            }
        } catch (e: Exception) { null }
    }

    /** Runs an Overpass query on the first free server that answers. */
    suspend fun raw(q: String): JSONObject {
        // 1. Check the servers first (3 s): which are up, and which have room right now.
        val waits = kotlinx.coroutines.coroutineScope { ENDPOINTS.map { u -> async { u to probe(u) } }.awaitAll() }
        // None answered the quick check (a slow mobile connection can take longer than 3 s): ask them all anyway.
        val usable = waits.filter { it.second != null }.sortedBy { it.second }.ifEmpty { ENDPOINTS.map { it to 0 } }
        // 2. Ask the free ones at once and the others a little later; the first good answer wins.
        val result = kotlinx.coroutines.CompletableDeferred<JSONObject>()
        val failed = java.util.concurrent.atomic.AtomicInteger(0)
        // An empty answer is kept aside: it only counts when no other server finds anything (a server that refuses
        // some users answers in a few ms, so an empty answer must not win the race).
        val empty = java.util.concurrent.atomic.AtomicReference<JSONObject?>(null)
        fun oneDone() {
            if (failed.incrementAndGet() == usable.size) empty.get()?.let { result.complete(it) } ?: result.completeExceptionally(BusyException())
        }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
        usable.forEachIndexed { i, (url, wait) ->
            scope.launch {
                kotlinx.coroutines.delay((wait ?: 0) * 1000L + i * 1500L)
                if (result.isCompleted) return@launch
                try {
                    val req = Request.Builder().url(url).header("User-Agent", Http.CONTACT_AGENT)
                        .post(okhttp3.FormBody.Builder().add("data", q).build()).build()
                    val j = Http.json(req) as? JSONObject ?: JSONObject()
                    // A server can answer "OK" with an error ("your queries are banned") and no list at all.
                    if (j.has("error") || j.optJSONArray("elements") == null) throw java.io.IOException("server refused: " + j.optString("error").take(80))
                    val n = j.optJSONArray("elements")?.length() ?: 0
                    // A server that ran out of time answers "OK" with a remark and no data.
                    if (j.optString("remark").isNotBlank() && n == 0) throw java.io.IOException("server gave up")
                    if (n == 0) { empty.compareAndSet(null, j); oneDone() } else result.complete(j)
                } catch (e: Exception) {
                    oneDone()
                }
            }
        }
        return try {
            kotlinx.coroutines.withTimeout(40_000L) { result.await() }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            empty.get() ?: throw BusyException()
        } finally {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    private fun parse(j: JSONObject, amenity: String): List<Charger> {
        val els = j.optJSONArray("elements") ?: return emptyList()
        return els.objects().mapNotNull { e ->
            val la = if (e.has("lat")) e.optDouble("lat") else e.optJSONObject("center")?.optDouble("lat") ?: return@mapNotNull null
            val lo = if (e.has("lon")) e.optDouble("lon") else e.optJSONObject("center")?.optDouble("lon") ?: return@mapNotNull null
            val t = e.optJSONObject("tags") ?: JSONObject()
            var maxKw = 0.0
            for (k in t.keys()) {
                if (k.endsWith(":output") || k == "maxpower" || k == "charging_station:output") {
                    val v = t.optString(k).lowercase()
                    // A value can list several outputs ("22 kW;50 kW"): the biggest counts, not the first.
                    val num = Regex("([0-9]+(?:[.,][0-9]+)?)").findAll(v).mapNotNull { it.groupValues[1].replace(',', '.').toDoubleOrNull() }.maxOrNull() ?: continue
                    val kw = when {
                        v.contains("mw") -> num * 1000
                        v.contains("kw") -> num
                        num > 1000 -> num / 1000 // plain watts
                        else -> num
                    }
                    if (kw > maxKw) maxKw = kw
                }
            }
            val name = listOf("name", "operator", "brand", "network").map { t.optString(it) }.firstOrNull { it.isNotBlank() } ?: (if (amenity == "fuel") "Fuel station" else "Charging station")
            Charger(
                id = "osm-${e.optString("type")}-${e.optLong("id")}",
                name = name,
                lat = la, lon = lo,
                maxKw = maxKw,
                points = t.optString("capacity").toIntOrNull() ?: 0,
                address = listOf(t.optString("addr:street"), t.optString("addr:housenumber"), t.optString("addr:city")).filter { it.isNotBlank() }.joinToString(" "),
                distanceM = null,
            )
        }
    }
}


/**
 * France's national list of public chargers (IRVE, data.gouv.fr, through the ODRE open-data API: free, no key,
 * Licence Ouverte). Each row is one charge point; the rows of a station share `id_station_itinerance`.
 */
object IrveChargers {
    private const val URL = "https://odre.opendatasoft.com/api/explore/v2.1/catalog/datasets/bornes-irve/exports/json"

    /** Mainland France and Corsica (near the borders the list holds only the French side). */
    fun covers(lat: Double, lon: Double): Boolean =
        (lat in 42.33..51.09 && lon in -4.8..8.23) || (lat in 41.33..43.03 && lon in 8.53..9.57)

    suspend fun near(lat: Double, lon: Double, radiusM: Int, limit: Int): List<Charger> {
        val dLat = radiusM / 111_320.0
        val dLon = radiusM / (111_320.0 * Math.cos(Math.toRadians(lat)).coerceAtLeast(0.2))
        return parse(rows(lat - dLat, lon - dLon, lat + dLat, lon + dLon), lat, lon, radiusM, limit)
    }

    /** The stations inside a box of the map (south, west, north, east), nearest to its middle first. */
    suspend fun inBox(south: Double, west: Double, north: Double, east: Double, limit: Int): List<Charger> =
        parse(rows(south, west, north, east), (south + north) / 2, (west + east) / 2, Int.MAX_VALUE, limit)

    private suspend fun rows(south: Double, west: Double, north: Double, east: Double): JSONArray = withContext(kotlinx.coroutines.Dispatchers.IO) {
        fun f(v: Double) = String.format(Locale.US, "%.5f", v)
        val where = "consolidated_latitude >= ${f(south)} and consolidated_latitude <= ${f(north)} and " +
            "consolidated_longitude >= ${f(west)} and consolidated_longitude <= ${f(east)}"
        val url = URL.toHttpUrl().newBuilder()
            .addQueryParameter("select", "id_station_itinerance,nom_station,nom_enseigne,nom_operateur,adresse_station,consolidated_latitude,consolidated_longitude,puissance_nominale,nbre_pdc")
            .addQueryParameter("where", where)
            .addQueryParameter("limit", "4000")
            .build()
        val c = Http.client.newBuilder().callTimeout(12, java.util.concurrent.TimeUnit.SECONDS).build()
        val req = Request.Builder().url(url).header("User-Agent", Http.CONTACT_AGENT).get().build()
        val text = c.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw java.io.IOException("IRVE ${resp.code}")
            resp.body?.string().orEmpty()
        }
        JSONArray(text)
    }

    fun parse(rows: JSONArray, lat: Double, lon: Double, radiusM: Int, limit: Int): List<Charger> {
        class St(val id: String, var name: String, var lat: Double, var lon: Double, var kw: Double, var pts: Int, var declared: Int, var address: String)
        val byId = LinkedHashMap<String, St>()
        for (i in 0 until rows.length()) {
            val r = rows.optJSONObject(i) ?: continue
            val la = r.optDouble("consolidated_latitude")
            val lo = r.optDouble("consolidated_longitude")
            if (la.isNaN() || lo.isNaN()) continue
            val id = r.optString("id_station_itinerance").ifBlank { "${f5(la)},${f5(lo)}" }
            var kw = r.optDouble("puissance_nominale", 0.0).takeIf { !it.isNaN() } ?: 0.0
            if (kw > 1000) kw /= 1000   // some stations give watts
            val name = listOf("nom_enseigne", "nom_operateur", "nom_station").map { r.optString(it).trim() }
                .firstOrNull { it.isNotBlank() && it != "null" } ?: "Charging station"
            val st = byId.getOrPut(id) { St(id, name, la, lo, 0.0, 0, 0, r.optString("adresse_station").takeIf { it != "null" }.orEmpty()) }
            st.pts++
            if (kw > st.kw) st.kw = kw
            st.declared = maxOf(st.declared, r.optInt("nbre_pdc", 0))
        }
        val cosLat = Math.cos(Math.toRadians(lat))
        return byId.values.map { s ->
            val dy = (s.lat - lat) * 111_320.0
            val dx = (s.lon - lon) * 111_320.0 * cosLat
            s to Math.sqrt(dx * dx + dy * dy)
        }.filter { it.second <= radiusM }.sortedBy { it.second }.take(limit).map { (s, _) ->
            Charger(id = "irve-${s.id}", name = s.name, lat = s.lat, lon = s.lon, maxKw = s.kw,
                points = maxOf(s.pts, s.declared), address = s.address, distanceM = null)
        }
    }

    private fun f5(v: Double) = String.format(Locale.US, "%.5f", v)
}

fun Charger.toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("lat", lat).put("lon", lon)
    .put("kw", maxKw).put("points", points).put("address", address)

fun chargerFromJson(j: JSONObject) = Charger(
    id = j.optString("id"), name = j.optString("name"), lat = j.optDouble("lat"), lon = j.optDouble("lon"),
    maxKw = j.optDouble("kw", 0.0), points = j.optInt("points"), address = j.optString("address"), distanceM = null,
)

/** Hourly outside temperatures back in time (Open-Meteo: free, no key), for the Reports tab. */
object TempHistory {
    private fun url(base: String, lat: Double, lon: Double, extra: String) =
        base + "?latitude=" + String.format(Locale.US, "%.2f", lat) + "&longitude=" + String.format(Locale.US, "%.2f", lon) + "&hourly=temperature_2m&timeformat=unixtime" + extra

    /** The answer's hours (epoch hour → °C). */
    fun parse(j: JSONObject, into: MutableMap<Long, Double>) {
        val h = j.optJSONObject("hourly") ?: return
        val t = h.optJSONArray("time") ?: return
        val v = h.optJSONArray("temperature_2m") ?: return
        for (i in 0 until minOf(t.length(), v.length())) {
            val temp = v.optDouble(i, Double.NaN)
            if (!temp.isNaN()) into[t.optLong(i) / 3600] = temp
        }
    }

    private suspend fun get(url: String): JSONObject? = Http.json(Request.Builder().url(url).header("User-Agent", Http.CONTACT_AGENT).get().build()) as? JSONObject

    /**
     * Every hour from [fromMs] until now, near a place (the position is rounded to about 1 km): epoch hour → °C.
     * The last three months come from the forecast service's own history; anything older from the weather archive.
     */
    suspend fun load(lat: Double, lon: Double, fromMs: Long): Map<Long, Double> {
        val out = HashMap<Long, Double>()
        val now = System.currentTimeMillis()
        val days = ((now - fromMs) / 86_400_000L + 2).coerceIn(1L, 3650L)
        get(url("https://api.open-meteo.com/v1/forecast", lat, lon, "&forecast_days=1&past_days=" + minOf(days, 92L)))?.let { parse(it, out) }
        if (days > 92) {
            val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            try {
                get(url("https://archive-api.open-meteo.com/v1/archive", lat, lon,
                    "&start_date=" + day.format(java.util.Date(fromMs - 86_400_000L)) + "&end_date=" + day.format(java.util.Date(now - 90 * 86_400_000L))))?.let { older ->
                    // The newer source wins where they overlap.
                    val merged = HashMap<Long, Double>()
                    parse(older, merged)
                    merged.putAll(out)
                    out.clear(); out.putAll(merged)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_: Exception) { }
        }
        return out
    }
}
